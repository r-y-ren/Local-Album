package com.renyxin.localalbum.core.portable

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.room.withTransaction
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.SafStorageBackend
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbShareKey
import com.renyxin.localalbum.core.storage.SmbStorageBackend
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.core.storage.StorageEntry
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

sealed interface VolumeSyncOutcome {
    data object FastReconnected : VolumeSyncOutcome
    data object Synced : VolumeSyncOutcome
    data class Failed(val error: Throwable? = null) : VolumeSyncOutcome
}

fun interface VolumeSyncExecutor {
    suspend fun syncOnMount(
        volume: LibraryVolumeEntity,
        backend: StorageBackend,
    ): VolumeSyncOutcome
}

fun interface TcpProbe {
    suspend fun isReachable(host: String, port: Int, timeoutMs: Int): Boolean
}

fun interface StorageBackendFactory {
    suspend fun create(volume: LibraryVolumeEntity, channel: StorageChannel): StorageBackend?
}

sealed interface MountSignal {
    val libraryId: String

    data class ProbeAndMount(
        override val libraryId: String,
        val channelHint: StorageChannel? = null,
    ) : MountSignal

    data class Disconnect(
        override val libraryId: String,
        val channel: StorageChannel? = null,
    ) : MountSignal
}

object SocketTcpProbe : TcpProbe {
    override suspend fun isReachable(host: String, port: Int, timeoutMs: Int): Boolean =
        withContext(Dispatchers.IO) {
            val safeTimeout = timeoutMs.coerceAtLeast(100)
            withTimeoutOrNull(safeTimeout.toLong() + 100L) {
                runCatching {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(host, port), safeTimeout)
                        true
                    }
                }.getOrDefault(false)
            } ?: false
        }
}

/**
 * Monitors external portable/NAS volume availability across:
 * 1. Wi-Fi [ConnectivityManager.NetworkCallback] -> bounded 1500ms TCP port 445 probe for SMB volumes.
 * 2. USB OTG [BroadcastReceiver] (`ACTION_USB_DEVICE_ATTACHED`/`DETACHED`, `ACTION_MEDIA_MOUNTED`/`UNMOUNTED`).
 * 3. Foreground [ProcessLifecycleOwner] `ON_START` probe with 30s per-volume cooldown (zero polling / WakeLocks).
 *
 * All mount/unmount transitions use a 500ms trailing debounce and per-`libraryId` [Mutex] serialization.
 * Disconnects mark `isOnline = 0` without ever calling `MediaDeletionCoordinator.purge`.
 */
class VolumeMountMonitor(
    private val context: Context,
    private val database: AppDatabase,
    private val prefsStore: ExternalVolumePreferencesStore,
    private val storageBackendRegistry: StorageBackendRegistry,
    private val smbConnectionPool: SmbConnectionPool? = null,
    private val monitorScope: CoroutineScope,
    private val tcpProbe: TcpProbe = SocketTcpProbe,
    private val safAvailabilityChecker: suspend (LibraryVolumeEntity) -> Boolean = { vol ->
        defaultSafAvailable(context, vol)
    },
    private val wifiConnectedChecker: () -> Boolean = { defaultIsWifiConnected(context) },
    private val anyNetworkConnectedChecker: () -> Boolean = {
        defaultHasOtherSmbNetwork(context)
    },
    backendFactory: StorageBackendFactory? = null,
    syncExecutor: VolumeSyncExecutor? = null,
    fullSyncDelegate: VolumeSyncExecutor? = null,
    private val onVolumeUiRefresh: suspend (String) -> Unit = {},
    private val onVolumeDisconnected: suspend (libraryId: String, clearExternalThumbs: Boolean) -> Unit = { _, _ -> },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val foregroundCooldownMs: Long = DEFAULT_FOREGROUND_COOLDOWN_MS,
    private val tcpProbeTimeoutMs: Int = DEFAULT_TCP_PROBE_TIMEOUT_MS,
    private val smbDisconnectGraceAttempts: Int = DEFAULT_SMB_DISCONNECT_GRACE_ATTEMPTS,
    private val smbDisconnectGraceIntervalMs: Long = DEFAULT_SMB_DISCONNECT_GRACE_INTERVAL_MS,
) : DefaultLifecycleObserver, Closeable {

    private val appContext = context.applicationContext
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private val debounceLock = Any()
    private val debounceJobs = ConcurrentHashMap<Pair<String, StorageChannel?>, Job>()
    private val activeVolumeJobs = ConcurrentHashMap<String, MutableSet<Job>>()
    private val volumeMutexes = ConcurrentHashMap<String, Mutex>()
    private val lastProbeAtMs = ConcurrentHashMap<String, Long>()
    private val lastTransportFailureProbeAtMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var fullSyncDelegate: VolumeSyncExecutor? = fullSyncDelegate

    @Volatile
    private var cancelSyncDelegate: ((String) -> Unit)? = null

    @Volatile
    private var customSyncExecutor: VolumeSyncExecutor? = syncExecutor

    private val defaultSyncExecutor = VolumeSyncExecutor { volume, backend ->
        executeDefaultMountSync(volume, backend)
    }

    private val resolvedBackendFactory: StorageBackendFactory =
        backendFactory ?: StorageBackendFactory { volume, channel ->
            createDefaultBackend(volume, channel)
        }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var usbReceiver: BroadcastReceiver? = null
    private var lifecycleRegistered = false

    fun setSyncExecutor(executor: VolumeSyncExecutor) {
        customSyncExecutor = executor
    }

    fun setFullSyncDelegate(delegate: VolumeSyncExecutor) {
        fullSyncDelegate = delegate
    }

    fun setCancelSyncDelegate(delegate: (String) -> Unit) {
        cancelSyncDelegate = delegate
    }

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        registerLifecycleObserverOnMain()
        registerWifiCallback()
        registerUsbReceiver()
    }

    override fun onStart(owner: LifecycleOwner) {
        onForegroundStart()
    }

    fun onForegroundStart(): Job = monitorScope.launch {
        if (closed.get()) return@launch
        val prefs = runCatching { prefsStore.currentSnapshot() }.getOrNull() ?: return@launch
        if (!prefs.foregroundProbeEnabled) return@launch
        val volumes = runCatching { database.libraryVolumeDao().getAll() }.getOrDefault(emptyList())
        if (volumes.isEmpty()) return@launch

        val wifiConnected = runCatching { wifiConnectedChecker() }.getOrDefault(false)
        for (volume in volumes) {
            val now = clockMs()
            val last = lastProbeAtMs[volume.libraryId]
            if (last != null && (now - last) < foregroundCooldownMs) {
                continue
            }
            lastProbeAtMs[volume.libraryId] = now
            val channels = configuredChannels(volume)
            for (channel in channels) {
                when (channel) {
                    StorageChannel.SMB -> {
                        val wasOnline = volume.isOnline ||
                            storageBackendRegistry.getBackend(volume.libraryId, StorageChannel.SMB) != null
                        if (wasOnline) {
                            // Never blindly disconnect an already-online SMB volume when wifiConnected is false
                            // (e.g. Tailscale VPN or ColorOS activeNetwork reporting); always TCP-probe first.
                            submitSignal(MountSignal.ProbeAndMount(volume.libraryId, StorageChannel.SMB))
                        } else if (wifiConnected && prefs.autoMountSmbOnWifi) {
                            submitSignal(MountSignal.ProbeAndMount(volume.libraryId, StorageChannel.SMB))
                        }
                    }
                    StorageChannel.SAF -> {
                        if (prefs.autoMountUsbOnAttach || volume.isOnline) {
                            submitSignal(MountSignal.ProbeAndMount(volume.libraryId, StorageChannel.SAF))
                        }
                    }
                    StorageChannel.LOCAL -> {
                        submitSignal(MountSignal.ProbeAndMount(volume.libraryId, StorageChannel.LOCAL))
                    }
                }
            }
        }
    }

    fun onWifiAvailable(): Job = monitorScope.launch {
        if (closed.get()) return@launch
        val prefs = runCatching { prefsStore.currentSnapshot() }.getOrNull() ?: return@launch
        if (!prefs.autoMountSmbOnWifi) return@launch
        val volumes = runCatching { database.libraryVolumeDao().getAll() }.getOrDefault(emptyList())
        volumes.filter { !it.smbHost.isNullOrBlank() && !it.smbShare.isNullOrBlank() }
            .forEach { volume ->
                submitSignal(MountSignal.ProbeAndMount(volume.libraryId, StorageChannel.SMB))
            }
    }

    fun onWifiLost(hasActiveWifi: Boolean = false): Job = monitorScope.launch {
        if (closed.get() || hasActiveWifi) return@launch
        val hasOtherNetwork = anyNetworkConnectedChecker()
        val volumes = runCatching { database.libraryVolumeDao().getAll() }.getOrDefault(emptyList())
        volumes.filter {
            it.isOnline && (it.transportKind.equals(LibraryVolumeEntity.TRANSPORT_SMB, ignoreCase = true) ||
                storageBackendRegistry.getBackend(it.libraryId, StorageChannel.SMB) != null)
        }.forEach { volume ->
            if (hasOtherNetwork) {
                submitSignal(MountSignal.ProbeAndMount(volume.libraryId, StorageChannel.SMB))
            } else {
                submitSignal(MountSignal.Disconnect(volume.libraryId, StorageChannel.SMB))
            }
        }
    }

    fun onUsbAttached(): Job = monitorScope.launch {
        if (closed.get()) return@launch
        val prefs = runCatching { prefsStore.currentSnapshot() }.getOrNull() ?: return@launch
        if (!prefs.autoMountUsbOnAttach) return@launch
        val volumes = runCatching { database.libraryVolumeDao().getAll() }.getOrDefault(emptyList())
        volumes.filter { !it.safTreeUri.isNullOrBlank() }
            .forEach { volume ->
                submitSignal(MountSignal.ProbeAndMount(volume.libraryId, StorageChannel.SAF))
            }
    }

    fun onUsbDetached(): Job = monitorScope.launch {
        if (closed.get()) return@launch
        val volumes = runCatching { database.libraryVolumeDao().getAll() }.getOrDefault(emptyList())
        volumes.filter {
            !it.safTreeUri.isNullOrBlank() &&
                (it.isOnline || storageBackendRegistry.getBackend(it.libraryId, StorageChannel.SAF) != null)
        }.forEach { volume ->
            val stillAvailable = runCatching { safAvailabilityChecker(volume) }.getOrDefault(false)
            if (!stillAvailable) {
                submitSignal(MountSignal.Disconnect(volume.libraryId, StorageChannel.SAF))
            }
        }
    }

    fun submitSignal(signal: MountSignal) {
        if (closed.get()) return
        val key = signal.libraryId to signalChannel(signal)
        synchronized(debounceLock) {
            if (closed.get()) return
            debounceJobs.remove(key)?.cancel()
            val job = monitorScope.launch(start = CoroutineStart.LAZY) {
                delay(debounceMs)
                val self = coroutineContext[Job]
                synchronized(debounceLock) {
                    if (self != null) {
                        debounceJobs.remove(key, self)
                    }
                }
                processSignalSerialized(signal)
            }
            debounceJobs[key] = job
            job.start()
        }
    }

    suspend fun triggerProbeNow(
        libraryId: String,
        channelHint: StorageChannel? = null,
    ) {
        processSignalSerialized(MountSignal.ProbeAndMount(libraryId, channelHint))
    }

    suspend fun disconnectNow(
        libraryId: String,
        channel: StorageChannel? = null,
    ) {
        processSignalSerialized(MountSignal.Disconnect(libraryId, channel))
    }

    suspend fun onVolumeRemoved(libraryId: String) {
        cancelDebounceJobsForLibrary(libraryId)
        lastProbeAtMs.remove(libraryId)
        lastTransportFailureProbeAtMs.remove(libraryId)

        val volumeBeforeCancel = runCatching { database.libraryVolumeDao().getById(libraryId) }.getOrNull()
        // Tear down active SMB sockets and cancel running/queued sync jobs BEFORE acquiring mutex
        // so any blocked SMB network read exits immediately.
        evictSmbShare(volumeBeforeCancel, closeActive = true)
        storageBackendRegistry.unregister(libraryId, null)
        cancelSyncDelegate?.invoke(libraryId)
        val selfJob = coroutineContext[Job]
        activeVolumeJobs[libraryId]?.toList().orEmpty().forEach { job ->
            if (job !== selfJob) {
                job.cancel(CancellationException("Volume $libraryId removed"))
            }
        }

        val mutex = mutexFor(libraryId)
        mutex.withLock {
            cancelDebounceJobsForLibrary(libraryId)
            val volume = runCatching { database.libraryVolumeDao().getById(libraryId) }.getOrNull()
                ?: volumeBeforeCancel
            evictSmbShare(volume, closeActive = true)
            storageBackendRegistry.unregister(libraryId, null)
        }
        activeVolumeJobs.remove(libraryId)
    }

    private fun cancelDebounceJobsForLibrary(libraryId: String) {
        synchronized(debounceLock) {
            val iterator = debounceJobs.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key.first == libraryId) {
                    entry.value.cancel()
                    iterator.remove()
                }
            }
        }
    }

    private fun signalChannel(signal: MountSignal): StorageChannel? = when (signal) {
        is MountSignal.ProbeAndMount -> signal.channelHint
        is MountSignal.Disconnect -> signal.channel
    }

    private fun configuredChannels(volume: LibraryVolumeEntity): List<StorageChannel> = buildList {
        if (!volume.localRootPath.isNullOrBlank()) add(StorageChannel.LOCAL)
        if (!volume.safTreeUri.isNullOrBlank()) add(StorageChannel.SAF)
        if (!volume.smbHost.isNullOrBlank() && !volume.smbShare.isNullOrBlank()) add(StorageChannel.SMB)
        if (isEmpty()) add(channelFromKind(volume.transportKind))
    }

    private suspend fun processSignalSerialized(signal: MountSignal) {
        if (closed.get()) return
        val currentJob = coroutineContext[Job]
        val jobSet = if (currentJob != null) {
            activeVolumeJobs.computeIfAbsent(signal.libraryId) { ConcurrentHashMap.newKeySet() }.also {
                it.add(currentJob)
            }
        } else {
            null
        }
        val mutex = mutexFor(signal.libraryId)
        try {
            mutex.withLock {
                if (closed.get()) return@withLock
                when (signal) {
                    is MountSignal.ProbeAndMount -> handleMountProbe(signal.libraryId, signal.channelHint)
                    is MountSignal.Disconnect -> handleDisconnect(signal.libraryId, signal.channel)
                }
            }
        } finally {
            if (currentJob != null) {
                jobSet?.remove(currentJob)
            }
        }
    }

    private suspend fun handleMountProbe(
        libraryId: String,
        channelHint: StorageChannel?,
    ) {
        val volume = database.libraryVolumeDao().getById(libraryId) ?: return
        val channel = channelHint ?: channelFromKind(volume.transportKind)
        val wasOnline = volume.isOnline || storageBackendRegistry.getBackend(libraryId, channel) != null

        val reachable = isChannelReachable(volume, channel, retryOnceOnOnline = wasOnline)
        if (!reachable) {
            if (wasOnline) {
                handleDisconnect(libraryId, channel)
            }
            return
        }

        val backend = storageBackendRegistry.getBackend(libraryId, channel)
            ?: resolvedBackendFactory.create(volume, channel)
            ?: return
        storageBackendRegistry.register(backend)

        val executor = customSyncExecutor ?: defaultSyncExecutor
        val outcome = try {
            executor.syncOnMount(volume, backend)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            VolumeSyncOutcome.Failed(t)
        }

        if (outcome is VolumeSyncOutcome.Failed) {
            if (wasOnline) {
                if (channel == StorageChannel.SMB) {
                    evictSmbShare(volume)
                }
                val stillReachable = probeChannelOnce(volume, channel)
                if (stillReachable) {
                    Log.w(TAG, "Mount sync failed transiently for $libraryId ($channel) while reachable; keeping online", outcome.error)
                    return
                }
            }
            handleDisconnect(libraryId, channel)
        }
    }

    private suspend fun isChannelReachable(
        volume: LibraryVolumeEntity,
        channel: StorageChannel,
        retryOnceOnOnline: Boolean,
    ): Boolean {
        if (probeChannelOnce(volume, channel)) return true
        if (!retryOnceOnOnline) return false
        if (channel == StorageChannel.SMB) {
            val totalAttempts = smbDisconnectGraceAttempts.coerceAtLeast(1)
            for (attempt in 2..totalAttempts) {
                evictSmbShare(volume, closeActive = false)
                delay(smbDisconnectGraceIntervalMs)
                if (probeChannelOnce(volume, channel)) return true
            }
            return false
        }
        delay(RETRY_PROBE_DELAY_MS)
        return probeChannelOnce(volume, channel)
    }

    private suspend fun probeChannelOnce(
        volume: LibraryVolumeEntity,
        channel: StorageChannel,
    ): Boolean = when (channel) {
        StorageChannel.SMB -> {
            val host = volume.smbHost?.trim().orEmpty()
            val share = volume.smbShare?.trim().orEmpty()
            if (host.isEmpty() || share.isEmpty()) {
                false
            } else {
                val port = volume.smbPort.takeIf { it > 0 } ?: 445
                tcpProbe.isReachable(host, port, tcpProbeTimeoutMs)
            }
        }
        StorageChannel.SAF -> runCatching { safAvailabilityChecker(volume) }.getOrDefault(false)
        StorageChannel.LOCAL -> {
            val root = volume.localRootPath?.trim().orEmpty()
            root.isNotEmpty() && File(root).isDirectory
        }
    }

    private suspend fun executeDefaultMountSync(
        volume: LibraryVolumeEntity,
        backend: StorageBackend,
    ): VolumeSyncOutcome {
        return try {
            val manifestVersion = runCatching {
                if (backend.exists(MANIFEST_CURRENT_JSON_REL)) {
                    backend.openInputStream(MANIFEST_CURRENT_JSON_REL)
                        .bufferedReader(StandardCharsets.UTF_8)
                        .use { reader ->
                            JSONObject(reader.readText())
                                .optString("snapshotVersion")
                                .takeIf { it.isNotBlank() }
                        }
                } else {
                    null
                }
            }.getOrNull()

            val patchesEntries = runCatching { backend.listFiles(PATCHES_DIR_REL) }
                .getOrDefault(emptyList())
                .filter { !it.isDirectory }
                .sortedBy { it.name }
            val deltasEntries = runCatching { backend.listFiles(DELTAS_DIR_REL) }
                .getOrDefault(emptyList())
                .filter { !it.isDirectory }
                .sortedBy { it.name }

            val patchesDigest = computeEntriesDigest(patchesEntries)
            val deltasDigest = computeEntriesDigest(deltasEntries)
            val pendingCount = database.pendingPortableDeltaDao().countForLibrary(volume.libraryId)

            val patchesMatch = (volume.lastPatchesDigest == null && patchesEntries.isEmpty()) ||
                volume.lastPatchesDigest == patchesDigest
            val deltasMatch = (volume.lastDeltasDigest == null && deltasEntries.isEmpty()) ||
                volume.lastDeltasDigest == deltasDigest
            val canFastReconnect = manifestVersion != null &&
                volume.lastSnapshotVersion == manifestVersion &&
                patchesMatch &&
                deltasMatch &&
                pendingCount == 0

            if (canFastReconnect) {
                flipOnlineInTransaction(volume.libraryId)
                CompactQuantizedVectorIndex.invalidate()
                onVolumeUiRefresh(volume.libraryId)
                VolumeSyncOutcome.FastReconnected
            } else {
                val delegate = fullSyncDelegate
                if (delegate != null) {
                    delegate.syncOnMount(volume, backend)
                } else {
                    flipOnlineInTransaction(volume.libraryId)
                    CompactQuantizedVectorIndex.invalidate()
                    onVolumeUiRefresh(volume.libraryId)
                    VolumeSyncOutcome.Synced
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            VolumeSyncOutcome.Failed(t)
        }
    }

    private suspend fun flipOnlineInTransaction(libraryId: String) {
        val mountedAt = clockMs()
        database.withTransaction {
            database.libraryVolumeDao().setOnlineState(libraryId, true, mountedAt)
            database.mediaDao().setVolumeOnlineState(libraryId, true)
        }
    }

    private suspend fun handleDisconnect(
        libraryId: String,
        channel: StorageChannel?,
    ) {
        val volume = database.libraryVolumeDao().getById(libraryId)
        if (channel != null) {
            if (channel == StorageChannel.SMB) {
                evictSmbShare(volume, closeActive = true)
            }
            storageBackendRegistry.unregister(libraryId, channel)
            if (storageBackendRegistry.getBackend(libraryId) != null) {
                // Another channel (e.g., USB SAF while SMB dropped) keeps this library online.
                return
            }
        } else {
            evictSmbShare(volume, closeActive = true)
            storageBackendRegistry.unregister(libraryId, null)
        }

        // Disconnect isolation: never call MediaDeletionCoordinator.purge; flip isOnline = 0 only.
        database.withTransaction {
            database.libraryVolumeDao().setOnlineState(libraryId, false)
            database.mediaDao().setVolumeOnlineState(libraryId, false)
        }
        CompactQuantizedVectorIndex.invalidate()

        val clearThumbs = (volume?.clearThumbsOnDisconnect == true)
        onVolumeDisconnected(libraryId, clearThumbs)
    }

    private fun evictSmbShare(volume: LibraryVolumeEntity?, closeActive: Boolean = false) {
        val pool = smbConnectionPool ?: return
        val host = volume?.smbHost?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val share = volume.smbShare?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val key = SmbShareKey(
            host = host,
            port = volume.smbPort.takeIf { it > 0 } ?: 445,
            share = share,
            username = volume.smbUsername,
            credentialKey = volume.smbCredentialKey,
        )
        pool.evictShare(key, closeActive = closeActive)
    }

    private fun createDefaultBackend(
        volume: LibraryVolumeEntity,
        channel: StorageChannel,
    ): StorageBackend? {
        return when (channel) {
            StorageChannel.LOCAL -> {
                val root = volume.localRootPath?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
                if (root == null || !root.isDirectory) {
                    null
                } else {
                    LocalStorageBackend(
                        libraryId = volume.libraryId,
                        rootDir = root,
                        initialWritable = !volume.localReadOnly,
                        onReadOnlyChanged = { readOnly ->
                            persistReadOnlyFlag(volume.libraryId, StorageChannel.LOCAL, readOnly)
                        },
                    )
                }
            }
            StorageChannel.SAF -> {
                val uriStr = volume.safTreeUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return null
                SafStorageBackend(
                    context = appContext,
                    libraryId = volume.libraryId,
                    treeUri = uri,
                    initialWritable = !volume.safReadOnly,
                    onReadOnlyChanged = { readOnly ->
                        persistReadOnlyFlag(volume.libraryId, StorageChannel.SAF, readOnly)
                    },
                )
            }
            StorageChannel.SMB -> {
                val pool = smbConnectionPool ?: return null
                if (volume.smbHost.isNullOrBlank() || volume.smbShare.isNullOrBlank()) return null
                SmbStorageBackend(
                    volume = volume,
                    pool = pool,
                    onReadOnlyChanged = { readOnly ->
                        persistReadOnlyFlag(volume.libraryId, StorageChannel.SMB, readOnly)
                    },
                    onTransportFailure = { failedLibId, _ ->
                        if (storageBackendRegistry.getBackend(failedLibId, StorageChannel.SMB) == null) {
                            return@SmbStorageBackend
                        }
                        val now = clockMs()
                        val prev = lastTransportFailureProbeAtMs[failedLibId]
                        if (prev == null || (now - prev) >= TRANSPORT_FAILURE_THROTTLE_MS) {
                            lastTransportFailureProbeAtMs[failedLibId] = now
                            evictSmbShare(volume, closeActive = false)
                            submitSignal(MountSignal.ProbeAndMount(failedLibId, StorageChannel.SMB))
                        }
                    },
                )
            }
        }
    }

    private suspend fun persistReadOnlyFlag(
        libraryId: String,
        channel: StorageChannel,
        readOnly: Boolean,
    ) {
        val dao = database.libraryVolumeDao()
        val current = dao.getById(libraryId) ?: return
        val updated = when (channel) {
            StorageChannel.LOCAL -> current.copy(localReadOnly = readOnly)
            StorageChannel.SAF -> current.copy(safReadOnly = readOnly)
            StorageChannel.SMB -> current.copy(smbReadOnly = readOnly)
        }
        if (updated != current) {
            dao.upsert(updated)
        }
    }

    private fun registerLifecycleObserverOnMain() {
        val registerAction = Runnable {
            if (!closed.get() && !lifecycleRegistered) {
                runCatching {
                    ProcessLifecycleOwner.get().lifecycle.addObserver(this@VolumeMountMonitor)
                    lifecycleRegistered = true
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            registerAction.run()
        } else {
            Handler(Looper.getMainLooper()).post(registerAction)
        }
    }

    private fun registerWifiCallback() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onWifiAvailable()
            }

            override fun onLost(network: Network) {
                onWifiLost(hasActiveWifi = wifiConnectedChecker())
            }
        }
        networkCallback = callback
        runCatching { cm.registerNetworkCallback(request, callback) }
    }

    private fun registerUsbReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED,
                    Intent.ACTION_MEDIA_MOUNTED -> onUsbAttached()
                    UsbManager.ACTION_USB_DEVICE_DETACHED,
                    Intent.ACTION_MEDIA_UNMOUNTED -> onUsbDetached()
                }
            }
        }
        usbReceiver = receiver
        val usbFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val mediaFilter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addDataScheme("file")
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                usbFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                mediaFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    private fun mutexFor(libraryId: String): Mutex =
        volumeMutexes.computeIfAbsent(libraryId) { Mutex() }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(debounceLock) {
            debounceJobs.values.forEach { it.cancel() }
            debounceJobs.clear()
        }
        activeVolumeJobs.values.forEach { jobs ->
            jobs.toList().forEach { it.cancel() }
        }
        activeVolumeJobs.clear()
        if (started.getAndSet(false)) {
            networkCallback?.let { cb ->
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                runCatching { cm?.unregisterNetworkCallback(cb) }
            }
            networkCallback = null
            usbReceiver?.let { receiver ->
                runCatching { appContext.unregisterReceiver(receiver) }
            }
            usbReceiver = null
            if (lifecycleRegistered) {
                val removeAction = Runnable {
                    runCatching {
                        ProcessLifecycleOwner.get().lifecycle.removeObserver(this@VolumeMountMonitor)
                    }
                    lifecycleRegistered = false
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    removeAction.run()
                } else {
                    Handler(Looper.getMainLooper()).post(removeAction)
                }
            }
        }
    }

    companion object {
        private const val TAG = "VolumeMountMonitor"
        const val DEFAULT_DEBOUNCE_MS = 500L
        const val DEFAULT_FOREGROUND_COOLDOWN_MS = 30_000L
        const val DEFAULT_TCP_PROBE_TIMEOUT_MS = 3_000
        const val DEFAULT_SMB_DISCONNECT_GRACE_ATTEMPTS = 3
        const val DEFAULT_SMB_DISCONNECT_GRACE_INTERVAL_MS = 3_000L
        private const val RETRY_PROBE_DELAY_MS = 300L
        private const val TRANSPORT_FAILURE_THROTTLE_MS = 3_000L

        const val MANIFEST_CURRENT_JSON_REL = ".localalbum/snapshots/manifest.current.json"
        const val PATCHES_DIR_REL = ".localalbum/patches"
        const val DELTAS_DIR_REL = ".localalbum/deltas"

        fun computeEntriesDigest(entries: List<StorageEntry>): String {
            if (entries.isEmpty()) return ""
            val sorted = entries.filter { !it.isDirectory }.sortedBy { it.name }
            if (sorted.isEmpty()) return ""
            val digest = MessageDigest.getInstance("SHA-256")
            sorted.forEach { entry ->
                val line = "${entry.name}:${entry.byteSize}\n"
                digest.update(line.toByteArray(StandardCharsets.UTF_8))
            }
            return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        private fun channelFromKind(kind: String): StorageChannel =
            when (kind.uppercase(Locale.ROOT)) {
                LibraryVolumeEntity.TRANSPORT_LOCAL -> StorageChannel.LOCAL
                LibraryVolumeEntity.TRANSPORT_SAF -> StorageChannel.SAF
                else -> StorageChannel.SMB
            }

        private fun isSmbCapableNetwork(caps: NetworkCapabilities?): Boolean {
            if (caps == null) return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }

        private fun defaultHasOtherSmbNetwork(context: Context): Boolean {
            val cm = runCatching {
                context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            }.getOrNull() ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }

        private fun defaultIsWifiConnected(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val active = cm.activeNetwork
            if (active != null && isSmbCapableNetwork(cm.getNetworkCapabilities(active))) {
                return true
            }
            @Suppress("DEPRECATION")
            return cm.allNetworks.any { net ->
                isSmbCapableNetwork(cm.getNetworkCapabilities(net))
            }
        }

        private fun defaultSafAvailable(context: Context, volume: LibraryVolumeEntity): Boolean {
            val uriStr = volume.safTreeUri?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return false
            val doc = runCatching { DocumentFile.fromTreeUri(context, uri) }.getOrNull() ?: return false
            return doc.exists() && doc.isDirectory && doc.canRead()
        }
    }
}
