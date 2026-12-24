package com.renyxin.localalbum.core.portable

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.storage.ExternalShareCache
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SeekableMediaReader
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbCredentialStore
import com.renyxin.localalbum.core.storage.SmbPoolConfig
import com.renyxin.localalbum.core.storage.SmbSessionFactory
import com.renyxin.localalbum.core.storage.SmbShareKey
import com.renyxin.localalbum.core.storage.SmbShareSession
import com.renyxin.localalbum.core.storage.SmbStorageBackend
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.core.storage.StorageEntry
import com.renyxin.localalbum.core.storage.StorageFileStat
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.PendingPortableDeltaEntity
import com.renyxin.localalbum.data.db.entity.SyncDeviceCursorEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailCacheEntryEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
import com.renyxin.localalbum.data.repo.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VolumeMountMonitorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var db: AppDatabase
    private lateinit var prefsScope: CoroutineScope
    private lateinit var prefsStore: ExternalVolumePreferencesStore
    private lateinit var settingsStore: SettingsStore
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var registry: StorageBackendRegistry

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val extPrefsFile = File(tempFolder.newFolder("ext_prefs"), "local_album_external_volumes.preferences_pb")
        prefsStore = ExternalVolumePreferencesStore(
            PreferenceDataStoreFactory.create(scope = prefsScope, produceFile = { extPrefsFile }),
        )
        runBlocking { prefsStore.currentSnapshot() }
        val settingsFile = File(tempFolder.newFolder("app_settings"), "local_album_settings.preferences_pb")
        settingsStore = SettingsStore(
            PreferenceDataStoreFactory.create(scope = prefsScope, produceFile = { settingsFile }),
        )
        settingsRepo = SettingsRepository(settingsStore) {}
        registry = StorageBackendRegistry()
    }

    @After
    fun tearDown() {
        db.close()
        prefsScope.cancel()
    }

    private class FakePortableBackend(
        override val libraryId: String,
        override val channel: StorageChannel = StorageChannel.SMB,
        override val isWritable: Boolean = true,
    ) : StorageBackend {
        val files = LinkedHashMap<String, ByteArray>()

        fun putText(relPath: String, text: String) {
            files[MediaLocator.normalizeRelativePath(relPath)] = text.toByteArray(StandardCharsets.UTF_8)
        }

        override suspend fun exists(relPath: String): Boolean {
            val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
            return norm in files || files.keys.any { it.startsWith("$norm/") }
        }

        override suspend fun stat(relPath: String): StorageFileStat? {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val data = files[norm] ?: return null
            return StorageFileStat(norm, isDirectory = false, byteSize = data.size.toLong(), modifiedAtMs = 1_000L)
        }

        override suspend fun listFiles(relDir: String): List<StorageEntry> {
            val normDir = StorageBackendRegistry.normalizeOptionalRelPath(relDir)
            val prefix = if (normDir.isEmpty()) "" else "$normDir/"
            return files.entries
                .filter { (path, _) ->
                    path.startsWith(prefix) && '/' !in path.removePrefix(prefix)
                }
                .map { (path, bytes) ->
                    val name = path.removePrefix(prefix)
                    StorageEntry(
                        name = name,
                        relPath = path,
                        isDirectory = false,
                        byteSize = bytes.size.toLong(),
                        modifiedAtMs = 1_000L,
                    )
                }
                .sortedBy { it.name }
        }

        override suspend fun openInputStream(relPath: String): InputStream {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val data = files[norm] ?: throw FileNotFoundException(norm)
            return ByteArrayInputStream(data)
        }

        override suspend fun openRandomAccess(relPath: String): SeekableMediaReader {
            throw UnsupportedOperationException("Not needed in VolumeMountMonitorTest")
        }

        override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = Unit
        override suspend fun appendLine(relPath: String, line: String) = Unit
        override suspend fun deleteFile(relPath: String): Boolean = false
        override suspend fun probeWritable(): Boolean = isWritable
    }

    @Test
    fun rapidMountUnmountEvents_coalescedBy500msDebounceAndSerializedPerVolume() = runTest {
        val libId = "lib-debounce"
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "NAS Photos",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.10",
                smbShare = "photos",
            ),
        )

        val syncCalls = AtomicInteger(0)
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val firstGate = CompletableDeferred<Unit>()

        val fakeBackend = FakePortableBackend(libId, StorageChannel.SMB)
        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = this,
            tcpProbe = TcpProbe { _, _, _ -> true },
            backendFactory = StorageBackendFactory { _, _ -> fakeBackend },
            syncExecutor = VolumeSyncExecutor { _, _ ->
                val cur = inFlight.incrementAndGet()
                maxConcurrent.updateAndGet { prev -> maxOf(prev, cur) }
                val n = syncCalls.incrementAndGet()
                if (n == 1) {
                    firstGate.await()
                }
                inFlight.decrementAndGet()
                VolumeSyncOutcome.Synced
            },
        )

        // Rapid burst within 400ms must coalesce into a single final MountSignal
        monitor.submitSignal(MountSignal.ProbeAndMount(libId, StorageChannel.SMB))
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(0, syncCalls.get())

        monitor.submitSignal(MountSignal.Disconnect(libId, StorageChannel.SMB))
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(0, syncCalls.get())

        monitor.submitSignal(MountSignal.ProbeAndMount(libId, StorageChannel.SMB))
        advanceTimeBy(499L)
        runCurrent()
        assertEquals(0, syncCalls.get())

        // 500ms after last signal -> fires once and awaits firstGate
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, syncCalls.get())
        assertEquals(1, inFlight.get())

        // Overlapping direct trigger on the same libraryId must wait on per-volume Mutex
        val overlapping = async { monitor.triggerProbeNow(libId, StorageChannel.SMB) }
        runCurrent()
        assertEquals("Per-volume Mutex must serialize overlapping probes", 1, syncCalls.get())
        assertEquals(1, maxConcurrent.get())

        firstGate.complete(Unit)
        overlapping.await()
        advanceUntilIdle()

        assertEquals(2, syncCalls.get())
        assertEquals(1, maxConcurrent.get())
        monitor.close()
    }

    @Test
    fun foregroundProbe_respects30SecondCooldown() = runTest {
        val libId = "lib-cooldown"
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "T7 SSD",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.20",
                smbShare = "media",
            ),
        )

        var nowMs = 100_000L
        val probeCalls = AtomicInteger(0)
        val fakeBackend = FakePortableBackend(libId, StorageChannel.SMB)

        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = this,
            tcpProbe = TcpProbe { _, _, _ ->
                probeCalls.incrementAndGet()
                true
            },
            wifiConnectedChecker = { true },
            backendFactory = StorageBackendFactory { _, _ -> fakeBackend },
            clockMs = { nowMs },
        )

        // First foreground start at t=100s -> probes after 500ms debounce
        monitor.onForegroundStart().join()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, probeCalls.get())

        // Second foreground start at t=115s (< 30s cooldown) -> skipped
        nowMs = 115_000L
        monitor.onForegroundStart().join()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, probeCalls.get())

        // Third foreground start at t=129_999ms -> still within 30s cooldown -> skipped
        nowMs = 129_999L
        monitor.onForegroundStart().join()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, probeCalls.get())

        // Fourth foreground start at t=130_000ms (cooldown elapsed) -> probes again
        nowMs = 130_000L
        monitor.onForegroundStart().join()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(2, probeCalls.get())

        // Disabling foregroundProbeEnabled skips probing even after cooldown
        prefsStore.setForegroundProbeEnabled(false)
        assertFalse(prefsStore.currentSnapshot().foregroundProbeEnabled)
        nowMs = 200_000L
        monitor.onForegroundStart().join()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(2, probeCalls.get())

        monitor.close()
    }

    @Test
    fun unchangedSnapshotReconnect_flipsIsOnlineOneInSingleTransactionWithoutReimport() = runTest {
        val libId = "lib-fast"
        val extPath = "ext://$libId/2026/a.jpg"
        val fakeBackend = FakePortableBackend(libId, StorageChannel.SMB).apply {
            putText(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL, """{"libraryId":"$libId","snapshotVersion":"v_42"}""")
            putText(".localalbum/patches/dev1_p1.zip", "patch-bytes")
            putText(".localalbum/deltas/dev1.ndjson", "{\"opId\":\"1\"}\n")
        }
        val patchesDigest = VolumeMountMonitor.computeEntriesDigest(fakeBackend.listFiles(VolumeMountMonitor.PATCHES_DIR_REL))
        val deltasDigest = VolumeMountMonitor.computeEntriesDigest(fakeBackend.listFiles(VolumeMountMonitor.DELTAS_DIR_REL))

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "NAS Fast",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.30",
                smbShare = "albums",
                isOnline = false,
                lastSnapshotVersion = "v_42",
                lastPatchesDigest = patchesDigest,
                lastDeltasDigest = deltasDigest,
            ),
        )
        insertExternalMedia(libId, extPath, isOnline = false)

        val fullSyncCalls = AtomicInteger(0)
        val uiRefreshCalls = AtomicInteger(0)
        val outcomes = mutableListOf<VolumeSyncOutcome>()

        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = this,
            tcpProbe = TcpProbe { _, _, _ -> true },
            backendFactory = StorageBackendFactory { _, _ -> fakeBackend },
            fullSyncDelegate = VolumeSyncExecutor { vol, _ ->
                fullSyncCalls.incrementAndGet()
                db.libraryVolumeDao().setOnlineState(vol.libraryId, true)
                db.mediaDao().setVolumeOnlineState(vol.libraryId, true)
                VolumeSyncOutcome.Synced
            },
            onVolumeUiRefresh = { uiRefreshCalls.incrementAndGet() },
        )

        // Wrap via triggerProbeNow while verifying CompactQuantizedVectorIndex resets on fast reconnect
        val versionBefore = CompactQuantizedVectorIndex::class.java.getDeclaredField("globalVersion").let { field ->
            field.isAccessible = true
            (field.get(null) as java.util.concurrent.atomic.AtomicLong).get()
        }

        monitor.triggerProbeNow(libId, StorageChannel.SMB)
        advanceUntilIdle()

        val volAfter = db.libraryVolumeDao().getById(libId)
        val mediaAfter = db.mediaDao().getByFilePathLight(extPath)
        val snapAfter = db.homeMediaSnapshotDao().getByPath(extPath)

        assertEquals(0, fullSyncCalls.get())
        assertEquals(1, uiRefreshCalls.get())
        assertTrue(volAfter?.isOnline == true)
        assertTrue(mediaAfter?.isOnline == true)
        assertTrue(snapAfter?.isOnline == true)

        val versionAfter = CompactQuantizedVectorIndex::class.java.getDeclaredField("globalVersion").let { field ->
            field.isAccessible = true
            (field.get(null) as java.util.concurrent.atomic.AtomicLong).get()
        }
        assertTrue("CompactQuantizedVectorIndex.invalidate() must bump globalVersion", versionAfter > versionBefore)

        // Now add a pending delta -> fast-path must defer to fullSyncDelegate
        db.pendingPortableDeltaDao().insert(
            PendingPortableDeltaEntity(
                libraryId = libId,
                opId = "op-pending-1",
                opType = "SET_FAVORITE",
                payloadJson = "{}",
                createdAtMs = 5_000L,
            ),
        )
        monitor.triggerProbeNow(libId, StorageChannel.SMB)
        advanceUntilIdle()
        assertEquals(1, fullSyncCalls.get())

        // Also assert fast-path returns FastReconnected explicitly when unchanged
        db.pendingPortableDeltaDao().deleteByLibrary(libId)
        val executorOutcome = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = this,
            tcpProbe = TcpProbe { _, _, _ -> true },
            backendFactory = StorageBackendFactory { _, _ -> fakeBackend },
            fullSyncDelegate = VolumeSyncExecutor { _, _ ->
                outcomes += VolumeSyncOutcome.Synced
                VolumeSyncOutcome.Synced
            },
        ).let { m ->
            m.triggerProbeNow(libId, StorageChannel.SMB)
            m.close()
        }
        assertNotNull(executorOutcome)
        assertTrue(outcomes.isEmpty())

        monitor.close()
    }

    @Test
    fun disconnect_setsIsOnlineZeroImmediately_neverCallsPurge_andRespectsClearThumbsToggle() = runBlocking {
        val libId = "lib-disc"
        val extPath = "ext://$libId/Photos/p1.jpg"
        val parentDir = "ext://$libId/Photos"

        val localThumbDir = tempFolder.newFolder("thumb_cache")
        val cachedThumbFile = File(localThumbDir, "p1_grid.webp").apply { writeText("webp-bytes") }
        val shareCacheDir = tempFolder.newFolder("ext_share")

        val diskRoot = tempFolder.newFolder("disk_root")
        File(diskRoot, "Photos").mkdirs()
        File(diskRoot, "Photos/p1.jpg").writeBytes(byteArrayOf(1, 2, 3, 4))
        val localBackend = LocalStorageBackend(libId, diskRoot, initialWritable = true)
        registry.register(localBackend)
        val shareCache = ExternalShareCache(shareCacheDir, registry)
        val sharedCopy = shareCache.getOrFetch(extPath)
        assertNotNull(sharedCopy)
        assertTrue(sharedCopy!!.exists())

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "Disconnect Volume",
                transportKind = LibraryVolumeEntity.TRANSPORT_LOCAL,
                localRootPath = diskRoot.absolutePath,
                isOnline = true,
                clearThumbsOnDisconnect = false,
            ),
        )
        insertExternalMedia(libId, extPath, parentDir, isOnline = true)
        db.albumSnapshotDao().replaceSnapshot(
            entries = listOf(
                AlbumSnapshotDirectoryEntity(
                    directoryPath = parentDir,
                    mediaCount = 1,
                    latestCapturedAtMs = 1_000L,
                    coverThumbnailPath = cachedThumbFile.absolutePath,
                    coverFilePath = extPath,
                    snapshotVersion = 1L,
                ),
            ),
            version = 1L,
            updatedAtMs = 1_000L,
        )
        db.thumbnailCacheDao().upsert(
            ThumbnailCacheEntryEntity(
                filePath = extPath,
                sizeClass = ThumbnailIdentity.SIZE_GRID,
                sourceVersion = "sv1|m=1000|s=4|f=-",
                path = cachedThumbFile.absolutePath,
                byteSize = cachedThumbFile.length(),
                lastAccessAt = 100L,
                createdAt = 100L,
            ),
        )

        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            mediaDeletionCoordinator = MediaDeletionCoordinator(db, "full"),
            externalShareCache = shareCache,
        )

        // Initially album tree contains the online external album
        repo.reloadAlbumTreeFromSnapshot()
        assertEquals(1, repo.leafAlbums.value.size)

        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            onVolumeUiRefresh = { repo.onExternalVolumeMounted(it) },
            onVolumeDisconnected = { id, clear -> repo.onExternalVolumeDisconnected(id, clear) },
        )

        // 1. Disconnect with clearThumbsOnDisconnect = false -> preserves media rows & thumb cache
        monitor.disconnectNow(libId)
        assertFalse(db.libraryVolumeDao().getById(libId)!!.isOnline)
        assertFalse(db.mediaDao().getByFilePathLight(extPath)!!.isOnline)
        assertFalse(db.homeMediaSnapshotDao().getByPath(extPath)!!.isOnline)
        assertTrue("Disconnect must NOT purge media_items rows", db.mediaDao().getByFilePathLight(extPath) != null)
        assertTrue("Disconnect must NOT purge home_media_snapshot rows", db.homeMediaSnapshotDao().getByPath(extPath) != null)
        assertTrue(
            "reloadAlbumTreeFromSnapshot must clear _leafAlbums when all external volumes go offline",
            repo.leafAlbums.value.isEmpty(),
        )
        assertTrue(repo.albumTree.value.isEmpty())
        assertTrue("Cached thumb must be kept when toggle is false", cachedThumbFile.exists())
        assertTrue(sharedCopy.exists())

        // 2. Re-mount, enable clearThumbsOnDisconnect, then disconnect -> clears cached thumbs, preserves Room rows
        db.withTransactionShim(libId, online = true)
        repo.setVolumeClearThumbsOnDisconnect(libId, true)
        monitor.disconnectNow(libId)
        assertFalse(db.libraryVolumeDao().getById(libId)!!.isOnline)
        assertNotNull("Media row must still remain on disconnect", db.mediaDao().getByFilePathLight(extPath))
        assertFalse("Cached thumb must be deleted when toggle is true", cachedThumbFile.exists())
        assertTrue(db.thumbnailCacheDao().getByPaths(listOf(extPath)).isEmpty())
        assertEquals(0, shareCache.cachedFileCount())

        monitor.close()
        repo.dispose()
    }

    @Test
    fun disconnect_withOfflineCachedBrowseEnabled_retainsAlbumTreeWhenClearFalse() = runBlocking {
        val libId = "lib-offline-keep"
        val parentDir = "ext://$libId/Trip"
        val extPath = "$parentDir/p1.jpg"
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "KeepOffline",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.99",
                smbPort = 445,
                smbShare = "photos",
                clearThumbsOnDisconnect = false,
                isOnline = true,
            ),
        )
        insertExternalMedia(libId, extPath, parentDir, isOnline = true)
        db.albumSnapshotDao().replaceSnapshot(
            entries = listOf(
                AlbumSnapshotDirectoryEntity(
                    directoryPath = parentDir,
                    mediaCount = 1,
                    latestCapturedAtMs = 1_000L,
                    coverThumbnailPath = null,
                    coverFilePath = extPath,
                    snapshotVersion = 1L,
                ),
            ),
            version = 1L,
            updatedAtMs = 1_000L,
        )
        val settingsRepo = SettingsRepository(SettingsStore(context)) {}
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            context = context,
            externalVolumePreferencesStore = prefsStore,
        )
        repo.reloadAlbumTreeFromSnapshot()
        assertTrue(repo.leafAlbums.value.isNotEmpty())

        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            onVolumeUiRefresh = { repo.onExternalVolumeMounted(it) },
            onVolumeDisconnected = { id, clear -> repo.onExternalVolumeDisconnected(id, clear) },
        )
        monitor.disconnectNow(libId)
        assertFalse(db.libraryVolumeDao().getById(libId)!!.isOnline)
        assertTrue("Offline cached browse must retain leafAlbums", repo.leafAlbums.value.isNotEmpty())
        assertTrue("Offline cached browse must retain albumTree", repo.albumTree.value.isNotEmpty())

        monitor.close()
        repo.dispose()
    }

    @Test
    fun wifiAndUsbTriggers_probeSmbAndSafVolumes() = runTest {
        val smbLib = "lib-smb"
        val safLib = "lib-saf"
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = smbLib,
                alias = "Router SMB",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.50.1",
                smbPort = 445,
                smbShare = "t7",
                isOnline = false,
            ),
        )
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = safLib,
                alias = "USB OTG",
                transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
                safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3AT7",
                isOnline = false,
            ),
        )

        var smbReachable = true
        var safAvailable = true
        val recordedTimeouts = mutableListOf<Int>()

        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = this,
            tcpProbe = TcpProbe { _, _, timeoutMs ->
                recordedTimeouts += timeoutMs
                smbReachable
            },
            safAvailabilityChecker = { safAvailable },
            backendFactory = StorageBackendFactory { vol, ch -> FakePortableBackend(vol.libraryId, ch) },
        )

        monitor.onWifiAvailable().join()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf(VolumeMountMonitor.DEFAULT_TCP_PROBE_TIMEOUT_MS), recordedTimeouts)
        assertTrue(db.libraryVolumeDao().getById(smbLib)!!.isOnline)
        assertFalse(db.libraryVolumeDao().getById(safLib)!!.isOnline)

        monitor.onUsbAttached().join()
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(db.libraryVolumeDao().getById(safLib)!!.isOnline)

        safAvailable = false
        monitor.onUsbDetached().join()
        advanceTimeBy(500L)
        runCurrent()
        assertFalse(db.libraryVolumeDao().getById(safLib)!!.isOnline)
        assertTrue(db.libraryVolumeDao().getById(smbLib)!!.isOnline)

        monitor.onWifiLost(hasActiveWifi = false).join()
        advanceTimeBy(500L)
        runCurrent()
        assertFalse(db.libraryVolumeDao().getById(smbLib)!!.isOnline)

        monitor.close()
    }

    @Test
    fun removeVolumeCompletely_purgesViaCoordinatorAndDeletesSmbCredentialsWithoutTouchingDisk() = runBlocking {
        val libId = "lib-remove"
        val extPath = "ext://$libId/Trip/img.jpg"
        val localPath = "/storage/emulated/0/DCIM/Camera/local_keep.jpg"

        val diskDir = tempFolder.newFolder("external_disk")
        val diskPhoto = File(diskDir, "img.jpg").apply { writeText("raw-photo-do-not-delete") }
        val localThumbDir = tempFolder.newFolder("local_thumbs")
        val cachedThumb = File(localThumbDir, "ext_thumb.webp").apply { writeText("cached-thumb") }
        val credDir = tempFolder.newFolder("smb_creds")
        val credStore = SmbCredentialStore(
            storageDir = credDir,
            cipherDelegate = SmbCredentialStore.InMemoryAeadCipherDelegate(),
        )
        credStore.putSecret("cred-nas-1", "my-nas-password")
        assertTrue(credStore.hasSecret("cred-nas-1"))

        val shareCache = ExternalShareCache(tempFolder.newFolder("ext_share_remove"), registry)
        registry.register(LocalStorageBackend(libId, diskDir))

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "NAS Remove",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.99",
                smbShare = "share",
                smbCredentialKey = "cred-nas-1",
                isOnline = true,
            ),
        )
        db.syncDeviceCursorDao().upsert(
            SyncDeviceCursorEntity(libraryId = libId, deviceId = "phone-1", lastByteOffset = 128L),
        )
        db.pendingPortableDeltaDao().insert(
            PendingPortableDeltaEntity(
                libraryId = libId,
                opId = "op-1",
                opType = "SET_FAVORITE",
                payloadJson = "{}",
                createdAtMs = 1_000L,
            ),
        )
        insertExternalMedia(libId, extPath, "ext://$libId/Trip", isOnline = true)
        db.thumbnailCacheDao().upsert(
            ThumbnailCacheEntryEntity(
                filePath = extPath,
                sizeClass = ThumbnailIdentity.SIZE_GRID,
                sourceVersion = "sv1|m=1000|s=10|f=-",
                path = cachedThumb.absolutePath,
                byteSize = cachedThumb.length(),
                lastAccessAt = 100L,
                createdAt = 100L,
            ),
        )

        // Unrelated local media item must remain intact
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = localPath,
                    fileName = "local_keep.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 2_000L,
                    modifiedAtMs = 2_000L,
                    parentPath = "/storage/emulated/0/DCIM/Camera",
                    fileSize = 200L,
                    libraryId = null,
                    isOnline = true,
                ),
            ),
        )

        val coordinator = MediaDeletionCoordinator(db, "full")
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            mediaDeletionCoordinator = coordinator,
            externalShareCache = shareCache,
            smbCredentialStore = credStore,
            onVolumeRemoved = { removedId -> registry.unregister(removedId) },
        )

        repo.removeVolumeCompletely(libId)

        assertNull(db.libraryVolumeDao().getById(libId))
        assertTrue(db.syncDeviceCursorDao().getForLibrary(libId).isEmpty())
        assertEquals(0, db.pendingPortableDeltaDao().countForLibrary(libId))
        assertNull(db.mediaDao().getByFilePathLight(extPath))
        assertNull(db.homeMediaSnapshotDao().getByPath(extPath))
        assertTrue(db.thumbnailCacheDao().getByPaths(listOf(extPath)).isEmpty())
        assertFalse(cachedThumb.exists())
        assertFalse("SMB credential must be deleted", credStore.hasSecret("cred-nas-1"))
        assertNull(registry.getBackend(libId))

        // Disk file and local media remain untouched
        assertTrue("External disk file must NEVER be deleted by removeVolumeCompletely", diskPhoto.exists())
        assertNotNull("Unrelated local media must remain intact", db.mediaDao().getByFilePathLight(localPath))

        repo.dispose()
    }

    @Test
    fun removeVolumeCompletely_wiredToVolumeMountMonitor_evictsSmbPoolSessionsAndUnregistersBackend() = runBlocking {
        val libId = "lib-smb-remove"
        val host = "192.168.1.77"
        val share = "photos"
        val sessionClosed = AtomicInteger(0)

        val pool = SmbConnectionPool(
            config = SmbPoolConfig(retryBackoffMs = listOf(1L)),
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession = object : SmbShareSession {
                    private var closedFlag = false
                    override val isConnected: Boolean get() = !closedFlag
                    override fun fileExists(shareRelPosix: String): Boolean = false
                    override fun folderExists(shareRelPosix: String): Boolean = true
                    override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? = null
                    override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> = emptyList()
                    override fun mkdirs(shareRelDirPosix: String) = Unit
                    override fun openInputStream(shareRelPosix: String): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader {
                        throw UnsupportedOperationException()
                    }
                    override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) = Unit
                    override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) = Unit
                    override fun appendLine(shareRelPosix: String, line: String) = Unit
                    override fun deleteFile(shareRelPosix: String): Boolean = false
                    override fun probeWritable(probeShareRelPosix: String): Boolean = true
                    override fun close() {
                        if (!closedFlag) {
                            closedFlag = true
                            sessionClosed.incrementAndGet()
                        }
                    }
                }
            },
            sleeper = {},
        )

        val endpoint = SmbShareKey(host = host, port = 445, share = share)
        pool.acquireLease(endpoint).release()
        assertEquals(1, pool.idleSessionCount(endpoint))

        val volume = LibraryVolumeEntity(
            libraryId = libId,
            alias = "NAS Evict",
            transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
            smbHost = host,
            smbPort = 445,
            smbShare = share,
            isOnline = true,
        )
        db.libraryVolumeDao().upsert(volume)
        registry.register(SmbStorageBackend(volume = volume, pool = pool))
        assertNotNull(registry.getBackend(libId, StorageChannel.SMB))

        val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            smbConnectionPool = pool,
            monitorScope = monitorScope,
        )
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            mediaDeletionCoordinator = MediaDeletionCoordinator(db, "full"),
            onVolumeRemoved = { removedId -> monitor.onVolumeRemoved(removedId) },
        )

        monitor.submitSignal(MountSignal.ProbeAndMount(libId, StorageChannel.SMB))
        repo.removeVolumeCompletely(libId)

        assertNull(db.libraryVolumeDao().getById(libId))
        assertEquals(0, pool.idleSessionCount(endpoint))
        assertTrue("Expected idle SMB session to be closed", sessionClosed.get() >= 1)
        assertNull(registry.getBackend(libId))

        monitor.close()
        monitorScope.cancel()
        pool.close()
        repo.dispose()
    }

    @Test
    fun removeVolumeCompletely_whileSmbSyncBlockedInFlight_cancelsSyncForceClosesActiveSmbSessionAndDeletesPromptly() = runBlocking {
        val libId = "lib-smb-blocked-remove"
        val host = "192.168.1.91"
        val share = "huge_library"
        val extPath = "ext://$libId/Trip/img.jpg"
        val sessionClosedImmediately = CompletableDeferred<Unit>()
        val syncEntered = CompletableDeferred<Unit>()
        val syncCancelled = CompletableDeferred<Unit>()

        val pool = SmbConnectionPool(
            config = SmbPoolConfig(maxSessionsPerShare = 1, retryBackoffMs = listOf(1L)),
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession = object : SmbShareSession {
                    @Volatile
                    private var closedFlag = false
                    override val isConnected: Boolean get() = !closedFlag
                    override fun fileExists(shareRelPosix: String): Boolean = false
                    override fun folderExists(shareRelPosix: String): Boolean = true
                    override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? = null
                    override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> = emptyList()
                    override fun mkdirs(shareRelDirPosix: String) = Unit
                    override fun openInputStream(shareRelPosix: String): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader {
                        throw UnsupportedOperationException()
                    }
                    override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) = Unit
                    override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) = Unit
                    override fun appendLine(shareRelPosix: String, line: String) = Unit
                    override fun deleteFile(shareRelPosix: String): Boolean = false
                    override fun probeWritable(probeShareRelPosix: String): Boolean = true
                    override fun closeImmediate() {
                        closedFlag = true
                        sessionClosedImmediately.complete(Unit)
                    }
                    override fun close() {
                        closedFlag = true
                    }
                }
            },
            sleeper = {},
        )

        val endpoint = SmbShareKey(host = host, port = 445, share = share)
        val volume = LibraryVolumeEntity(
            libraryId = libId,
            alias = "Blocked NAS",
            transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
            smbHost = host,
            smbPort = 445,
            smbShare = share,
            isOnline = true,
        )
        db.libraryVolumeDao().upsert(volume)
        insertExternalMedia(libId, extPath, "ext://$libId/Trip", isOnline = true)
        registry.register(SmbStorageBackend(volume = volume, pool = pool))

        val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            smbConnectionPool = pool,
            monitorScope = monitorScope,
            tcpProbe = TcpProbe { _, _, _ -> true },
            syncExecutor = VolumeSyncExecutor { _, _ ->
                val lease = pool.acquireLease(endpoint)
                try {
                    syncEntered.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    VolumeSyncOutcome.Synced
                } catch (c: CancellationException) {
                    syncCancelled.complete(Unit)
                    throw c
                } finally {
                    lease.release(invalidate = true)
                }
            },
        )
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            mediaDeletionCoordinator = MediaDeletionCoordinator(db, "full"),
            onVolumeRemoved = { removedId -> monitor.onVolumeRemoved(removedId) },
        )

        val syncLaunch = monitorScope.launch {
            monitor.triggerProbeNow(libId, StorageChannel.SMB)
        }
        withTimeout(3_000L) { syncEntered.await() }
        assertEquals(0, pool.availablePermits(endpoint))

        withTimeout(3_000L) {
            repo.removeVolumeCompletely(libId)
        }

        withTimeout(2_000L) {
            sessionClosedImmediately.await()
            syncCancelled.await()
            syncLaunch.join()
        }

        assertNull(db.libraryVolumeDao().getById(libId))
        assertNull(db.mediaDao().getByFilePathLight(extPath))
        assertNull(registry.getBackend(libId))
        assertEquals(1, pool.availablePermits(endpoint))

        monitor.close()
        monitorScope.cancel()
        pool.close()
        repo.dispose()
    }

    @Test
    fun crossChannelSignalBurst_disconnectSmbThenMountSaf_unregistersSmbAndKeepsSaf() = runTest {
        val libId = "lib-dual-debounce"
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "Dual Volume",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.88",
                smbShare = "photos",
                safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3AT7",
                isOnline = true,
            ),
        )

        val smbBackend = FakePortableBackend(libId, StorageChannel.SMB)
        val safBackend = FakePortableBackend(libId, StorageChannel.SAF)
        registry.register(smbBackend)

        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = this,
            safAvailabilityChecker = { true },
            backendFactory = StorageBackendFactory { _, ch ->
                if (ch == StorageChannel.SAF) safBackend else smbBackend
            },
        )

        monitor.submitSignal(MountSignal.Disconnect(libId, StorageChannel.SMB))
        advanceTimeBy(50L)
        runCurrent()
        monitor.submitSignal(MountSignal.ProbeAndMount(libId, StorageChannel.SAF))

        advanceTimeBy(600L)
        advanceUntilIdle()

        // handleDisconnect suspends on DataStore (Dispatchers.IO) outside TestScope's virtual clock;
        // poll briefly on real time and drain TestScope until Disconnect(SMB) + ProbeAndMount(SAF) settle.
        val deadlineMs = System.currentTimeMillis() + 5_000L
        while (
            (registry.getBackend(libId, StorageChannel.SMB) != null ||
                registry.getBackend(libId, StorageChannel.SAF) == null ||
                db.libraryVolumeDao().getById(libId)?.isOnline != true) &&
            System.currentTimeMillis() < deadlineMs
        ) {
            kotlinx.coroutines.withContext(Dispatchers.IO) { Thread.sleep(10L) }
            advanceUntilIdle()
        }

        assertNull("Disconnect(SMB) must not be cancelled by ProbeAndMount(SAF)", registry.getBackend(libId, StorageChannel.SMB))
        assertNotNull("SAF backend must be mounted", registry.getBackend(libId, StorageChannel.SAF))
        assertTrue(db.libraryVolumeDao().getById(libId)!!.isOnline)
        monitor.close()
    }

    @Test
    fun foregroundStart_dualChannelVolume_probesSafWhenWifiDisconnected() = runTest {
        val libId = "lib-dual-fg"
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "Dual FG",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.90",
                smbShare = "photos",
                safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3AT7",
                isOnline = false,
            ),
        )

        val safBackend = FakePortableBackend(libId, StorageChannel.SAF)
        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = this,
            wifiConnectedChecker = { false },
            safAvailabilityChecker = { true },
            backendFactory = StorageBackendFactory { _, ch ->
                if (ch == StorageChannel.SAF) safBackend else null
            },
        )

        monitor.onForegroundStart().join()
        advanceTimeBy(500L)
        advanceUntilIdle()

        assertNotNull("Dual-channel volume must probe SAF on foreground start even when Wi-Fi is off", registry.getBackend(libId, StorageChannel.SAF))
        assertNull(registry.getBackend(libId, StorageChannel.SMB))
        assertTrue(db.libraryVolumeDao().getById(libId)!!.isOnline)
        monitor.close()
    }

    @Test
    fun foregroundStart_onlineSmbWithVpnOrNoWifiFlag_tcpProbesInsteadOfBlindDisconnect() = runTest {
        val libId = "lib-online-vpn"
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "VPN SMB",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "100.100.0.6",
                smbShare = "media",
                isOnline = true,
            ),
        )
        val probeCalls = AtomicInteger(0)
        val fakeBackend = FakePortableBackend(libId, StorageChannel.SMB)
        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = this,
            tcpProbe = TcpProbe { _, _, _ ->
                probeCalls.incrementAndGet()
                true
            },
            wifiConnectedChecker = { false },
            backendFactory = StorageBackendFactory { _, _ -> fakeBackend },
        )

        monitor.onForegroundStart().join()
        advanceTimeBy(500L)
        advanceUntilIdle()

        assertEquals(1, probeCalls.get())
        assertTrue("Online SMB reachable via VPN must stay online even if wifiConnectedChecker is false", db.libraryVolumeDao().getById(libId)!!.isOnline)
        monitor.close()
    }

    @Test
    fun transientSingleTcpProbeOrSyncFailure_keepsOnlineVolumeMounted() = runTest {
        val libId = "lib-transient"
        val extPath = "ext://$libId/Trip/p1.jpg"
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "Hiccup SMB",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.40",
                smbShare = "photos",
                isOnline = true,
            ),
        )
        insertExternalMedia(libId, extPath, isOnline = true)

        val fakeBackend = FakePortableBackend(libId, StorageChannel.SMB)
        registry.register(fakeBackend)

        val probeAttempt = AtomicInteger(0)
        var failSyncOnce = true
        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = this,
            tcpProbe = TcpProbe { _, _, _ ->
                // 1st probe fails (waking HDD), 2nd retry succeeds; 3rd probe (after transient sync fail) succeeds
                probeAttempt.incrementAndGet() != 1
            },
            backendFactory = StorageBackendFactory { _, _ -> fakeBackend },
            syncExecutor = VolumeSyncExecutor { _, _ ->
                if (failSyncOnce) {
                    failSyncOnce = false
                    VolumeSyncOutcome.Failed(java.io.IOException("Transient read hiccup"))
                } else {
                    VolumeSyncOutcome.Synced
                }
            },
        )

        monitor.triggerProbeNow(libId, StorageChannel.SMB)
        advanceUntilIdle()

        assertTrue("Retry probe + transient sync failure while reachable must keep volume online", db.libraryVolumeDao().getById(libId)!!.isOnline)
        assertTrue(db.mediaDao().getByFilePathLight(extPath)!!.isOnline)
        assertTrue("Expected at least 3 TCP probes (initial fail, retry ok, post-sync check ok)", probeAttempt.get() >= 3)
        monitor.close()
    }

    @Test
    fun externalVolumeMountAndDisconnect_refreshAndClearRecommendations() = runBlocking {
        val libId = "lib-rec"
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            mediaDeletionCoordinator = MediaDeletionCoordinator(db, "full"),
        )
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "PC Gallery",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.50",
                smbShare = "gallery",
                isOnline = true,
            ),
        )
        val dir = "ext://$libId/Vacation"
        val items = (1..5).map { idx ->
            val fp = "$dir/img_$idx.jpg"
            MediaEntity(
                filePath = fp,
                fileName = "img_$idx.jpg",
                mediaType = MediaType.IMAGE,
                capturedAtMs = 1_700_000_000_000L + idx * 60_000L,
                modifiedAtMs = 1_700_000_000_000L + idx * 60_000L,
                parentPath = dir,
                fileSize = 1024L,
                libraryId = libId,
                relativePath = "Vacation/img_$idx.jpg",
                isOnline = true,
            )
        }
        db.mediaDao().insertAll(items)
        db.homeMediaSnapshotDao().replaceFromCanonical(1L)
        db.albumSnapshotDao().replaceSnapshot(
            entries = listOf(
                AlbumSnapshotDirectoryEntity(
                    directoryPath = dir,
                    mediaCount = items.size,
                    latestCapturedAtMs = items.last().capturedAtMs,
                    coverThumbnailPath = null,
                    coverFilePath = items.last().filePath,
                    snapshotVersion = 1L,
                ),
            ),
            version = 1L,
            updatedAtMs = 1_000L,
        )

        repo.onExternalVolumeMounted(libId)
        val populated = kotlinx.coroutines.withTimeout(5_000L) {
            repo.recommendations.first { it.isNotEmpty() }
        }
        assertTrue("Recommendations should include mounted external media", populated.isNotEmpty())
        assertTrue(populated.flatMap { it.mediaItems }.any { it.filePath.startsWith("ext://$libId/") })

        repo.disconnectVolume(libId, clearExternalThumbs = false)
        assertTrue("Disconnecting external volume must clear offline external recommendations", repo.recommendations.value.isEmpty())
        repo.dispose()
    }

    @Test
    fun externalVolumePreferencesStore_persistsMountTogglesAndClearThumbsDefault() = runBlocking {
        assertEquals("local_album_external_volumes", ExternalVolumePreferencesStore.DATASTORE_NAME)
        val storeFile = File(tempFolder.newFolder("ds_ext_vol"), "local_album_external_volumes.preferences_pb")

        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store1 = ExternalVolumePreferencesStore(
            PreferenceDataStoreFactory.create(scope = scope1, produceFile = { storeFile }),
        )

        // Verify defaults
        val defaults = store1.currentSnapshot()
        assertTrue(defaults.autoMountSmbOnWifi)
        assertTrue(defaults.autoMountUsbOnAttach)
        assertTrue(defaults.foregroundProbeEnabled)
        assertFalse(defaults.clearThumbsOnDisconnectDefault)
        assertFalse(defaults.autoLanUpgradeOnWifiCharging)

        store1.setAutoMountSmbOnWifi(false)
        store1.setAutoMountUsbOnAttach(false)
        store1.setForegroundProbeEnabled(false)
        store1.setClearThumbsOnDisconnectDefault(true)
        store1.setAutoLanUpgradeOnWifiCharging(true)
        scope1.coroutineContext.job.cancelAndJoin()

        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store2 = ExternalVolumePreferencesStore(
            PreferenceDataStoreFactory.create(scope = scope2, produceFile = { storeFile }),
        )

        assertFalse(store2.autoMountSmbOnWifi.first())
        assertFalse(store2.autoMountUsbOnAttach.first())
        assertFalse(store2.foregroundProbeEnabled.first())
        assertTrue(store2.clearThumbsOnDisconnectDefault.first())
        assertTrue(store2.autoLanUpgradeOnWifiCharging.first())

        scope2.coroutineContext.job.cancelAndJoin()
    }

    private suspend fun insertExternalMedia(
        libraryId: String,
        filePath: String,
        parentPath: String = filePath.substringBeforeLast('/'),
        isOnline: Boolean = true,
    ) {
        val relPath = MediaLocator.parseExternalPath(filePath)?.relativePath ?: "img.jpg"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = filePath,
                    fileName = relPath.substringAfterLast('/'),
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    parentPath = parentPath,
                    fileSize = 100L,
                    libraryId = libraryId,
                    relativePath = relPath,
                    isOnline = true,
                ),
            ),
        )
        db.homeMediaSnapshotDao().replaceFromCanonical(1L)
        if (!isOnline) {
            db.mediaDao().setVolumeOnlineState(libraryId, false)
        }
    }

    private suspend fun AppDatabase.withTransactionShim(libraryId: String, online: Boolean) {
        libraryVolumeDao().setOnlineState(libraryId, online)
        mediaDao().setVolumeOnlineState(libraryId, online)
    }
}
