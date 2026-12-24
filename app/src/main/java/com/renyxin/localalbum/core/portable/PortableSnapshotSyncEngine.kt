package com.renyxin.localalbum.core.portable

import androidx.room.withTransaction
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SmbIoPriority
import com.renyxin.localalbum.core.storage.SmbPriorityContext
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.AnalysisStateEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterPrototypeEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.PendingPortableDeltaEntity
import com.renyxin.localalbum.data.db.entity.SyncDeviceCursorEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

data class PortableSyncProgress(
    val libraryId: String,
    val alias: String,
    val phase: SyncPhase,
    val stageLabel: String,
    val completedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val completedShards: Int = 0,
    val totalShards: Int = 0,
    val mediaReady: Boolean = false,
    val bytesPerSec: Long = 0L,
) {
    enum class SyncPhase {
        CONNECTING,
        SYNCING_MEDIA,
        SYNCING_AI,
        FINALIZING,
    }

    val fraction: Float
        get() = when {
            totalBytes > 0L -> (completedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            totalShards > 0 -> (completedShards.toFloat() / totalShards.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

/**
 * Bidirectional portable library sync engine bridging `.localalbum/` (`snapshots/`, `patches/`,
 * `deltas/`) with local Room v37 tables and [ExternalTrashPurgePort].
 *
 * Guarantees:
 * - Flush-before-pull: flushes [pending_portable_deltas] to `.localalbum/deltas/<deviceId>.ndjson`
 *   on writable backends before pulling remote changes; retains them intact on read-only mounts.
 * - ~0.2s fast-path reconnect when snapshotVersion, patches digest, deltas digest, and pending count match.
 * - Verified snapshot shard streaming (`sha256` + `byteSize`), uncompacted patch overlay with monotonic
 *   tier rank (`LOCAL < MOBILE_FALLBACK < PC_HIGH`), and tail-read incremental deltas with LWW
 *   `(timestampMs, deviceId)` and `ALBUM_MOVE` cycle rejection.
 * - Verbatim `faceKey` preservation from snapshots/patches without Float re-quantization.
 * - Strict `lite` gating: skips all AI tables, OCR, `aiLabels`, `feature_store`, and faces.
 * - Always calls [CompactQuantizedVectorIndex.invalidate] on sync and routes all Room deletions
 *   through [MediaDeletionCoordinator.purge].
 */
class PortableSnapshotSyncEngine(
    private val database: AppDatabase,
    private val storageBackendRegistry: StorageBackendRegistry,
    private val mediaDeletionCoordinator: MediaDeletionCoordinator,
    private val prefsStore: ExternalVolumePreferencesStore? = null,
    private val isLite: Boolean = false,
    private val onVolumeUiRefresh: suspend (String) -> Unit = {},
    private val onLeaseObserved: suspend (String, PortableLeaseStatus?) -> Unit = { _, _ -> },
    private val onPreliminaryMediaReady: suspend (String) -> Unit = {},
    private val onSyncProgress: (String, PortableSyncProgress?) -> Unit = { _, _ -> },
    private val stagingDirProvider: () -> File? = { null },
    private val onRemotePathsInvalidated: (suspend (Collection<String>) -> Unit)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    fallbackDeviceId: String = "and-${UUID.randomUUID().toString().replace("-", "").take(16)}",
) : VolumeSyncExecutor, ExternalTrashPurgePort {

    private val defaultDeviceId = fallbackDeviceId
    private val volumeMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeSyncJobs = ConcurrentHashMap<String, MutableSet<Job>>()
    private val activeStreams = ConcurrentHashMap<String, MutableSet<Closeable>>()
    private val inMemoryAppliedPatches = ConcurrentHashMap<String, MutableSet<String>>()
    private val monotonicClock = AtomicLong(0L)

    private class SnapshotIntegrityException(message: String) : IOException(message)

    private class ShardTask(
        val tableName: String,
        val shard: SnapshotShardSpec,
        val parseJson: Boolean,
        val isLastShardOfTable: Boolean,
    )

    private class VerifiedShardData(
        val memoryBytes: ByteArray?,
        val stagingFile: File?,
    ) : Closeable {
        override fun close() {
            stagingFile?.let { file ->
                if (file.exists()) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    private class ShardProgressTracker(
        private val libraryId: String,
        private val alias: String,
        val totalBytes: Long,
        val totalShards: Int,
        private val onProgress: (String, PortableSyncProgress?) -> Unit,
    ) {
        private val completedBytes = AtomicLong(0L)
        private val completedShards = AtomicInteger(0)
        private val lastEmitNanos = AtomicLong(0L)
        private val currentBytesPerSec = AtomicLong(0L)
        private val speedLock = Any()
        private var speedWindowStartNanos: Long = System.nanoTime()
        private var speedWindowStartBytes: Long = 0L

        @Volatile
        var phase: PortableSyncProgress.SyncPhase = PortableSyncProgress.SyncPhase.SYNCING_MEDIA

        @Volatile
        var stageLabel: String = "正在同步媒体目录…"

        @Volatile
        var mediaReady: Boolean = false

        fun addBytes(delta: Long) {
            if (delta <= 0L) return
            val totalNow = completedBytes.addAndGet(delta)
            updateSpeedWindow(totalNow)
            emit(force = false)
        }

        fun incrementShards() {
            completedShards.incrementAndGet()
            updateSpeedWindow(completedBytes.get())
            emit(force = true)
        }

        private fun updateSpeedWindow(totalNow: Long) {
            val now = System.nanoTime()
            synchronized(speedLock) {
                val elapsed = now - speedWindowStartNanos
                if (elapsed >= SPEED_WINDOW_NANOS) {
                    val deltaBytes = (totalNow - speedWindowStartBytes).coerceAtLeast(0L)
                    val instantRate = if (elapsed > 0L) {
                        (deltaBytes * 1_000_000_000L) / elapsed
                    } else {
                        0L
                    }
                    val prev = currentBytesPerSec.get()
                    val blended = if (prev > 0L) (prev + instantRate) / 2L else instantRate
                    currentBytesPerSec.set(blended)
                    speedWindowStartNanos = now
                    speedWindowStartBytes = totalNow
                }
            }
        }

        fun emit(force: Boolean = false) {
            val now = System.nanoTime()
            if (!force) {
                val prev = lastEmitNanos.get()
                if (prev != 0L && (now - prev) < PROGRESS_EMIT_INTERVAL_NANOS) {
                    return
                }
                if (!lastEmitNanos.compareAndSet(prev, now)) {
                    return
                }
            } else {
                lastEmitNanos.set(now)
            }
            onProgress(
                libraryId,
                PortableSyncProgress(
                    libraryId = libraryId,
                    alias = alias,
                    phase = phase,
                    stageLabel = stageLabel,
                    completedBytes = completedBytes.get(),
                    totalBytes = totalBytes,
                    completedShards = completedShards.get(),
                    totalShards = totalShards,
                    mediaReady = mediaReady,
                    bytesPerSec = currentBytesPerSec.get(),
                ),
            )
        }
    }

    fun cancelActiveSync(libraryId: String) {
        activeSyncJobs[libraryId]?.toList()?.forEach { job ->
            job.cancel(CancellationException("Sync cancelled for volume $libraryId"))
        }
        activeStreams[libraryId]?.toList()?.forEach { stream ->
            runCatching { stream.close() }
        }
    }

    private data class SnapshotShardSpec(
        val name: String,
        val relPath: String,
        val sha256: String,
        val byteSize: Long,
        val recordCount: Int,
    )

    private data class SnapshotManifestInfo(
        val libraryId: String,
        val snapshotVersion: String,
        val shards: List<SnapshotShardSpec>,
        val compactedPatches: Set<String>,
        val compactedDeltaOffsets: Map<String, Long>,
    )

    private data class PatchArchiveData(
        val createdAtMs: Long,
        val filename: String,
        val relPath: String,
        val tables: Map<String, List<JSONObject>>,
    )

    private data class AlbumState(
        var albumId: Long,
        var albumUuid: String,
        var parentId: Long?,
        var parentUuid: String?,
        var name: String,
        var coverPath: String?,
        var sortOrder: Int,
        var createdAtMs: Long,
        var updatedAtMs: Long,
        var isDeleted: Boolean,
    )

    private data class TagState(
        var tagId: Long,
        var tagUuid: String,
        var name: String,
        var normalizedName: String,
        var colorHex: String?,
        var pinned: Boolean,
        var createdAtMs: Long,
        var updatedAtMs: Long,
        var isDeleted: Boolean,
    )

    override suspend fun syncOnMount(
        volume: LibraryVolumeEntity,
        backend: StorageBackend,
    ): VolumeSyncOutcome = mountAndSync(volume, backend)

    suspend fun mountAndSync(
        volume: LibraryVolumeEntity,
        backend: StorageBackend,
    ): VolumeSyncOutcome = withContext(Dispatchers.IO + SmbPriorityContext(SmbIoPriority.BACKGROUND)) {
        val currentJob = coroutineContext[Job]
        val jobSet = if (currentJob != null) {
            activeSyncJobs.computeIfAbsent(volume.libraryId) { ConcurrentHashMap.newKeySet() }.also {
                it.add(currentJob)
            }
        } else {
            null
        }
        val mutex = volumeMutexes.computeIfAbsent(volume.libraryId) { Mutex() }
        try {
            mutex.withLock {
                mountAndSyncLocked(volume, backend)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            VolumeSyncOutcome.Failed(t)
        } finally {
            if (currentJob != null) {
                jobSet?.remove(currentJob)
            }
        }
    }

    suspend fun flushPendingIfOnlineAndWritable(libraryIds: Collection<String>) =
        withContext(Dispatchers.IO + SmbPriorityContext(SmbIoPriority.BACKGROUND)) {
        for (libraryId in libraryIds.distinct()) {
            if (libraryId.isBlank()) continue
            val mutex = volumeMutexes.computeIfAbsent(libraryId) { Mutex() }
            mutex.withLock {
                val vol = database.libraryVolumeDao().getById(libraryId) ?: return@withLock
                if (!vol.isOnline) return@withLock
                val backend = storageBackendRegistry.getBackend(libraryId) ?: return@withLock
                if (!backend.isWritable) return@withLock
                val flushed = flushPendingDeltasLocked(libraryId, backend)
                if (flushed > 0) {
                    val deltasEntries = listNonDirEntries(backend, VolumeMountMonitor.DELTAS_DIR_REL)
                    val deltasDigest = VolumeMountMonitor.computeEntriesDigest(deltasEntries)
                    database.libraryVolumeDao().updateSyncState(
                        libraryId = libraryId,
                        snapshotVersion = vol.lastSnapshotVersion,
                        patchesDigest = vol.lastPatchesDigest,
                        deltasDigest = deltasDigest,
                        flushedAtMs = clockMs(),
                    )
                }
            }
        }
    }

    private suspend fun mountAndSyncLocked(
        initialVolume: LibraryVolumeEntity,
        backend: StorageBackend,
    ): VolumeSyncOutcome {
        val libraryId = initialVolume.libraryId
        val volume = database.libraryVolumeDao().getById(libraryId) ?: initialVolume
        try {
            onSyncProgress(
                libraryId,
                PortableSyncProgress(
                    libraryId = libraryId,
                    alias = volume.alias,
                    phase = PortableSyncProgress.SyncPhase.CONNECTING,
                    stageLabel = "正在检查外置库快照…",
                ),
            )
            currentCoroutineContext().ensureActive()

            // 1. Flush-before-pull: persist offline local edits to deltas/<deviceId>.ndjson first
            if (backend.isWritable) {
                flushPendingDeltasLocked(libraryId, backend)
            }
            currentCoroutineContext().ensureActive()

            // 2. Inspect manifest, locks/scan.lease.json, patches/, and deltas/
            val leaseStatus = runCatching {
                val probe = PortableLibraryProbe(database, storageBackendRegistry, clockMs = clockMs)
                probe.readActiveLeaseStatus(volume, backend)
            }.getOrNull()
            onLeaseObserved(libraryId, leaseStatus)
            currentCoroutineContext().ensureActive()

            val manifest = readSnapshotManifestIfPresent(backend)
            val patchesEntries = listNonDirEntries(backend, VolumeMountMonitor.PATCHES_DIR_REL)
                .filter { it.name.lowercase(Locale.ROOT).endsWith(".zip") }
            val deltasEntries = listNonDirEntries(backend, VolumeMountMonitor.DELTAS_DIR_REL)
                .filter { it.name.lowercase(Locale.ROOT).endsWith(".ndjson") }

            val patchesDigest = VolumeMountMonitor.computeEntriesDigest(patchesEntries)
            val deltasDigest = VolumeMountMonitor.computeEntriesDigest(deltasEntries)
            val pendingCount = database.pendingPortableDeltaDao().countForLibrary(libraryId)

            val patchesMatch = (volume.lastPatchesDigest == null && patchesEntries.isEmpty()) ||
                volume.lastPatchesDigest == patchesDigest
            val deltasMatch = (volume.lastDeltasDigest == null && deltasEntries.isEmpty()) ||
                volume.lastDeltasDigest == deltasDigest

            val canFastReconnect = manifest != null &&
                volume.lastSnapshotVersion == manifest.snapshotVersion &&
                patchesMatch &&
                deltasMatch &&
                pendingCount == 0

            if (canFastReconnect) {
                val mountedAt = clockMs()
                database.withTransaction {
                    database.libraryVolumeDao().setOnlineState(libraryId, true, mountedAt)
                    database.mediaDao().setVolumeOnlineState(libraryId, true)
                    database.homeMediaSnapshotDao().backfillExternalLibrary(libraryId)
                }
                CompactQuantizedVectorIndex.invalidate()
                onVolumeUiRefresh(libraryId)
                return VolumeSyncOutcome.FastReconnected
            }

            // 3. Snapshot baseline changed flag (streamed shard-by-shard outside any long DB transaction)
            val snapshotChanged = manifest != null && volume.lastSnapshotVersion != manifest.snapshotVersion
            val hadPriorSnapshot = !volume.lastSnapshotVersion.isNullOrBlank()

            // 4. Load uncompacted patches/*.zip
            val prevAppliedPatches = if (snapshotChanged) {
                emptySet()
            } else {
                loadAppliedPatchIds(libraryId)
            }
            val compactedSet = manifest?.compactedPatches.orEmpty()
            val uncompactedPatches = loadUncompactedPatches(
                libraryId = libraryId,
                backend = backend,
                patchesEntries = patchesEntries.map { it.relPath },
                compactedPatches = compactedSet,
                alreadyAppliedPatches = prevAppliedPatches,
            )
            currentCoroutineContext().ensureActive()

            // 5. Tail-read incremental deltas/*.ndjson
            val existingCursors = database.syncDeviceCursorDao().getForLibrary(libraryId)
                .associateBy { it.deviceId }
            val seenOpIds = LinkedHashSet<String>()
            val deltaOps = ArrayList<PortableDeltaCodec.DeltaOp>()
            val updatedCursors = ArrayList<SyncDeviceCursorEntity>()
            val now = clockMs()

            for (entry in deltasEntries) {
                currentCoroutineContext().ensureActive()
                val deviceId = entry.name.removeSuffix(".ndjson").removeSuffix(".NDJSON")
                if (deviceId.isBlank()) continue
                val rawBytes = readAllBytesCancellable(libraryId, backend, entry.relPath)
                val compactedOffset = manifest?.compactedDeltaOffsets?.get(deviceId) ?: 0L
                val prevOffset = existingCursors[deviceId]?.lastByteOffset ?: 0L
                var startOffset = maxOf(prevOffset, compactedOffset)
                if (startOffset < 0L || startOffset > rawBytes.size.toLong()) {
                    startOffset = 0L
                }
                val parsed = PortableDeltaCodec.parseNdjsonTail(
                    bytes = rawBytes,
                    startOffset = startOffset,
                    seenOpIds = seenOpIds,
                )
                deltaOps += parsed.ops
                val newOffset = startOffset + parsed.consumedBytes
                val lastOpId = parsed.ops.lastOrNull()?.opId ?: existingCursors[deviceId]?.lastOpId
                updatedCursors += SyncDeviceCursorEntity(
                    libraryId = libraryId,
                    deviceId = deviceId,
                    lastByteOffset = newOffset,
                    lastOpId = lastOpId,
                    updatedAtMs = now,
                )
            }
            val sortedDeltaOps = PortableDeltaCodec.sortDeterministic(deltaOps)

            // 6. If !backend.isWritable and offline edits remain in pending_portable_deltas,
            // collect them to re-apply after remote state so offline edits are never clobbered.
            val remainingPending = if (!backend.isWritable && pendingCount > 0) {
                collectPendingOpsForReplay(libraryId, deviceIdForSync())
            } else {
                emptyList()
            }

            val pathsToPurge = LinkedHashSet<String>()
            val touchedPaths = LinkedHashSet<String>()
            val syncedOnlinePaths = LinkedHashSet<String>()

            val lwwClocks = HashMap<String, Pair<Long, String>>()
            val pathByMediaKey = loadExistingMediaKeyMap(libraryId)
            val tombstones = HashSet<String>()

            val albumsByUuid = LinkedHashMap<String, AlbumState>()
            val albumUuidById = HashMap<Long, String>()
            val existingAlbums = database.customAlbumDao().getAllAlbumsIncludingDeleted()
            val blankAlbumUuids = existingAlbums.filter { it.albumUuid.isBlank() }
            if (blankAlbumUuids.isNotEmpty()) {
                database.withTransaction {
                    for (alb in blankAlbumUuids) {
                        database.customAlbumDao().updateAlbumUuid(alb.albumId, "alb-${alb.albumId}", alb.updatedAtMs)
                    }
                }
            }
            for (alb in existingAlbums) {
                val uuid = alb.albumUuid.ifBlank { "alb-${alb.albumId}" }
                albumUuidById[alb.albumId] = uuid
                albumsByUuid[uuid] = AlbumState(
                    albumId = alb.albumId,
                    albumUuid = uuid,
                    parentId = alb.parentId,
                    parentUuid = null,
                    name = alb.name,
                    coverPath = alb.coverPath,
                    sortOrder = alb.sortOrder,
                    createdAtMs = alb.createdAtMs,
                    updatedAtMs = alb.updatedAtMs,
                    isDeleted = alb.isDeleted,
                )
                seedLwwClock(lwwClocks, "album:$uuid:upsert", alb.updatedAtMs)
                seedLwwClock(lwwClocks, "album:$uuid:isDeleted", alb.updatedAtMs)
                seedLwwClock(lwwClocks, "album:$uuid:parentUuid", alb.updatedAtMs)
            }
            for (state in albumsByUuid.values) {
                state.parentUuid = state.parentId?.let { albumUuidById[it] }
            }

            val tagsByUuid = LinkedHashMap<String, TagState>()
            val tagsByNorm = HashMap<String, TagState>()
            val tagUuidById = HashMap<Long, String>()
            val tagUuidAliasForRefs = HashMap<String, String>()
            val existingTags = database.userTagDao().getAllTagsIncludingDeleted()
            val blankTagUuids = existingTags.filter { it.tagUuid.isBlank() }
            if (blankTagUuids.isNotEmpty()) {
                database.withTransaction {
                    for (tag in blankTagUuids) {
                        database.userTagDao().updateTagUuid(tag.tagId, "tag-${tag.tagId}", tag.updatedAtMs)
                    }
                }
            }
            for (tag in existingTags) {
                val uuid = tag.tagUuid.ifBlank { "tag-${tag.tagId}" }
                tagUuidById[tag.tagId] = uuid
                val st = TagState(
                    tagId = tag.tagId,
                    tagUuid = uuid,
                    name = tag.name,
                    normalizedName = tag.normalizedName,
                    colorHex = tag.colorHex,
                    pinned = tag.pinned,
                    createdAtMs = tag.createdAtMs,
                    updatedAtMs = tag.updatedAtMs,
                    isDeleted = tag.isDeleted,
                )
                tagsByUuid[uuid] = st
                tagsByNorm[tag.normalizedName] = st
                seedLwwClock(lwwClocks, "tag:$uuid:upsert", tag.updatedAtMs)
                seedLwwClock(lwwClocks, "tag:$uuid:isDeleted", tag.updatedAtMs)
            }

            // 6a. Stream & verify snapshot shards outside DB transactions; commit in short batches
            if (snapshotChanged) {
                cleanupStaleStagingFiles(libraryId)
                val preExistingLibPaths = collectAllMediaPathsForLibrary(libraryId)
                val seenMediaPaths = LinkedHashSet<String>()
                try {
                    applyVerifiedSnapshotStreaming(
                        manifest = manifest!!,
                        backend = backend,
                        libraryId = libraryId,
                        alias = volume.alias,
                        hadPriorSnapshot = hadPriorSnapshot,
                        now = now,
                        lwwClocks = lwwClocks,
                        pathByMediaKey = pathByMediaKey,
                        tombstones = tombstones,
                        albumsByUuid = albumsByUuid,
                        albumUuidById = albumUuidById,
                        tagsByUuid = tagsByUuid,
                        tagsByNorm = tagsByNorm,
                        tagUuidById = tagUuidById,
                        tagUuidAliasForRefs = tagUuidAliasForRefs,
                        pathsToPurge = pathsToPurge,
                        touchedPaths = touchedPaths,
                        syncedOnlinePaths = syncedOnlinePaths,
                        seenMediaPaths = seenMediaPaths,
                    )
                } catch (e: SnapshotIntegrityException) {
                    val newlyInserted = seenMediaPaths - preExistingLibPaths
                    if (newlyInserted.isNotEmpty()) {
                        runCatching {
                            mediaDeletionCoordinator.purge(newlyInserted, removeFromHomeSnapshot = true)
                            onRemotePathsInvalidated?.invoke(newlyInserted)
                            database.withTransaction {
                                val summaries = database.mediaDao().getDirectorySummaries()
                                database.albumSnapshotDao().rebuildFromDirectorySummaries(
                                    summaries = summaries,
                                    version = clockMs(),
                                    updatedAtMs = clockMs(),
                                )
                            }
                        }
                    }
                    throw e
                }
                // Remove external items of this library no longer present in the new snapshot
                for (existingPath in preExistingLibPaths) {
                    if (existingPath !in seenMediaPaths) {
                        pathsToPurge += existingPath
                    }
                }
            }

            ensureVolumeActive(libraryId)
            onSyncProgress(
                libraryId,
                PortableSyncProgress(
                    libraryId = libraryId,
                    alias = volume.alias,
                    phase = PortableSyncProgress.SyncPhase.FINALIZING,
                    stageLabel = "正在完成索引更新…",
                    mediaReady = snapshotChanged,
                ),
            )

            // 6b–6d. Apply patches, deltas, cursors, and syncState atomically in a short DB-only transaction
            database.withTransaction {
                if (database.libraryVolumeDao().getById(libraryId) == null) {
                    throw CancellationException("Volume $libraryId was removed during sync")
                }

                val patchMediaPaths = LinkedHashSet<String>()
                for (patch in uncompactedPatches) {
                    patchMediaPaths += applyTableSet(
                        libraryId = libraryId,
                        tables = patch.tables,
                        isPatch = true,
                        now = now,
                        lwwClocks = lwwClocks,
                        pathByMediaKey = pathByMediaKey,
                        tombstones = tombstones,
                        albumsByUuid = albumsByUuid,
                        albumUuidById = albumUuidById,
                        tagsByUuid = tagsByUuid,
                        tagsByNorm = tagsByNorm,
                        tagUuidById = tagUuidById,
                        tagUuidAliasForRefs = tagUuidAliasForRefs,
                        pathsToPurge = pathsToPurge,
                        touchedPaths = touchedPaths,
                        syncedOnlinePaths = syncedOnlinePaths,
                    )
                }
                if (patchMediaPaths.isNotEmpty()) {
                    // Preserve active media introduced/updated by uncompacted patches across snapshot advances
                    // unless explicitly tombstoned in a snapshot/patch or purged by a later delta.
                    pathsToPurge.removeAll(patchMediaPaths - tombstones)
                }

                // Ensure volume media is marked online before deltas / FTS sync
                database.mediaDao().setVolumeOnlineState(libraryId, true)

                // 6c. Apply incremental deltas + any un-flushed local pending ops on read-only mounts
                val allReplayOps = if (remainingPending.isEmpty()) {
                    sortedDeltaOps
                } else {
                    PortableDeltaCodec.sortDeterministic(sortedDeltaOps + remainingPending)
                }

                for (op in allReplayOps) {
                    applyDeltaOp(
                        op = op,
                        libraryId = libraryId,
                        lwwClocks = lwwClocks,
                        pathByMediaKey = pathByMediaKey,
                        albumsByUuid = albumsByUuid,
                        albumUuidById = albumUuidById,
                        tagsByUuid = tagsByUuid,
                        tagsByNorm = tagsByNorm,
                        tagUuidById = tagUuidById,
                        tagUuidAliasForRefs = tagUuidAliasForRefs,
                        pathsToPurge = pathsToPurge,
                        touchedPaths = touchedPaths,
                    )
                }

                // 6d. Update cursors and volume sync state
                for (cursor in updatedCursors) {
                    database.syncDeviceCursorDao().upsert(cursor)
                }
                database.libraryVolumeDao().setOnlineState(libraryId, true, now)
                database.libraryVolumeDao().updateSyncState(
                    libraryId = libraryId,
                    snapshotVersion = manifest?.snapshotVersion ?: volume.lastSnapshotVersion,
                    patchesDigest = patchesDigest,
                    deltasDigest = deltasDigest,
                    flushedAtMs = now,
                )
            }

            // 6e. Rebuild FTS & home timeline projection in short chunked transactions
            val activeTouched = (touchedPaths - pathsToPurge).toList()
            if (activeTouched.isNotEmpty()) {
                activeTouched.chunked(500).forEach { chunk ->
                    ensureVolumeActive(libraryId)
                    database.withTransaction {
                        database.mediaDao().syncFtsRowsFromMainTable(chunk)
                        database.homeMediaSnapshotDao().upsertExternalFromCanonical(chunk)
                    }
                }
            }
            if (syncedOnlinePaths.isNotEmpty()) {
                val activeSynced = (syncedOnlinePaths - pathsToPurge).toList()
                if (activeSynced.isNotEmpty()) {
                    activeSynced.chunked(500).forEach { chunk ->
                        ensureVolumeActive(libraryId)
                        database.withTransaction {
                            database.homeMediaSnapshotDao().upsertExternalFromCanonical(chunk)
                        }
                    }
                }
            }

            // Refresh directory snapshot for AlbumRepository tree
            ensureVolumeActive(libraryId)
            database.withTransaction {
                val summaries = database.mediaDao().getDirectorySummaries()
                database.albumSnapshotDao().rebuildFromDirectorySummaries(
                    summaries = summaries,
                    version = now,
                    updatedAtMs = now,
                )
            }

            // 7. Route all purged paths through MediaDeletionCoordinator.purge (never mediaDao.deleteByPaths directly!)
            if (pathsToPurge.isNotEmpty()) {
                ensureVolumeActive(libraryId)
                mediaDeletionCoordinator.purge(pathsToPurge, removeFromHomeSnapshot = true)
                onRemotePathsInvalidated?.invoke(pathsToPurge)
                database.withTransaction {
                    val summaries = database.mediaDao().getDirectorySummaries()
                    database.albumSnapshotDao().rebuildFromDirectorySummaries(
                        summaries = summaries,
                        version = clockMs(),
                        updatedAtMs = clockMs(),
                    )
                }
            }

            // 8. Persist applied patch filenames
            if (uncompactedPatches.isNotEmpty() || snapshotChanged) {
                val nextApplied = (prevAppliedPatches + uncompactedPatches.map { it.filename })
                    .filterNot { it in compactedSet }
                    .toSet()
                saveAppliedPatchIds(libraryId, nextApplied)
            }

            CompactQuantizedVectorIndex.invalidate()
            onVolumeUiRefresh(libraryId)
            return VolumeSyncOutcome.Synced
        } finally {
            onSyncProgress(libraryId, null)
        }
    }

    private suspend fun ensureVolumeActive(libraryId: String) {
        currentCoroutineContext().ensureActive()
        if (database.libraryVolumeDao().getById(libraryId) == null) {
            throw CancellationException("Volume $libraryId was removed during sync")
        }
    }

    private fun resolveStagingDir(): File {
        val provided = stagingDirProvider()
        val dir = provided ?: File(System.getProperty("java.io.tmpdir") ?: ".", "localalbum_portable_sync_staging")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun cleanupStaleStagingFiles(libraryId: String) {
        runCatching {
            val dir = stagingDirProvider() ?: return@runCatching
            if (!dir.exists()) return@runCatching
            val prefix = "shard_${libraryId}_"
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith(prefix) && file.name.endsWith(".tmp")) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    private suspend fun <T> withCancellableStream(
        libraryId: String,
        backend: StorageBackend,
        relPath: String,
        block: suspend (InputStream) -> T,
    ): T {
        val rawStream = withContext(SmbPriorityContext(SmbIoPriority.PREFETCH)) {
            backend.openInputStream(relPath)
        }
        val streamSet = activeStreams.computeIfAbsent(libraryId) { ConcurrentHashMap.newKeySet() }
        streamSet.add(rawStream)
        return try {
            currentCoroutineContext().ensureActive()
            rawStream.use { stream ->
                block(stream)
            }
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            throw t
        } finally {
            streamSet.remove(rawStream)
        }
    }

    private suspend fun readAllBytesCancellable(
        libraryId: String,
        backend: StorageBackend,
        relPath: String,
    ): ByteArray = withCancellableStream(libraryId, backend, relPath) { stream ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(STREAM_IO_BUFFER_BYTES)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = stream.read(buf)
            if (read <= 0) break
            out.write(buf, 0, read)
        }
        out.toByteArray()
    }

    override suspend fun purgeExternalTrashItems(
        extPaths: List<String>,
    ): ExternalTrashPurgePort.PurgeOutcome = withContext(Dispatchers.IO) {
        val distinct = extPaths.distinct().filter { it.isNotBlank() }
        if (distinct.isEmpty()) {
            return@withContext ExternalTrashPurgePort.PurgeOutcome.Completed(emptyList())
        }

        val failedPaths = ArrayList<String>()
        val grouped = LinkedHashMap<String, MutableList<Pair<String, MediaLocator.ExternalPathParts>>>()
        for (path in distinct) {
            val parts = MediaLocator.parseExternalPath(path)
            if (parts == null) {
                failedPaths += path
            } else {
                grouped.getOrPut(parts.libraryId) { mutableListOf() }.add(path to parts)
            }
        }

        // Fail-closed pre-check across all target volumes before any disk/DB mutation
        val deniedPaths = ArrayList<String>()
        val resolvedBackends = HashMap<String, StorageBackend>()
        for ((libraryId, items) in grouped) {
            val volume = database.libraryVolumeDao().getById(libraryId)
            val backend = storageBackendRegistry.getBackend(libraryId)
            if (volume == null || !volume.isOnline || backend == null || !backend.isWritable) {
                deniedPaths += items.map { it.first }
            } else {
                resolvedBackends[libraryId] = backend
            }
        }
        if (deniedPaths.isNotEmpty()) {
            return@withContext ExternalTrashPurgePort.PurgeOutcome.ReadOnlyDenied(deniedPaths)
        }

        val deviceId = deviceIdForSync()
        val purgedPaths = ArrayList<String>()
        val tombstonesToSave = ArrayList<DeletionTombstoneEntity>()

        for ((libraryId, items) in grouped) {
            val mutex = volumeMutexes.computeIfAbsent(libraryId) { Mutex() }
            mutex.withLock {
                val backend = resolvedBackends.getValue(libraryId)
                if (!backend.isWritable) {
                    deniedPaths += items.map { it.first }
                    return@withLock
                }
                val paths = items.map { it.first }
                val mediaByPath = database.mediaDao().getByFilePathsLight(paths).associateBy { it.filePath }
                val facesByPath = database.faceDao().getByFilePaths(paths).groupBy { it.filePath }

                for ((extPath, parts) in items) {
                    val entity = mediaByPath[extPath]
                    val mediaKey = entity?.mediaKey?.takeIf { it.isNotBlank() }
                    val deletedSource = runCatching {
                        val existed = backend.exists(parts.relativePath)
                        if (!existed) true else backend.deleteFile(parts.relativePath)
                    }.getOrElse { false }

                    if (!deletedSource) {
                        failedPaths += extPath
                        continue
                    }

                    // Best-effort thumbnail cleanup on portable store
                    if (mediaKey != null) {
                        runCatching { backend.deleteFile(MediaLocator.thumbRelPath("grid", mediaKey)) }
                        runCatching { backend.deleteFile(MediaLocator.thumbRelPath("preview", mediaKey)) }
                    }
                    facesByPath[extPath].orEmpty().forEach { face ->
                        val fk = face.faceKey?.takeIf { it.isNotBlank() }
                        if (fk != null) {
                            runCatching { backend.deleteFile(MediaLocator.thumbRelPath("faces", fk)) }
                        }
                    }

                    val ts = nextTimestamp()
                    val op = PortableDeltaCodec.purgeOp(
                        opId = UUID.randomUUID().toString(),
                        deviceId = deviceId,
                        timestampMs = ts,
                        filePath = extPath,
                        mediaKey = mediaKey,
                        purgedAtMs = ts,
                    )
                    val appended = runCatching {
                        backend.appendLine(
                            "${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson",
                            PortableDeltaCodec.encodeOp(op),
                        )
                    }.isSuccess
                    if (!appended) {
                        database.pendingPortableDeltaDao().insert(
                            PendingPortableDeltaEntity(
                                libraryId = libraryId,
                                opId = op.opId,
                                opType = op.opType,
                                payloadJson = op.payloadJson,
                                createdAtMs = ts,
                            ),
                        )
                    }

                    purgedPaths += extPath
                    tombstonesToSave += DeletionTombstoneEntity(
                        pathKey = sha256Hex(extPath.toByteArray(StandardCharsets.UTF_8)),
                        filePath = extPath,
                        operation = DeletionTombstoneEntity.OP_USER_PERMANENT,
                        state = DeletionTombstoneEntity.STATE_COMPLETED,
                        sourceVersion = "portable",
                        deletedAtMs = ts,
                        createdAt = ts,
                        updatedAt = ts,
                    )
                }
            }
        }

        if (deniedPaths.isNotEmpty() && purgedPaths.isEmpty()) {
            return@withContext ExternalTrashPurgePort.PurgeOutcome.ReadOnlyDenied(deniedPaths)
        }

        if (purgedPaths.isNotEmpty()) {
            mediaDeletionCoordinator.purge(purgedPaths, removeFromHomeSnapshot = true)
            onRemotePathsInvalidated?.invoke(purgedPaths)
            database.deletionTombstoneDao().upsertAll(tombstonesToSave)
            val summaries = database.mediaDao().getDirectorySummaries()
            database.albumSnapshotDao().rebuildFromDirectorySummaries(
                summaries = summaries,
                version = clockMs(),
                updatedAtMs = clockMs(),
            )
            CompactQuantizedVectorIndex.invalidate()
        }

        ExternalTrashPurgePort.PurgeOutcome.Completed(
            purgedPaths = purgedPaths,
            failedPaths = failedPaths + deniedPaths,
        )
    }

    private suspend fun flushPendingDeltasLocked(
        libraryId: String,
        backend: StorageBackend,
    ): Int {
        if (!backend.isWritable) return 0
        val dao = database.pendingPortableDeltaDao()
        val deviceId = deviceIdForSync()
        val deltaRelPath = "${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson"
        var totalFlushed = 0
        while (true) {
            val batch = dao.getPendingForLibrary(libraryId, PENDING_FLUSH_BATCH)
            if (batch.isEmpty()) break
            val flushedIds = ArrayList<Long>(batch.size)
            for (entity in batch) {
                val op = PortableDeltaCodec.DeltaOp(
                    opId = entity.opId,
                    deviceId = deviceId,
                    timestampMs = entity.createdAtMs,
                    opType = entity.opType,
                    payloadJson = entity.payloadJson,
                )
                backend.appendLine(deltaRelPath, PortableDeltaCodec.encodeOp(op))
                flushedIds += entity.id
            }
            if (flushedIds.isNotEmpty()) {
                dao.deleteByIds(flushedIds)
                totalFlushed += flushedIds.size
            }
            if (batch.size < PENDING_FLUSH_BATCH) break
        }
        return totalFlushed
    }

    private suspend fun collectPendingOpsForReplay(
        libraryId: String,
        deviceId: String,
    ): List<PortableDeltaCodec.DeltaOp> {
        val dao = database.pendingPortableDeltaDao()
        val total = dao.countForLibrary(libraryId)
        if (total <= 0) return emptyList()
        return dao.getPendingForLibrary(libraryId, total).map { entity ->
            PortableDeltaCodec.DeltaOp(
                opId = entity.opId,
                deviceId = deviceId,
                timestampMs = entity.createdAtMs,
                opType = entity.opType,
                payloadJson = entity.payloadJson,
            )
        }
    }

    private suspend fun readSnapshotManifestIfPresent(backend: StorageBackend): SnapshotManifestInfo? {
        if (!backend.exists(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL)) return null
        val text = backend.openInputStream(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL)
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }
        val obj = JSONObject(text)
        val libraryId = obj.optString("libraryId", "").trim()
        val snapshotVersion = obj.optString("snapshotVersion", "").trim()
        if (libraryId.isEmpty() || snapshotVersion.isEmpty()) return null
        val shardsArr = obj.optJSONArray("shards") ?: JSONArray()
        val shards = ArrayList<SnapshotShardSpec>(shardsArr.length())
        for (i in 0 until shardsArr.length()) {
            val s = shardsArr.getJSONObject(i)
            shards += SnapshotShardSpec(
                name = s.getString("name"),
                relPath = s.getString("relPath"),
                sha256 = s.getString("sha256").lowercase(Locale.ROOT),
                byteSize = s.getLong("byteSize"),
                recordCount = s.optInt("recordCount", 0),
            )
        }
        val compactedArr = obj.optJSONArray("compactedPatches") ?: JSONArray()
        val compacted = LinkedHashSet<String>()
        for (i in 0 until compactedArr.length()) {
            val raw = compactedArr.optString(i, "").trim()
            if (raw.isNotEmpty()) {
                compacted += raw
                compacted += raw.substringAfterLast('/')
            }
        }
        val offsetsObj = obj.optJSONObject("compactedDeltaOffsets")
        val offsets = HashMap<String, Long>()
        if (offsetsObj != null) {
            val keys = offsetsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                offsets[k] = offsetsObj.optLong(k, 0L)
            }
        }
        return SnapshotManifestInfo(
            libraryId = libraryId,
            snapshotVersion = snapshotVersion,
            shards = shards,
            compactedPatches = compacted,
            compactedDeltaOffsets = offsets,
        )
    }

    private suspend fun downloadAndVerifyShard(
        libraryId: String,
        shard: SnapshotShardSpec,
        backend: StorageBackend,
        parseJson: Boolean,
        progressTracker: ShardProgressTracker?,
        trackedFiles: MutableSet<File>,
    ): VerifiedShardData {
        val digest = MessageDigest.getInstance("SHA-256")
        var actualBytes = 0L
        val buffer = ByteArray(STREAM_IO_BUFFER_BYTES)

        val stageToMemory = parseJson && shard.byteSize in 0L..IN_MEMORY_SHARD_STAGE_THRESHOLD_BYTES
        val memoryOut = if (stageToMemory) {
            ByteArrayOutputStream(shard.byteSize.toInt().coerceAtLeast(1024))
        } else {
            null
        }
        val stagingFile = if (parseJson && !stageToMemory) {
            File(resolveStagingDir(), "shard_${libraryId}_${UUID.randomUUID()}.tmp").also {
                trackedFiles.add(it)
            }
        } else {
            null
        }

        try {
            withCancellableStream(libraryId, backend, shard.relPath) { stream ->
                if (stagingFile != null) {
                    BufferedOutputStream(FileOutputStream(stagingFile), STREAM_IO_BUFFER_BYTES).use { fileOut ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            digest.update(buffer, 0, read)
                            actualBytes += read.toLong()
                            fileOut.write(buffer, 0, read)
                            progressTracker?.addBytes(read.toLong())
                        }
                    }
                } else {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        digest.update(buffer, 0, read)
                        actualBytes += read.toLong()
                        if (memoryOut != null) {
                            if (actualBytes > shard.byteSize) {
                                throw SnapshotIntegrityException(
                                    "Snapshot shard byteSize exceeded for ${shard.relPath}: expected=${shard.byteSize}, actual>$actualBytes",
                                )
                            }
                            memoryOut.write(buffer, 0, read)
                        }
                        progressTracker?.addBytes(read.toLong())
                    }
                }
            }

            if (actualBytes != shard.byteSize) {
                throw SnapshotIntegrityException(
                    "Snapshot shard byteSize mismatch for ${shard.relPath}: expected=${shard.byteSize}, actual=$actualBytes",
                )
            }
            val actualSha = digest.digest().toHexLower()
            if (actualSha != shard.sha256) {
                throw SnapshotIntegrityException(
                    "Snapshot shard sha256 mismatch for ${shard.relPath}: expected=${shard.sha256}, actual=$actualSha",
                )
            }

            progressTracker?.incrementShards()
            return VerifiedShardData(
                memoryBytes = memoryOut?.toByteArray(),
                stagingFile = stagingFile,
            )
        } catch (t: Throwable) {
            stagingFile?.let { file ->
                trackedFiles.remove(file)
                if (file.exists()) {
                    runCatching { file.delete() }
                }
            }
            throw t
        }
    }

    private suspend fun parseVerifiedShardBatches(
        verified: VerifiedShardData,
        batchSize: Int = STREAM_ROW_BATCH_SIZE,
        onBatch: suspend (List<JSONObject>) -> Unit,
    ) {
        val input: InputStream = when {
            verified.memoryBytes != null -> ByteArrayInputStream(verified.memoryBytes)
            verified.stagingFile != null -> BufferedInputStream(FileInputStream(verified.stagingFile), STREAM_IO_BUFFER_BYTES)
            else -> return
        }
        val batch = ArrayList<JSONObject>(batchSize)
        input.use { verifiedStream ->
            BufferedReader(InputStreamReader(verifiedStream, StandardCharsets.UTF_8), STREAM_IO_BUFFER_BYTES).use { reader ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val rawLine = reader.readLine() ?: break
                    val line = rawLine.trim()
                    if (line.isNotEmpty()) {
                        batch += JSONObject(line)
                        if (batch.size >= batchSize) {
                            onBatch(batch)
                            batch.clear()
                        }
                    }
                }
            }
        }
        if (batch.isNotEmpty()) {
            onBatch(batch)
            batch.clear()
        }
    }

    private suspend fun streamPhaseShardsWithPrefetch(
        libraryId: String,
        phaseTasks: List<ShardTask>,
        backend: StorageBackend,
        progressTracker: ShardProgressTracker,
        onVerifiedShard: suspend (ShardTask, VerifiedShardData) -> Unit,
    ) {
        if (phaseTasks.isEmpty()) return
        val trackedFiles = ConcurrentHashMap.newKeySet<File>()
        try {
            if (phaseTasks.size == 1) {
                val task = phaseTasks[0]
                val verified = downloadAndVerifyShard(
                    libraryId = libraryId,
                    shard = task.shard,
                    backend = backend,
                    parseJson = task.parseJson,
                    progressTracker = progressTracker,
                    trackedFiles = trackedFiles,
                )
                try {
                    verified.use { onVerifiedShard(task, it) }
                } finally {
                    verified.stagingFile?.let { trackedFiles.remove(it) }
                }
                return
            }

            coroutineScope {
                val downloadPermits = Semaphore(SHARD_PREFETCH_CONCURRENCY)
                val channel = Channel<Pair<ShardTask, Deferred<VerifiedShardData>>>(capacity = SHARD_PREFETCH_BUFFER)
                val producer = launch(Dispatchers.IO) {
                    try {
                        for (task in phaseTasks) {
                            currentCoroutineContext().ensureActive()
                            downloadPermits.acquire()
                            val deferred = async(Dispatchers.IO) {
                                try {
                                    downloadAndVerifyShard(
                                        libraryId = libraryId,
                                        shard = task.shard,
                                        backend = backend,
                                        parseJson = task.parseJson,
                                        progressTracker = progressTracker,
                                        trackedFiles = trackedFiles,
                                    )
                                } finally {
                                    downloadPermits.release()
                                }
                            }
                            channel.send(task to deferred)
                        }
                    } finally {
                        channel.close()
                    }
                }

                try {
                    for ((task, deferred) in channel) {
                        currentCoroutineContext().ensureActive()
                        val verified = deferred.await()
                        try {
                            verified.use { onVerifiedShard(task, it) }
                        } finally {
                            verified.stagingFile?.let { trackedFiles.remove(it) }
                        }
                    }
                    producer.join()
                } catch (t: Throwable) {
                    producer.cancel()
                    throw t
                }
            }
        } finally {
            trackedFiles.forEach { file ->
                if (file.exists()) {
                    runCatching { file.delete() }
                }
            }
            trackedFiles.clear()
        }
    }

    private suspend fun loadUncompactedPatches(
        libraryId: String,
        backend: StorageBackend,
        patchesEntries: List<String>,
        compactedPatches: Set<String>,
        alreadyAppliedPatches: Set<String>,
    ): List<PatchArchiveData> {
        val loaded = ArrayList<PatchArchiveData>()
        for (relPath in patchesEntries) {
            val filename = relPath.substringAfterLast('/')
            if (filename in compactedPatches || relPath in compactedPatches || filename in alreadyAppliedPatches) {
                continue
            }
            val stat = backend.stat(relPath)
            var createdAtMs = stat?.modifiedAtMs ?: 0L
            val tables = LinkedHashMap<String, MutableList<JSONObject>>()
            withCancellableStream(libraryId, backend, relPath) { stream ->
                val streamMonitor = PatchZipStreamMonitor(BufferedInputStream(stream))
                ZipInputStream(streamMonitor).use { zis ->
                    val seenEntryNames = HashSet<String>()
                    var entryCount = 0
                    var totalUncompressedBytes = 0L

                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val entry = zis.nextEntry ?: break
                        entryCount++
                        if (entryCount > MAX_PATCH_ENTRIES) {
                            throw SecurityException("Patch '$filename' entry count exceeds limit ($MAX_PATCH_ENTRIES)")
                        }
                        val entryName = entry.name
                        if (!isSafePatchZipEntryName(entryName, entry.isDirectory)) {
                            throw SecurityException("Unsafe zip entry in patch $filename: $entryName")
                        }
                        if (!seenEntryNames.add(entryName)) {
                            throw SecurityException("Duplicate zip entry in patch $filename: $entryName")
                        }
                        val entryLimit = if (entryName == "manifest.json") {
                            MAX_PATCH_MANIFEST_BYTES
                        } else {
                            MAX_PATCH_ENTRY_BYTES
                        }
                        if (entry.size > entryLimit) {
                            throw SecurityException(
                                "Patch '$filename' entry '$entryName' declared size exceeds limit (${entry.size} > $entryLimit)",
                            )
                        }
                        if (entry.isDirectory) {
                            zis.closeEntry()
                            continue
                        }

                        val entryCompressedStart = streamMonitor.compressedBytesRead
                        val boundedEntryStream = BoundedPatchEntryInputStream(
                            delegate = zis,
                            patchFilename = filename,
                            entryName = entryName,
                            entryMaxBytes = entryLimit,
                            declaredCompressedSize = entry.compressedSize,
                            streamMonitor = streamMonitor,
                            entryCompressedStart = entryCompressedStart,
                            initialTotalUncompressed = totalUncompressedBytes,
                        )

                        if (entryName == "manifest.json") {
                            val bytes = readBoundedStreamBytes(boundedEntryStream, entryLimit)
                            val manifestObj = JSONObject(bytes.toString(StandardCharsets.UTF_8))
                            if (manifestObj.has("createdAtMs") && !manifestObj.isNull("createdAtMs")) {
                                createdAtMs = manifestObj.getLong("createdAtMs")
                            }
                        } else {
                            val tableName = tableNameFromFilename(entryName)
                            if (tableName != null && !(isLite && tableName in AI_ONLY_TABLES)) {
                                val rows = tables.getOrPut(tableName) { mutableListOf() }
                                val reader = BufferedReader(InputStreamReader(boundedEntryStream, StandardCharsets.UTF_8))
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val rawLine = reader.readLine() ?: break
                                    val cleaned = rawLine.trim()
                                    if (cleaned.isNotEmpty()) {
                                        rows += JSONObject(cleaned)
                                    }
                                }
                            } else {
                                val skipBuf = ByteArray(PATCH_SKIP_BUFFER_SIZE)
                                while (boundedEntryStream.read(skipBuf) >= 0) {
                                    currentCoroutineContext().ensureActive()
                                    // Drain boundedly so skipped non-table entries cannot hide a zip bomb
                                }
                            }
                        }
                        totalUncompressedBytes = boundedEntryStream.totalUncompressedBytes
                        zis.closeEntry()
                    }

                    verifyPatchCentralDirectoryNoSymlinks(filename, streamMonitor, entryCount)
                }
            }
            loaded += PatchArchiveData(
                createdAtMs = createdAtMs,
                filename = filename,
                relPath = relPath,
                tables = tables,
            )
        }
        return loaded.sortedWith(compareBy<PatchArchiveData>({ it.createdAtMs }, { it.filename }))
    }

    private suspend fun applyVerifiedSnapshotStreaming(
        manifest: SnapshotManifestInfo,
        backend: StorageBackend,
        libraryId: String,
        alias: String,
        hadPriorSnapshot: Boolean,
        now: Long,
        lwwClocks: MutableMap<String, Pair<Long, String>>,
        pathByMediaKey: MutableMap<String, String>,
        tombstones: MutableSet<String>,
        albumsByUuid: MutableMap<String, AlbumState>,
        albumUuidById: MutableMap<Long, String>,
        tagsByUuid: MutableMap<String, TagState>,
        tagsByNorm: MutableMap<String, TagState>,
        tagUuidById: MutableMap<Long, String>,
        tagUuidAliasForRefs: MutableMap<String, String>,
        pathsToPurge: MutableSet<String>,
        touchedPaths: MutableSet<String>,
        syncedOnlinePaths: MutableSet<String>,
        seenMediaPaths: MutableSet<String>,
    ) {
        val shardsByTable = LinkedHashMap<String, MutableList<SnapshotShardSpec>>()
        for (shard in manifest.shards) {
            shardsByTable.getOrPut(shard.name) { mutableListOf() }.add(shard)
        }

        val activeShards = manifest.shards.filterNot { isLite && it.name in AI_ONLY_TABLES }
        val totalBytes = activeShards.sumOf { it.byteSize.coerceAtLeast(0L) }
        val totalShards = activeShards.size

        val phaseATasks = ArrayList<ShardTask>()
        val phaseBTasks = ArrayList<ShardTask>()
        for (tableName in CANONICAL_STREAM_TABLE_ORDER) {
            if (isLite && tableName in AI_ONLY_TABLES) continue
            val tableShards = shardsByTable[tableName].orEmpty()
            if (tableShards.isEmpty()) continue
            val targetList = if (tableName in CORE_BROWSE_TABLES) phaseATasks else phaseBTasks
            val parseJson = tableName != "fts"
            tableShards.forEachIndexed { idx, shard ->
                targetList += ShardTask(
                    tableName = tableName,
                    shard = shard,
                    parseJson = parseJson,
                    isLastShardOfTable = idx == tableShards.lastIndex,
                )
            }
        }
        // Verify any trailing unknown shards declared in manifest so tampering still fails closed.
        for (shard in manifest.shards) {
            if (shard.name in CANONICAL_STREAM_TABLE_ORDER) continue
            if (isLite && shard.name in AI_ONLY_TABLES) continue
            phaseBTasks += ShardTask(
                tableName = shard.name,
                shard = shard,
                parseJson = false,
                isLastShardOfTable = true,
            )
        }

        val progressTracker = ShardProgressTracker(
            libraryId = libraryId,
            alias = alias,
            totalBytes = totalBytes,
            totalShards = totalShards,
            onProgress = onSyncProgress,
        )
        progressTracker.phase = PortableSyncProgress.SyncPhase.SYNCING_MEDIA
        progressTracker.stageLabel = "正在同步媒体目录…"
        progressTracker.emit(force = true)

        val incomingAlbumIdToUuid = HashMap<Long, String>()
        val incomingTagIdToUuid = HashMap<Long, String>()
        val supersededTagUuids = HashMap<String, Long>()
        val deletedFacePaths = HashSet<String>()
        val clearedVideoSpaceKeys = HashSet<Pair<String, String>>()
        val albumRows = ArrayList<JSONObject>()
        val tagRows = ArrayList<JSONObject>()

        streamPhaseShardsWithPrefetch(
            libraryId = libraryId,
            phaseTasks = phaseATasks,
            backend = backend,
            progressTracker = progressTracker,
        ) { task, verified ->
            when (task.tableName) {
                "custom_albums" -> {
                    parseVerifiedShardBatches(verified) { batch ->
                        albumRows.addAll(batch)
                    }
                    if (task.isLastShardOfTable && albumRows.isNotEmpty()) {
                        ensureVolumeActive(libraryId)
                        database.withTransaction {
                            applyCustomAlbumsTable(
                                albumRows = albumRows,
                                isPatch = false,
                                now = now,
                                lwwClocks = lwwClocks,
                                albumsByUuid = albumsByUuid,
                                albumUuidById = albumUuidById,
                                incomingAlbumIdToUuid = incomingAlbumIdToUuid,
                            )
                        }
                        albumRows.clear()
                    }
                }

                "user_tags" -> {
                    parseVerifiedShardBatches(verified) { batch ->
                        tagRows.addAll(batch)
                    }
                    if (task.isLastShardOfTable && tagRows.isNotEmpty()) {
                        ensureVolumeActive(libraryId)
                        database.withTransaction {
                            applyUserTagsTable(
                                tagRows = tagRows,
                                isPatch = false,
                                now = now,
                                lwwClocks = lwwClocks,
                                tagsByUuid = tagsByUuid,
                                tagsByNorm = tagsByNorm,
                                tagUuidById = tagUuidById,
                                tagUuidAliasForRefs = tagUuidAliasForRefs,
                                touchedPaths = touchedPaths,
                                incomingTagIdToUuid = incomingTagIdToUuid,
                                supersededTagUuids = supersededTagUuids,
                            )
                        }
                        tagRows.clear()
                    }
                }

                "deletion_tombstones" -> {
                    parseVerifiedShardBatches(verified) { batch ->
                        ensureVolumeActive(libraryId)
                        applyDeletionTombstonesBatch(
                            rows = batch,
                            libraryId = libraryId,
                            pathByMediaKey = pathByMediaKey,
                            tombstones = tombstones,
                            pathsToPurge = pathsToPurge,
                        )
                    }
                }

                else -> {
                    parseVerifiedShardBatches(verified) { batch ->
                        ensureVolumeActive(libraryId)
                        database.withTransaction {
                            when (task.tableName) {
                                "media" -> applyMediaBatch(
                                    mediaRows = batch,
                                    libraryId = libraryId,
                                    isPatch = false,
                                    now = now,
                                    pathByMediaKey = pathByMediaKey,
                                    tombstones = tombstones,
                                    seenMediaPaths = seenMediaPaths,
                                    syncedOnlinePaths = syncedOnlinePaths,
                                    touchedPaths = touchedPaths,
                                )

                                "custom_album_media" -> applyCustomAlbumMediaBatch(
                                    albumMediaRows = batch,
                                    libraryId = libraryId,
                                    now = now,
                                    pathByMediaKey = pathByMediaKey,
                                    tombstones = tombstones,
                                    albumsByUuid = albumsByUuid,
                                    incomingAlbumIdToUuid = incomingAlbumIdToUuid,
                                )

                                "media_tag_refs" -> applyMediaTagRefsBatch(
                                    tagRefRows = batch,
                                    libraryId = libraryId,
                                    now = now,
                                    pathByMediaKey = pathByMediaKey,
                                    tombstones = tombstones,
                                    tagsByUuid = tagsByUuid,
                                    tagUuidAliasForRefs = tagUuidAliasForRefs,
                                    incomingTagIdToUuid = incomingTagIdToUuid,
                                    touchedPaths = touchedPaths,
                                )
                            }
                        }
                    }
                }
            }
        }

        val preliminaryPublished = maybePublishPreliminaryMedia(
            libraryId = libraryId,
            now = now,
            hasRemainingShards = phaseBTasks.isNotEmpty(),
            syncedOnlinePaths = syncedOnlinePaths,
            pathsToPurge = pathsToPurge,
            progressTracker = progressTracker,
        )

        if (phaseBTasks.isNotEmpty()) {
            progressTracker.phase = PortableSyncProgress.SyncPhase.SYNCING_AI
            progressTracker.stageLabel = if (preliminaryPublished) {
                "照片已可浏览 · 正在同步 AI 索引"
            } else {
                "正在同步 AI 索引…"
            }
            progressTracker.mediaReady = preliminaryPublished
            progressTracker.emit(force = true)

            streamPhaseShardsWithPrefetch(
                libraryId = libraryId,
                phaseTasks = phaseBTasks,
                backend = backend,
                progressTracker = progressTracker,
            ) { task, verified ->
                if (!task.parseJson) return@streamPhaseShardsWithPrefetch
                parseVerifiedShardBatches(verified) { batch ->
                    ensureVolumeActive(libraryId)
                    database.withTransaction {
                        when (task.tableName) {
                            "face_cluster_meta" -> applyFaceClusterMetaBatch(batch, now)
                            "face_cluster_prototypes" -> applyFaceClusterPrototypesBatch(batch, now)
                            "face_cluster_tags" -> applyFaceClusterTagsBatch(batch, now)
                            "faces" -> applyFacesBatch(
                                faceRows = batch,
                                libraryId = libraryId,
                                isPatch = false,
                                now = now,
                                pathByMediaKey = pathByMediaKey,
                                tombstones = tombstones,
                                touchedPaths = touchedPaths,
                                deletedFacePaths = deletedFacePaths,
                            )

                            "embeddings" -> applyEmbeddingsBatch(
                                embeddingRows = batch,
                                libraryId = libraryId,
                                isPatch = false,
                                now = now,
                                pathByMediaKey = pathByMediaKey,
                                tombstones = tombstones,
                            )

                            "video_segment_embeddings" -> applyVideoSegmentEmbeddingsBatch(
                                segRows = batch,
                                libraryId = libraryId,
                                isPatch = false,
                                hadPriorSnapshot = hadPriorSnapshot,
                                pathByMediaKey = pathByMediaKey,
                                tombstones = tombstones,
                                clearedVideoSpaceKeys = clearedVideoSpaceKeys,
                            )

                            "analysis_state" -> applyAnalysisStateBatch(
                                stateRows = batch,
                                libraryId = libraryId,
                                now = now,
                                pathByMediaKey = pathByMediaKey,
                                tombstones = tombstones,
                            )

                            "feature_store" -> applyFeatureStoreBatch(
                                featureRows = batch,
                                libraryId = libraryId,
                                now = now,
                                pathByMediaKey = pathByMediaKey,
                                tombstones = tombstones,
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun maybePublishPreliminaryMedia(
        libraryId: String,
        now: Long,
        hasRemainingShards: Boolean,
        syncedOnlinePaths: Set<String>,
        pathsToPurge: Set<String>,
        progressTracker: ShardProgressTracker,
    ): Boolean {
        if (!hasRemainingShards) return false
        val activeSynced = (syncedOnlinePaths - pathsToPurge).toList()
        if (activeSynced.isEmpty()) return false
        ensureVolumeActive(libraryId)
        database.withTransaction {
            database.libraryVolumeDao().setOnlineState(libraryId, true, now)
            database.mediaDao().setVolumeOnlineState(libraryId, true)
        }
        activeSynced.chunked(500).forEach { chunk ->
            ensureVolumeActive(libraryId)
            database.withTransaction {
                database.homeMediaSnapshotDao().upsertExternalFromCanonical(chunk)
            }
        }
        ensureVolumeActive(libraryId)
        database.withTransaction {
            val summaries = database.mediaDao().getDirectorySummaries()
            database.albumSnapshotDao().rebuildFromDirectorySummaries(
                summaries = summaries,
                version = now,
                updatedAtMs = now,
            )
        }
        onPreliminaryMediaReady(libraryId)
        progressTracker.phase = PortableSyncProgress.SyncPhase.SYNCING_AI
        progressTracker.stageLabel = "照片已可浏览 · 正在同步 AI 索引"
        progressTracker.mediaReady = true
        progressTracker.emit(force = true)
        return true
    }

    private suspend fun applyTableSet(
        libraryId: String,
        tables: Map<String, List<JSONObject>>,
        isPatch: Boolean,
        now: Long,
        lwwClocks: MutableMap<String, Pair<Long, String>>,
        pathByMediaKey: MutableMap<String, String>,
        tombstones: MutableSet<String>,
        albumsByUuid: MutableMap<String, AlbumState>,
        albumUuidById: MutableMap<Long, String>,
        tagsByUuid: MutableMap<String, TagState>,
        tagsByNorm: MutableMap<String, TagState>,
        tagUuidById: MutableMap<Long, String>,
        tagUuidAliasForRefs: MutableMap<String, String>,
        pathsToPurge: MutableSet<String>,
        touchedPaths: MutableSet<String>,
        syncedOnlinePaths: MutableSet<String>,
    ): Set<String> {
        val seenMediaPaths = LinkedHashSet<String>()

        // 0. deletion_tombstones first
        applyDeletionTombstonesBatch(
            rows = tables["deletion_tombstones"].orEmpty(),
            libraryId = libraryId,
            pathByMediaKey = pathByMediaKey,
            tombstones = tombstones,
            pathsToPurge = pathsToPurge,
        )

        // 1. media
        val mediaRows = tables["media"].orEmpty()
        if (mediaRows.isNotEmpty()) {
            applyMediaBatch(
                mediaRows = mediaRows,
                libraryId = libraryId,
                isPatch = isPatch,
                now = now,
                pathByMediaKey = pathByMediaKey,
                tombstones = tombstones,
                seenMediaPaths = seenMediaPaths,
                syncedOnlinePaths = syncedOnlinePaths,
                touchedPaths = touchedPaths,
            )
        }

        // 2. custom_albums (two-pass so child before parent resolves parentId cleanly)
        val albumRows = tables["custom_albums"].orEmpty()
        val incomingAlbumIdToUuid = HashMap<Long, String>()
        if (albumRows.isNotEmpty()) {
            applyCustomAlbumsTable(
                albumRows = albumRows,
                isPatch = isPatch,
                now = now,
                lwwClocks = lwwClocks,
                albumsByUuid = albumsByUuid,
                albumUuidById = albumUuidById,
                incomingAlbumIdToUuid = incomingAlbumIdToUuid,
            )
        }

        // 3. custom_album_media
        val albumMediaRows = tables["custom_album_media"].orEmpty()
        if (albumMediaRows.isNotEmpty()) {
            applyCustomAlbumMediaBatch(
                albumMediaRows = albumMediaRows,
                libraryId = libraryId,
                now = now,
                pathByMediaKey = pathByMediaKey,
                tombstones = tombstones,
                albumsByUuid = albumsByUuid,
                incomingAlbumIdToUuid = incomingAlbumIdToUuid,
            )
        }

        // 4. user_tags
        val tagRows = tables["user_tags"].orEmpty()
        val incomingTagIdToUuid = HashMap<Long, String>()
        val supersededTagUuids = HashMap<String, Long>()
        if (tagRows.isNotEmpty()) {
            applyUserTagsTable(
                tagRows = tagRows,
                isPatch = isPatch,
                now = now,
                lwwClocks = lwwClocks,
                tagsByUuid = tagsByUuid,
                tagsByNorm = tagsByNorm,
                tagUuidById = tagUuidById,
                tagUuidAliasForRefs = tagUuidAliasForRefs,
                touchedPaths = touchedPaths,
                incomingTagIdToUuid = incomingTagIdToUuid,
                supersededTagUuids = supersededTagUuids,
            )
        }

        // 5. media_tag_refs
        val tagRefRows = tables["media_tag_refs"].orEmpty()
        if (tagRefRows.isNotEmpty()) {
            applyMediaTagRefsBatch(
                tagRefRows = tagRefRows,
                libraryId = libraryId,
                now = now,
                pathByMediaKey = pathByMediaKey,
                tombstones = tombstones,
                tagsByUuid = tagsByUuid,
                tagUuidAliasForRefs = tagUuidAliasForRefs,
                incomingTagIdToUuid = incomingTagIdToUuid,
                touchedPaths = touchedPaths,
            )
        }

        // 6. AI tables — strictly skipped in lite edition
        if (!isLite) {
            applyAiTables(
                libraryId = libraryId,
                tables = tables,
                isPatch = isPatch,
                now = now,
                pathByMediaKey = pathByMediaKey,
                tombstones = tombstones,
                touchedPaths = touchedPaths,
            )
        }

        return seenMediaPaths
    }

    private fun applyDeletionTombstonesBatch(
        rows: List<JSONObject>,
        libraryId: String,
        pathByMediaKey: Map<String, String>,
        tombstones: MutableSet<String>,
        pathsToPurge: MutableSet<String>,
    ) {
        for (row in rows) {
            val fp = resolveFilePath(row, libraryId, pathByMediaKey)
            if (!fp.isNullOrBlank()) {
                tombstones += fp
                pathsToPurge += fp
            }
        }
    }

    private suspend fun applyMediaBatch(
        mediaRows: List<JSONObject>,
        libraryId: String,
        isPatch: Boolean,
        now: Long,
        pathByMediaKey: MutableMap<String, String>,
        tombstones: Set<String>,
        seenMediaPaths: MutableSet<String>,
        syncedOnlinePaths: MutableSet<String>,
        touchedPaths: MutableSet<String>,
    ) {
        if (mediaRows.isEmpty()) return
        val candidatePaths = mediaRows.mapNotNull { resolveFilePath(it, libraryId, pathByMediaKey) }
        val existingMedia = if (candidatePaths.isEmpty()) {
            emptyMap()
        } else {
            candidatePaths.chunked(SQL_CHUNK).flatMap { chunk ->
                database.mediaDao().getByFilePathsLight(chunk)
            }.associateBy { it.filePath }
        }

        val toUpsert = ArrayList<MediaEntity>(mediaRows.size)
        for (row in mediaRows) {
            val relPath = row.optNullableString("relativePath")
                ?: MediaLocator.parseExternalPath(row.optString("filePath", ""))?.relativePath
            val extPath = when {
                !relPath.isNullOrBlank() -> MediaLocator.toExternalPath(libraryId, relPath)
                else -> row.optNullableString("filePath")
            } ?: continue
            if (extPath in tombstones) continue

            seenMediaPaths += extPath
            syncedOnlinePaths += extPath
            touchedPaths += extPath

            val mk = row.optNullableString("mediaKey")
            if (!mk.isNullOrBlank()) {
                pathByMediaKey[mk] = extPath
            }

            val existing = existingMedia[extPath]
            val incomingTier = normalizeSyncTier(row.optNullableString("syncTier"))
            val existingRank = tierRank(existing?.syncTier)
            val incomingRank = tierRank(incomingTier)

            val entity = if (isPatch && existing != null && existingRank > incomingRank) {
                // Never downgrade PC_HIGH metadata/AI fields to MOBILE_FALLBACK
                existing.copy(
                    mediaKey = existing.mediaKey?.takeIf { it.isNotBlank() } ?: mk,
                    isOnline = true,
                    syncTier = existing.syncTier,
                )
            } else {
                buildMediaEntity(
                    row = row,
                    extPath = extPath,
                    libraryId = libraryId,
                    relPath = relPath,
                    existing = existing,
                    now = now,
                )
            }
            toUpsert += entity
        }
        if (toUpsert.isNotEmpty()) {
            toUpsert.chunked(SQL_CHUNK).forEach { chunk ->
                database.mediaDao().insertAll(chunk)
            }
        }
    }

    private suspend fun applyCustomAlbumsTable(
        albumRows: List<JSONObject>,
        isPatch: Boolean,
        now: Long,
        lwwClocks: MutableMap<String, Pair<Long, String>>,
        albumsByUuid: MutableMap<String, AlbumState>,
        albumUuidById: MutableMap<Long, String>,
        incomingAlbumIdToUuid: MutableMap<Long, String>,
    ) {
        val pendingParents = ArrayList<Triple<String, String?, Long?>>()
        for (row in albumRows) {
            val incomingAlbumId = row.optLong("albumId", -1L).takeIf { it > 0L }
            val au = row.optNullableString("albumUuid")
                ?: incomingAlbumId?.let { "alb-$it" }
                ?: continue
            if (incomingAlbumId != null) {
                incomingAlbumIdToUuid[incomingAlbumId] = au
            }
            val explicitParentUuid = row.optNullableString("parentUuid")
            val rawParentId = row.optLong("parentId", -1L).takeIf { it > 0L }
            val isDeleted = row.optBoolean("isDeleted", false)
            val name = row.optString("name", "")
            val coverPath = row.optNullableString("coverPath")
            val sortOrder = row.optInt("sortOrder", 0)
            val createdAtMs = row.optLong("createdAtMs", now)
            val updatedAtMs = row.optLong("updatedAtMs", now)

            val existing = albumsByUuid[au] ?: database.customAlbumDao().getAlbumByUuid(au)?.let { alb ->
                AlbumState(
                    albumId = alb.albumId,
                    albumUuid = au,
                    parentId = alb.parentId,
                    parentUuid = alb.parentId?.let { albumUuidById[it] },
                    name = alb.name,
                    coverPath = alb.coverPath,
                    sortOrder = alb.sortOrder,
                    createdAtMs = alb.createdAtMs,
                    updatedAtMs = alb.updatedAtMs,
                    isDeleted = alb.isDeleted,
                )
            }
            if (existing != null) {
                if (!isPatch || updatedAtMs >= existing.updatedAtMs) {
                    val updatedEntity = CustomAlbumEntity(
                        albumId = existing.albumId,
                        parentId = existing.parentId,
                        name = name.ifBlank { existing.name },
                        coverPath = coverPath ?: existing.coverPath,
                        sortOrder = sortOrder,
                        createdAtMs = existing.createdAtMs,
                        updatedAtMs = updatedAtMs,
                        albumUuid = au,
                        isDeleted = isDeleted,
                    )
                    database.customAlbumDao().upsertAlbum(updatedEntity)
                    existing.name = updatedEntity.name
                    existing.coverPath = updatedEntity.coverPath
                    existing.sortOrder = sortOrder
                    existing.updatedAtMs = updatedAtMs
                    existing.isDeleted = isDeleted
                    albumsByUuid[au] = existing
                    albumUuidById[existing.albumId] = au
                    seedLwwClock(lwwClocks, "album:$au:upsert", updatedAtMs)
                    seedLwwClock(lwwClocks, "album:$au:isDeleted", updatedAtMs)
                    seedLwwClock(lwwClocks, "album:$au:parentUuid", updatedAtMs)
                    if (isDeleted) {
                        pendingParents += Triple(au, null, null)
                    } else {
                        pendingParents += Triple(au, explicitParentUuid, rawParentId)
                    }
                }
            } else {
                val insertedId = database.customAlbumDao().insertAlbum(
                    CustomAlbumEntity(
                        parentId = null,
                        name = name,
                        coverPath = coverPath,
                        sortOrder = sortOrder,
                        createdAtMs = createdAtMs,
                        updatedAtMs = updatedAtMs,
                        albumUuid = au,
                        isDeleted = isDeleted,
                    ),
                )
                val state = AlbumState(
                    albumId = insertedId,
                    albumUuid = au,
                    parentId = null,
                    parentUuid = null,
                    name = name,
                    coverPath = coverPath,
                    sortOrder = sortOrder,
                    createdAtMs = createdAtMs,
                    updatedAtMs = updatedAtMs,
                    isDeleted = isDeleted,
                )
                albumsByUuid[au] = state
                albumUuidById[insertedId] = au
                seedLwwClock(lwwClocks, "album:$au:upsert", updatedAtMs)
                seedLwwClock(lwwClocks, "album:$au:isDeleted", updatedAtMs)
                seedLwwClock(lwwClocks, "album:$au:parentUuid", updatedAtMs)
                if (isDeleted) {
                    pendingParents += Triple(au, null, null)
                } else {
                    pendingParents += Triple(au, explicitParentUuid, rawParentId)
                }
            }
        }
        val desiredParentUuid = HashMap<String, String?>(albumsByUuid.size)
        albumsByUuid.forEach { (k, st) ->
            desiredParentUuid[k] = if (st.isDeleted) null else st.parentUuid
        }
        val resolvedPending = ArrayList<Pair<String, String?>>(pendingParents.size)
        for ((au, explicitParentUuid, rawParentId) in pendingParents) {
            val state = albumsByUuid[au] ?: continue
            val pUuid = if (state.isDeleted) {
                null
            } else {
                val rawResolved = explicitParentUuid ?: rawParentId?.let { incomingAlbumIdToUuid[it] ?: "alb-$it" }
                rawResolved?.takeIf { candidate -> albumsByUuid[candidate]?.isDeleted == false }
            }
            desiredParentUuid[au] = pUuid
            resolvedPending += au to pUuid
        }
        for ((au, pUuid) in resolvedPending) {
            val state = albumsByUuid[au] ?: continue
            val resolvedParentId = if (pUuid != null && !wouldCreateAlbumCycle(au, pUuid, albumsByUuid, desiredParentUuid)) {
                albumsByUuid[pUuid]?.takeIf { !it.isDeleted }?.albumId
            } else {
                null
            }
            val resolvedParentUuid = resolvedParentId?.let { albumUuidById[it] }
            desiredParentUuid[au] = resolvedParentUuid
            if (state.parentId != resolvedParentId) {
                database.customAlbumDao().updateParent(state.albumId, resolvedParentId, state.updatedAtMs)
                state.parentId = resolvedParentId
                state.parentUuid = resolvedParentUuid
            }
        }
    }

    private suspend fun applyCustomAlbumMediaBatch(
        albumMediaRows: List<JSONObject>,
        libraryId: String,
        now: Long,
        pathByMediaKey: Map<String, String>,
        tombstones: Set<String>,
        albumsByUuid: Map<String, AlbumState>,
        incomingAlbumIdToUuid: Map<Long, String>,
    ) {
        if (albumMediaRows.isEmpty()) return
        val members = ArrayList<CustomAlbumMediaEntity>(albumMediaRows.size)
        for (row in albumMediaRows) {
            val au = row.optNullableString("albumUuid")
                ?: row.optLong("albumId", -1L).takeIf { it > 0L }?.let { incomingAlbumIdToUuid[it] ?: "alb-$it" }
                ?: continue
            val albumState = albumsByUuid[au] ?: continue
            if (albumState.isDeleted) continue
            val fp = resolveFilePath(row, libraryId, pathByMediaKey) ?: continue
            if (fp in tombstones) continue
            members += CustomAlbumMediaEntity(
                albumId = albumState.albumId,
                filePath = fp,
                addedAtMs = row.optLong("addedAtMs", now),
            )
        }
        if (members.isNotEmpty()) {
            members.chunked(SQL_CHUNK).forEach { chunk ->
                database.customAlbumDao().insertMembers(chunk)
            }
        }
    }

    private suspend fun applyUserTagsTable(
        tagRows: List<JSONObject>,
        isPatch: Boolean,
        now: Long,
        lwwClocks: MutableMap<String, Pair<Long, String>>,
        tagsByUuid: MutableMap<String, TagState>,
        tagsByNorm: MutableMap<String, TagState>,
        tagUuidById: MutableMap<Long, String>,
        tagUuidAliasForRefs: MutableMap<String, String>,
        touchedPaths: MutableSet<String>,
        incomingTagIdToUuid: MutableMap<Long, String>,
        supersededTagUuids: MutableMap<String, Long>,
    ) {
        for (row in tagRows) {
            val incomingTagId = row.optLong("tagId", -1L).takeIf { it > 0L }
            val tu = row.optNullableString("tagUuid")
                ?: incomingTagId?.let { "tag-$it" }
                ?: continue
            if (incomingTagId != null) {
                incomingTagIdToUuid[incomingTagId] = tu
            }
            val rawName = row.optString("name", "")
            val display = UserTagEntity.displayName(rawName).ifBlank { rawName }
            val norm = UserTagEntity.normalizeName(row.optNullableString("normalizedName") ?: display)
                .ifBlank { row.optString("normalizedName", "") }
            if (norm.isBlank()) continue
            val colorHex = row.optNullableString("colorHex")
            val pinned = row.optBoolean("pinned", false)
            val isDeleted = row.optBoolean("isDeleted", false)
            val createdAtMs = row.optLong("createdAtMs", now)
            val updatedAtMs = row.optLong("updatedAtMs", now)

            val supersededAt = supersededTagUuids[tu]
            if (supersededAt != null && updatedAtMs <= supersededAt) continue

            val existingByUuid = tagsByUuid[tu]
                ?: database.userTagDao().getByUuid(tu)?.let { tag ->
                    TagState(tag.tagId, tu, tag.name, tag.normalizedName, tag.colorHex, tag.pinned, tag.createdAtMs, tag.updatedAtMs, tag.isDeleted)
                }
            val existingByNorm = tagsByNorm[norm]
                ?: database.userTagDao().getByNormalizedNameAnyState(norm)?.let { tag ->
                    val resolvedUuid = tag.tagUuid.ifBlank { tagUuidById[tag.tagId] ?: "" }
                    TagState(tag.tagId, resolvedUuid, tag.name, tag.normalizedName, tag.colorHex, tag.pinned, tag.createdAtMs, tag.updatedAtMs, tag.isDeleted)
                }

            if (existingByUuid != null) {
                val existing = existingByUuid
                if (!isPatch || updatedAtMs >= existing.updatedAtMs) {
                    val conflict = tagsByNorm[norm]
                        ?: database.userTagDao().getByNormalizedNameAnyState(norm)?.let { tag ->
                            val cUuid = tag.tagUuid.ifBlank { tagUuidById[tag.tagId] ?: "tag-${tag.tagId}" }
                            TagState(tag.tagId, cUuid, tag.name, tag.normalizedName, tag.colorHex, tag.pinned, tag.createdAtMs, tag.updatedAtMs, tag.isDeleted)
                        }
                    if (conflict != null && conflict.tagId != existing.tagId) {
                        val conflictUuid = conflict.tagUuid.ifBlank { tagUuidById[conflict.tagId] ?: "tag-${conflict.tagId}" }
                        if (conflict.isDeleted) {
                            val retired = nextRetiredNormalizedName(conflict.tagId, norm, tagsByNorm)
                            database.userTagDao().retireTombstonedNormalizedName(conflict.tagId, retired, conflict.updatedAtMs)
                            if (tagsByNorm[norm]?.tagId == conflict.tagId) {
                                tagsByNorm.remove(norm)
                            }
                            conflict.normalizedName = retired
                            tagsByNorm[retired] = conflict
                        } else if (isDeleted) {
                            val retiredExistingNorm = nextRetiredNormalizedName(existing.tagId, existing.normalizedName, tagsByNorm)
                            database.userTagDao().retireTag(existing.tagId, retiredExistingNorm, updatedAtMs)
                            if (tagsByNorm[existing.normalizedName]?.tagId == existing.tagId) {
                                tagsByNorm.remove(existing.normalizedName)
                            }
                            existing.tagUuid = tu
                            existing.normalizedName = retiredExistingNorm
                            existing.updatedAtMs = updatedAtMs
                            existing.isDeleted = true
                            tagsByUuid[tu] = existing
                            tagsByNorm[retiredExistingNorm] = existing
                            tagsByNorm[norm] = conflict
                            tagUuidById[existing.tagId] = tu
                            seedLwwClock(lwwClocks, "tag:$tu:upsert", updatedAtMs)
                            seedLwwClock(lwwClocks, "tag:$tu:isDeleted", updatedAtMs)
                            continue
                        } else {
                            val incomingWins = incomingTagWinsActiveCollision(
                                incomingUpdatedAt = updatedAtMs,
                                incomingUuid = tu,
                                conflictUpdatedAt = conflict.updatedAtMs,
                                conflictUuid = conflictUuid,
                            )
                            if (!incomingWins) {
                                tagsByNorm[norm] = conflict
                                tagsByUuid[conflictUuid] = conflict
                                tagsByNorm[existing.normalizedName] = existing
                                continue
                            }
                            val migratedPaths = collectTagFilePaths(conflict.tagId)
                            if (migratedPaths.isNotEmpty()) {
                                database.userTagDao().copyRefsToTag(conflict.tagId, existing.tagId)
                                database.userTagDao().deleteRefsByTagId(conflict.tagId)
                                touchedPaths += migratedPaths
                            }
                            val retired = nextRetiredNormalizedName(conflict.tagId, norm, tagsByNorm)
                            val prevConflictUpdatedAt = conflict.updatedAtMs
                            database.userTagDao().retireTag(conflict.tagId, retired, prevConflictUpdatedAt)
                            if (tagsByNorm[norm]?.tagId == conflict.tagId) {
                                tagsByNorm.remove(norm)
                            }
                            conflict.normalizedName = retired
                            conflict.isDeleted = true
                            tagsByNorm[retired] = conflict
                            tagsByUuid[conflictUuid] = conflict
                            tagUuidAliasForRefs[conflictUuid] = tu
                            supersededTagUuids[conflictUuid] = prevConflictUpdatedAt
                            seedLwwClock(lwwClocks, "tag:$conflictUuid:isDeleted", updatedAtMs)
                            seedLwwClock(lwwClocks, "tag:$conflictUuid:upsert", updatedAtMs)
                        }
                    }
                    val updatedEntity = UserTagEntity(
                        tagId = existing.tagId,
                        name = display.ifBlank { existing.name },
                        normalizedName = norm,
                        colorHex = colorHex ?: existing.colorHex,
                        pinned = pinned,
                        createdAtMs = existing.createdAtMs,
                        updatedAtMs = updatedAtMs,
                        tagUuid = tu,
                        isDeleted = isDeleted,
                    )
                    database.userTagDao().upsertTag(updatedEntity)
                    if (!isDeleted) {
                        tagUuidAliasForRefs.remove(tu)
                        supersededTagUuids.remove(tu)
                    }
                    if (tagsByNorm[existing.normalizedName]?.tagId == existing.tagId) {
                        tagsByNorm.remove(existing.normalizedName)
                    }
                    existing.tagUuid = tu
                    existing.name = updatedEntity.name
                    existing.normalizedName = norm
                    existing.colorHex = updatedEntity.colorHex
                    existing.pinned = pinned
                    existing.updatedAtMs = updatedAtMs
                    existing.isDeleted = isDeleted
                    tagsByUuid[tu] = existing
                    tagsByNorm[norm] = existing
                    tagUuidById[existing.tagId] = tu
                    touchedPaths += collectTagFilePaths(existing.tagId)
                    seedLwwClock(lwwClocks, "tag:$tu:upsert", updatedAtMs)
                    seedLwwClock(lwwClocks, "tag:$tu:isDeleted", updatedAtMs)
                }
            } else if (existingByNorm != null) {
                val prevUuid = existingByNorm.tagUuid
                if (prevUuid.isBlank()) {
                    if (!isPatch || updatedAtMs >= existingByNorm.updatedAtMs) {
                        val updatedEntity = UserTagEntity(
                            tagId = existingByNorm.tagId,
                            name = display.ifBlank { existingByNorm.name },
                            normalizedName = norm,
                            colorHex = colorHex ?: existingByNorm.colorHex,
                            pinned = pinned,
                            createdAtMs = existingByNorm.createdAtMs,
                            updatedAtMs = updatedAtMs,
                            tagUuid = tu,
                            isDeleted = isDeleted,
                        )
                        database.userTagDao().upsertTag(updatedEntity)
                        if (!isDeleted) {
                            tagUuidAliasForRefs.remove(tu)
                            supersededTagUuids.remove(tu)
                        }
                        existingByNorm.tagUuid = tu
                        existingByNorm.name = updatedEntity.name
                        existingByNorm.normalizedName = norm
                        existingByNorm.colorHex = updatedEntity.colorHex
                        existingByNorm.pinned = pinned
                        existingByNorm.updatedAtMs = updatedAtMs
                        existingByNorm.isDeleted = isDeleted
                        tagsByUuid[tu] = existingByNorm
                        tagsByNorm[norm] = existingByNorm
                        tagUuidById[existingByNorm.tagId] = tu
                        touchedPaths += collectTagFilePaths(existingByNorm.tagId)
                        seedLwwClock(lwwClocks, "tag:$tu:upsert", updatedAtMs)
                        seedLwwClock(lwwClocks, "tag:$tu:isDeleted", updatedAtMs)
                    }
                } else if (existingByNorm.isDeleted) {
                    if (!isDeleted) {
                        val retired = nextRetiredNormalizedName(existingByNorm.tagId, norm, tagsByNorm)
                        database.userTagDao().retireTombstonedNormalizedName(existingByNorm.tagId, retired, existingByNorm.updatedAtMs)
                        if (tagsByNorm[norm]?.tagId == existingByNorm.tagId) {
                            tagsByNorm.remove(norm)
                        }
                        existingByNorm.normalizedName = retired
                        tagsByNorm[retired] = existingByNorm
                        tagsByUuid[prevUuid] = existingByNorm
                        tagUuidById[existingByNorm.tagId] = prevUuid

                        val insertedId = database.userTagDao().insertTag(
                            UserTagEntity(
                                name = display,
                                normalizedName = norm,
                                colorHex = colorHex,
                                pinned = pinned,
                                createdAtMs = createdAtMs,
                                updatedAtMs = updatedAtMs,
                                tagUuid = tu,
                                isDeleted = false,
                            ),
                        )
                        val resolvedId = if (insertedId > 0L) insertedId else database.userTagDao().getByNormalizedNameAnyState(norm)?.tagId ?: continue
                        val state = TagState(resolvedId, tu, display, norm, colorHex, pinned, createdAtMs, updatedAtMs, false)
                        tagUuidAliasForRefs.remove(tu)
                        supersededTagUuids.remove(tu)
                        tagsByUuid[tu] = state
                        tagsByNorm[norm] = state
                        tagUuidById[resolvedId] = tu
                        seedLwwClock(lwwClocks, "tag:$tu:upsert", updatedAtMs)
                        seedLwwClock(lwwClocks, "tag:$tu:isDeleted", updatedAtMs)
                    }
                } else if (!isDeleted) {
                    val incomingWins = incomingTagWinsActiveCollision(
                        incomingUpdatedAt = updatedAtMs,
                        incomingUuid = tu,
                        conflictUpdatedAt = existingByNorm.updatedAtMs,
                        conflictUuid = prevUuid,
                    )
                    if (!incomingWins) {
                        tagUuidAliasForRefs[tu] = prevUuid
                        continue
                    }
                    val migratedPaths = collectTagFilePaths(existingByNorm.tagId)
                    val retired = nextRetiredNormalizedName(existingByNorm.tagId, norm, tagsByNorm)
                    val prevUpdatedAtMs = existingByNorm.updatedAtMs
                    database.userTagDao().retireTag(existingByNorm.tagId, retired, prevUpdatedAtMs)
                    if (tagsByNorm[norm]?.tagId == existingByNorm.tagId) {
                        tagsByNorm.remove(norm)
                    }
                    existingByNorm.normalizedName = retired
                    existingByNorm.isDeleted = true
                    tagsByNorm[retired] = existingByNorm
                    tagsByUuid[prevUuid] = existingByNorm
                    tagUuidById[existingByNorm.tagId] = prevUuid
                    supersededTagUuids[prevUuid] = prevUpdatedAtMs
                    seedLwwClock(lwwClocks, "tag:$prevUuid:isDeleted", updatedAtMs)
                    seedLwwClock(lwwClocks, "tag:$prevUuid:upsert", updatedAtMs)

                    val insertedId = database.userTagDao().insertTag(
                        UserTagEntity(
                            name = display,
                            normalizedName = norm,
                            colorHex = colorHex,
                            pinned = pinned,
                            createdAtMs = createdAtMs,
                            updatedAtMs = updatedAtMs,
                            tagUuid = tu,
                            isDeleted = false,
                        ),
                    )
                    val resolvedId = if (insertedId > 0L) insertedId else database.userTagDao().getByNormalizedNameAnyState(norm)?.tagId ?: continue
                    if (migratedPaths.isNotEmpty()) {
                        database.userTagDao().copyRefsToTag(existingByNorm.tagId, resolvedId)
                        database.userTagDao().deleteRefsByTagId(existingByNorm.tagId)
                        touchedPaths += migratedPaths
                    }
                    val state = TagState(resolvedId, tu, display, norm, colorHex, pinned, createdAtMs, updatedAtMs, false)
                    tagUuidAliasForRefs[prevUuid] = tu
                    tagUuidAliasForRefs.remove(tu)
                    supersededTagUuids.remove(tu)
                    tagsByUuid[tu] = state
                    tagsByNorm[norm] = state
                    tagUuidById[resolvedId] = tu
                    touchedPaths += collectTagFilePaths(resolvedId)
                    seedLwwClock(lwwClocks, "tag:$tu:upsert", updatedAtMs)
                    seedLwwClock(lwwClocks, "tag:$tu:isDeleted", updatedAtMs)
                }
            } else {
                val insertedId = database.userTagDao().insertTag(
                    UserTagEntity(
                        name = display,
                        normalizedName = norm,
                        colorHex = colorHex,
                        pinned = pinned,
                        createdAtMs = createdAtMs,
                        updatedAtMs = updatedAtMs,
                        tagUuid = tu,
                        isDeleted = isDeleted,
                    ),
                )
                val resolvedId = if (insertedId > 0L) insertedId else database.userTagDao().getByNormalizedNameAnyState(norm)?.tagId ?: continue
                val state = TagState(resolvedId, tu, display, norm, colorHex, pinned, createdAtMs, updatedAtMs, isDeleted)
                if (!isDeleted) {
                    tagUuidAliasForRefs.remove(tu)
                    supersededTagUuids.remove(tu)
                }
                tagsByUuid[tu] = state
                tagsByNorm[norm] = state
                tagUuidById[resolvedId] = tu
                seedLwwClock(lwwClocks, "tag:$tu:upsert", updatedAtMs)
                seedLwwClock(lwwClocks, "tag:$tu:isDeleted", updatedAtMs)
            }
        }
    }

    private suspend fun applyMediaTagRefsBatch(
        tagRefRows: List<JSONObject>,
        libraryId: String,
        now: Long,
        pathByMediaKey: Map<String, String>,
        tombstones: Set<String>,
        tagsByUuid: Map<String, TagState>,
        tagUuidAliasForRefs: Map<String, String>,
        incomingTagIdToUuid: Map<Long, String>,
        touchedPaths: MutableSet<String>,
    ) {
        if (tagRefRows.isEmpty()) return
        val refs = ArrayList<MediaTagRefEntity>(tagRefRows.size)
        for (row in tagRefRows) {
            val rawTu = row.optNullableString("tagUuid")
                ?: row.optLong("tagId", -1L).takeIf { it > 0L }?.let { incomingTagIdToUuid[it] ?: "tag-$it" }
                ?: continue
            val tu = resolveTagUuidAlias(rawTu, tagUuidAliasForRefs)
            val tagState = tagsByUuid[tu] ?: continue
            if (tagState.isDeleted) continue
            val fp = resolveFilePath(row, libraryId, pathByMediaKey) ?: continue
            if (fp in tombstones) continue
            refs += MediaTagRefEntity(
                filePath = fp,
                tagId = tagState.tagId,
                createdAtMs = row.optLong("createdAtMs", now),
            )
            touchedPaths += fp
        }
        if (refs.isNotEmpty()) {
            refs.chunked(SQL_CHUNK).forEach { chunk ->
                database.userTagDao().insertRefs(chunk)
            }
        }
    }

    private suspend fun applyAiTables(
        libraryId: String,
        tables: Map<String, List<JSONObject>>,
        isPatch: Boolean,
        now: Long,
        pathByMediaKey: Map<String, String>,
        tombstones: Set<String>,
        touchedPaths: MutableSet<String>,
    ) {
        tables["face_cluster_meta"]?.takeIf { it.isNotEmpty() }?.let {
            applyFaceClusterMetaBatch(it, now)
        }
        tables["face_cluster_prototypes"]?.takeIf { it.isNotEmpty() }?.let {
            applyFaceClusterPrototypesBatch(it, now)
        }
        tables["face_cluster_tags"]?.takeIf { it.isNotEmpty() }?.let {
            applyFaceClusterTagsBatch(it, now)
        }
        tables["faces"]?.takeIf { it.isNotEmpty() }?.let {
            applyFacesBatch(
                faceRows = it,
                libraryId = libraryId,
                isPatch = isPatch,
                now = now,
                pathByMediaKey = pathByMediaKey,
                tombstones = tombstones,
                touchedPaths = touchedPaths,
                deletedFacePaths = HashSet(),
            )
        }
        tables["embeddings"]?.takeIf { it.isNotEmpty() }?.let {
            applyEmbeddingsBatch(
                embeddingRows = it,
                libraryId = libraryId,
                isPatch = isPatch,
                now = now,
                pathByMediaKey = pathByMediaKey,
                tombstones = tombstones,
            )
        }
        tables["video_segment_embeddings"]?.takeIf { it.isNotEmpty() }?.let {
            applyVideoSegmentEmbeddingsBatch(
                segRows = it,
                libraryId = libraryId,
                isPatch = isPatch,
                hadPriorSnapshot = true,
                pathByMediaKey = pathByMediaKey,
                tombstones = tombstones,
                clearedVideoSpaceKeys = HashSet(),
            )
        }
        tables["analysis_state"]?.takeIf { it.isNotEmpty() }?.let {
            applyAnalysisStateBatch(
                stateRows = it,
                libraryId = libraryId,
                now = now,
                pathByMediaKey = pathByMediaKey,
                tombstones = tombstones,
            )
        }
        tables["feature_store"]?.takeIf { it.isNotEmpty() }?.let {
            applyFeatureStoreBatch(
                featureRows = it,
                libraryId = libraryId,
                now = now,
                pathByMediaKey = pathByMediaKey,
                tombstones = tombstones,
            )
        }
    }

    private suspend fun applyFaceClusterMetaBatch(
        metaRows: List<JSONObject>,
        now: Long,
    ) {
        if (metaRows.isEmpty()) return
        val activeGen = database.faceClusterDao().ensureActiveGeneration(now)
        for (row in metaRows) {
            val cu = row.optNullableString("clusterUuid")
                ?: row.optNullableString("clusterId")?.let { "clu-$it" }
                ?: continue
            val cid = row.optNullableString("clusterId") ?: cu
            val gen = row.optLong("generation", activeGen).let { if (it <= 0L) activeGen else it }
            database.faceClusterDao().upsertMetaWithClusterUuid(
                FaceClusterMetaEntity(
                    generation = gen,
                    clusterId = cid,
                    personName = row.optNullableString("personName"),
                    status = row.optString("status", FaceClusterMetaEntity.STATUS_ACTIVE)
                        .ifBlank { FaceClusterMetaEntity.STATUS_ACTIVE },
                    providerScope = row.optString("providerScope", "portable").ifBlank { "portable" },
                    modelScope = row.optString("modelScope", "portable").ifBlank { "portable" },
                    createdAt = row.optLong("createdAt", now),
                    updatedAt = row.optLong("updatedAt", now),
                    clusterUuid = cu,
                ),
            )
        }
    }

    private suspend fun applyFaceClusterPrototypesBatch(
        protoRows: List<JSONObject>,
        now: Long,
    ) {
        if (protoRows.isEmpty()) return
        val activeGen = database.faceClusterDao().ensureActiveGeneration(now)
        val protos = ArrayList<FaceClusterPrototypeEntity>(protoRows.size)
        for (row in protoRows) {
            val cid = row.optNullableString("clusterId") ?: continue
            val pidx = row.optInt("prototypeIndex", -1)
            if (pidx < 0) continue
            val emb = parseCsvOrArrayString(row.opt("embedding"))
            val gen = row.optLong("generation", activeGen).let { if (it <= 0L) activeGen else it }
            protos += FaceClusterPrototypeEntity(
                generation = gen,
                clusterId = cid,
                prototypeIndex = pidx,
                embedding = emb,
                sampleCount = row.optLong("sampleCount", 1L),
                providerScope = row.optString("providerScope", "portable").ifBlank { "portable" },
                modelScope = row.optString("modelScope", "portable").ifBlank { "portable" },
                updatedAt = row.optLong("updatedAt", now),
            )
        }
        if (protos.isNotEmpty()) {
            protos.chunked(SQL_CHUNK).forEach { chunk ->
                database.faceClusterDao().upsertPrototypes(chunk)
            }
        }
    }

    private suspend fun applyFaceClusterTagsBatch(
        clusterTagRows: List<JSONObject>,
        now: Long,
    ) {
        if (clusterTagRows.isEmpty()) return
        val tags = ArrayList<FaceClusterTagEntity>(clusterTagRows.size)
        for (row in clusterTagRows) {
            val cu = row.optNullableString("clusterUuid") ?: continue
            val rawTag = row.optNullableString("tagName") ?: row.optNullableString("normalizedTag") ?: continue
            val normTag = UserTagEntity.normalizeName(row.optNullableString("normalizedTag") ?: rawTag)
            val dispTag = UserTagEntity.displayName(rawTag).ifBlank { normTag }
            if (normTag.isBlank()) continue
            tags += FaceClusterTagEntity(
                clusterUuid = cu,
                normalizedTag = normTag,
                tagName = dispTag,
                createdAtMs = row.optLong("createdAtMs", now),
                updatedAtMs = row.optLong("updatedAtMs", now),
                isDeleted = row.optBoolean("isDeleted", false),
            )
        }
        if (tags.isNotEmpty()) {
            tags.chunked(SQL_CHUNK).forEach { chunk ->
                database.faceClusterTagDao().upsertAll(chunk)
            }
        }
    }

    private suspend fun applyFacesBatch(
        faceRows: List<JSONObject>,
        libraryId: String,
        isPatch: Boolean,
        now: Long,
        pathByMediaKey: Map<String, String>,
        tombstones: Set<String>,
        touchedPaths: MutableSet<String>,
        deletedFacePaths: MutableSet<String>,
    ) {
        if (faceRows.isEmpty()) return
        val groupedByPath = LinkedHashMap<String, MutableList<JSONObject>>()
        for (row in faceRows) {
            val fp = resolveFilePath(row, libraryId, pathByMediaKey) ?: continue
            if (fp in tombstones) continue
            groupedByPath.getOrPut(fp) { mutableListOf() }.add(row)
        }
        if (groupedByPath.isEmpty()) return

        val mediaByPath = if (isPatch) {
            groupedByPath.keys.toList().chunked(SQL_CHUNK).flatMap { chunk ->
                database.mediaDao().getByFilePathsLight(chunk)
            }.associateBy { it.filePath }
        } else {
            emptyMap()
        }

        val pathsToDeleteOnce = ArrayList<String>()
        val facesToInsert = ArrayList<FaceEntity>()
        for ((fp, rows) in groupedByPath) {
            if (isPatch) {
                val existingMediaTier = tierRank(mediaByPath[fp]?.syncTier)
                val maxIncomingTier = rows.maxOf { tierRank(it.optNullableString("syncTier")) }
                if (existingMediaTier > maxIncomingTier) {
                    continue
                }
            }
            if (deletedFacePaths.add(fp)) {
                pathsToDeleteOnce += fp
            }
            for (row in rows) {
                val verbatimFaceKey = row.optNullableString("faceKey")
                val clusterUuid = row.optNullableString("clusterUuid")
                val clusterId = row.optNullableString("clusterId") ?: clusterUuid
                val personName = row.optNullableString("personName")
                val embeddingCsv = parseCsvOrArrayString(row.opt("embedding"))
                val rawThumbPath = row.optNullableString("thumbnailPath")
                val resolvedThumbPath = if (!rawThumbPath.isNullOrBlank()) {
                    rawThumbPath
                } else if (!verbatimFaceKey.isNullOrBlank() && verbatimFaceKey.trim().length >= 4) {
                    runCatching {
                        MediaLocator.toExternalPath(
                            libraryId,
                            MediaLocator.thumbRelPath("faces", verbatimFaceKey.trim().lowercase(java.util.Locale.ROOT)),
                        )
                    }.getOrNull()
                } else {
                    null
                }
                facesToInsert += FaceEntity(
                    filePath = fp,
                    clusterId = clusterId,
                    personName = personName,
                    embedding = embeddingCsv,
                    boxLeft = row.optDouble("boxLeft", 0.0).toFloat(),
                    boxTop = row.optDouble("boxTop", 0.0).toFloat(),
                    boxRight = row.optDouble("boxRight", 0.0).toFloat(),
                    boxBottom = row.optDouble("boxBottom", 0.0).toFloat(),
                    thumbnailPath = resolvedThumbPath,
                    detectedAtMs = row.optLong("detectedAtMs", now),
                    faceKey = verbatimFaceKey,
                    clusterUuid = clusterUuid,
                )
            }
            touchedPaths += fp
        }
        if (pathsToDeleteOnce.isNotEmpty()) {
            pathsToDeleteOnce.chunked(SQL_CHUNK).forEach { chunk ->
                database.faceDao().deleteByFilePaths(chunk)
            }
        }
        if (facesToInsert.isNotEmpty()) {
            facesToInsert.chunked(SQL_CHUNK).forEach { chunk ->
                database.faceDao().insertFaces(chunk)
            }
        }
    }

    private suspend fun applyEmbeddingsBatch(
        embeddingRows: List<JSONObject>,
        libraryId: String,
        isPatch: Boolean,
        now: Long,
        pathByMediaKey: Map<String, String>,
        tombstones: Set<String>,
    ) {
        if (embeddingRows.isEmpty()) return
        data class ParsedEmbRow(
            val fp: String,
            val spaceId: String,
            val incomingTier: String,
            val row: JSONObject,
        )
        val parsed = ArrayList<ParsedEmbRow>(embeddingRows.size)
        val pathsBySpace = LinkedHashMap<String, LinkedHashSet<String>>()
        for (row in embeddingRows) {
            val fp = resolveFilePath(row, libraryId, pathByMediaKey) ?: continue
            if (fp in tombstones) continue
            val spaceId = row.optString("spaceId", "").trim()
            if (spaceId.isEmpty()) continue
            val incomingTier = normalizeSyncTier(row.optNullableString("syncTier"))
            parsed += ParsedEmbRow(fp = fp, spaceId = spaceId, incomingTier = incomingTier, row = row)
            if (isPatch) {
                pathsBySpace.getOrPut(spaceId) { LinkedHashSet() }.add(fp)
            }
        }
        if (parsed.isEmpty()) return

        val existingByKey = HashMap<Pair<String, String>, MediaEmbedding>()
        if (isPatch) {
            for ((spaceId, fpSet) in pathsBySpace) {
                fpSet.toList().chunked(SQL_CHUNK).forEach { chunk ->
                    for (existing in database.embeddingDao().getByFilePathsInSpace(chunk, spaceId)) {
                        existingByKey[existing.filePath to spaceId] = existing
                    }
                }
            }
        }

        val toInsert = ArrayList<MediaEmbedding>(parsed.size)
        for (item in parsed) {
            if (isPatch) {
                val existing = existingByKey[item.fp to item.spaceId]
                if (existing != null && tierRank(existing.syncTier) > tierRank(item.incomingTier)) {
                    continue
                }
            }
            val row = item.row
            val declaredCodecId = row.optString("codecId", EmbeddingCodec.CODEC_ID)
                .ifBlank { EmbeddingCodec.CODEC_ID }
            val compacted = decodeCompactEmbeddingBlob(row, declaredCodecId)
            val blob = compacted?.first
            val effectiveCodecId = compacted?.second ?: declaredCodecId
            val csv = row.optNullableString("embedding") ?: ""
            if (blob == null && csv.isEmpty()) continue
            val modelVersion = row.optInt("modelVersion", 1).coerceAtLeast(1)
            val providerId = row.optNullableString("providerId") ?: "pc_scanner"
            val modelId = row.optNullableString("modelId") ?: item.spaceId
            val dimension = row.optInt("dimension", 0).let { dim ->
                if (dim > 0) dim else blob?.let { inferDimFromBlob(it) } ?: 0
            }
            toInsert += MediaEmbedding(
                filePath = item.fp,
                embedding = csv,
                modelVersion = modelVersion,
                generatedAtMs = row.optLong("generatedAtMs", now),
                source = row.optString("source", "portable").ifBlank { "portable" },
                embeddingBlob = blob,
                providerId = providerId,
                modelId = modelId,
                dimension = dimension,
                spaceId = item.spaceId,
                generation = row.optLong("generation", 0L),
                codecId = effectiveCodecId,
                formatVersion = row.optInt("formatVersion", EmbeddingCodec.FORMAT_VERSION),
                mediaKey = row.optNullableString("mediaKey"),
                syncTier = item.incomingTier,
            )
        }
        if (toInsert.isNotEmpty()) {
            toInsert.chunked(SQL_CHUNK).forEach { chunk ->
                database.embeddingDao().insertEmbeddings(chunk)
            }
        }
    }

    private suspend fun applyVideoSegmentEmbeddingsBatch(
        segRows: List<JSONObject>,
        libraryId: String,
        isPatch: Boolean,
        hadPriorSnapshot: Boolean,
        pathByMediaKey: Map<String, String>,
        tombstones: Set<String>,
        clearedVideoSpaceKeys: MutableSet<Pair<String, String>>,
    ) {
        if (segRows.isEmpty()) return
        val grouped = LinkedHashMap<Pair<String, String>, MutableList<VideoSegmentEmbeddingEntity>>()
        val pathsBySpace = LinkedHashMap<String, LinkedHashSet<String>>()
        for (row in segRows) {
            val fp = resolveFilePath(row, libraryId, pathByMediaKey) ?: continue
            if (fp in tombstones) continue
            val spaceId = row.optString("spaceId", "").trim()
            if (spaceId.isEmpty() || !row.has("segmentIndex")) continue
            val declaredCodecId = row.optString("codecId", EmbeddingCodec.CODEC_ID_SQ8)
                .ifBlank { EmbeddingCodec.CODEC_ID_SQ8 }
            val (blob, effectiveCodecId) = decodeCompactEmbeddingBlob(row, declaredCodecId) ?: continue
            val segIndex = row.getInt("segmentIndex")
            val incomingTier = normalizeSyncTier(row.optNullableString("syncTier"))
            val entity = VideoSegmentEmbeddingEntity(
                filePath = fp,
                spaceId = spaceId,
                segmentIndex = segIndex,
                startMs = row.optLong("startMs", 0L),
                endMs = row.optLong("endMs", 0L),
                embeddingBlob = blob,
                dimension = row.optInt("dimension", inferDimFromBlob(blob)),
                codecId = effectiveCodecId,
                formatVersion = row.optInt("formatVersion", EmbeddingCodec.FORMAT_VERSION),
                modelVersion = row.optInt("modelVersion", 1).coerceAtLeast(1),
                syncTier = incomingTier,
            )
            grouped.getOrPut(fp to spaceId) { mutableListOf() }.add(entity)
            if (isPatch) {
                pathsBySpace.getOrPut(spaceId) { LinkedHashSet() }.add(fp)
            }
        }
        if (grouped.isEmpty()) return

        val existingMaxTierByKey = HashMap<Pair<String, String>, Int>()
        if (isPatch) {
            for ((spaceId, fpSet) in pathsBySpace) {
                fpSet.toList().chunked(SQL_CHUNK).forEach { chunk ->
                    for (tierRow in database.videoSegmentEmbeddingDao().getSyncTiersByFilePathsInSpace(chunk, spaceId)) {
                        val key = tierRow.filePath to spaceId
                        val rank = tierRank(tierRow.syncTier)
                        val prev = existingMaxTierByKey[key]
                        if (prev == null || rank > prev) {
                            existingMaxTierByKey[key] = rank
                        }
                    }
                }
            }
        }

        val toInsert = ArrayList<VideoSegmentEmbeddingEntity>()
        for ((key, segs) in grouped) {
            val (fp, spaceId) = key
            if (isPatch) {
                val existingMaxTier = existingMaxTierByKey[key] ?: -1
                val incomingMaxTier = segs.maxOf { tierRank(it.syncTier) }
                if (existingMaxTier > incomingMaxTier) continue
            } else if (hadPriorSnapshot && clearedVideoSpaceKeys.add(key)) {
                database.videoSegmentEmbeddingDao().deleteByFilePathInSpace(fp, spaceId)
            }
            toInsert.addAll(segs)
        }
        if (toInsert.isNotEmpty()) {
            toInsert.chunked(SQL_CHUNK).forEach { chunk ->
                database.videoSegmentEmbeddingDao().insertAll(chunk)
            }
        }
    }

    private suspend fun applyAnalysisStateBatch(
        stateRows: List<JSONObject>,
        libraryId: String,
        now: Long,
        pathByMediaKey: Map<String, String>,
        tombstones: Set<String>,
    ) {
        if (stateRows.isEmpty()) return
        val states = ArrayList<AnalysisStateEntity>(stateRows.size)
        for (row in stateRows) {
            val fp = resolveFilePath(row, libraryId, pathByMediaKey) ?: continue
            if (fp in tombstones) continue
            val stageId = row.optNullableString("stageId") ?: continue
            val status = row.optString("status", AnalysisStateEntity.STATUS_DONE)
                .ifBlank { AnalysisStateEntity.STATUS_DONE }
            states += AnalysisStateEntity(
                filePath = fp,
                stageId = stageId,
                status = status,
                modelVersion = row.optInt("modelVersion", 1).coerceAtLeast(1),
                updatedAtMs = row.optLong("updatedAtMs", row.optLong("analyzedAtMs", now)),
            )
        }
        if (states.isNotEmpty()) {
            states.chunked(SQL_CHUNK).forEach { chunk ->
                database.analysisStateDao().upsertAll(chunk)
            }
        }
    }

    private suspend fun applyFeatureStoreBatch(
        featureRows: List<JSONObject>,
        libraryId: String,
        now: Long,
        pathByMediaKey: Map<String, String>,
        tombstones: Set<String>,
    ) {
        if (featureRows.isEmpty()) return
        val features = ArrayList<FeatureStoreEntity>(featureRows.size)
        for (row in featureRows) {
            val fp = resolveFilePath(row, libraryId, pathByMediaKey) ?: continue
            if (fp in tombstones) continue
            val pluginId = row.optNullableString("pluginId") ?: continue
            val featureType = row.optString("featureType", "generic").ifBlank { "generic" }
            val dataJson = row.optString("dataJson", "{}")
            val schemaJson = row.optString("schemaJson", "{}")
            features += FeatureStoreEntity(
                filePath = fp,
                pluginId = pluginId,
                featureType = featureType,
                dataJson = dataJson,
                schemaJson = schemaJson,
                modelVersion = row.optInt("modelVersion", 1).coerceAtLeast(1),
                generatedAtMs = row.optLong("generatedAtMs", now),
            )
        }
        if (features.isNotEmpty()) {
            features.chunked(SQL_CHUNK).forEach { chunk ->
                database.featureStoreDao().insertAll(chunk)
            }
        }
    }

    private suspend fun applyDeltaOp(
        op: PortableDeltaCodec.DeltaOp,
        libraryId: String,
        lwwClocks: MutableMap<String, Pair<Long, String>>,
        pathByMediaKey: MutableMap<String, String>,
        albumsByUuid: MutableMap<String, AlbumState>,
        albumUuidById: MutableMap<Long, String>,
        tagsByUuid: MutableMap<String, TagState>,
        tagsByNorm: MutableMap<String, TagState>,
        tagUuidById: MutableMap<Long, String>,
        tagUuidAliasForRefs: MutableMap<String, String>,
        pathsToPurge: MutableSet<String>,
        touchedPaths: MutableSet<String>,
    ) {
        val clock = op.lwwClock()
        val p = op.payloadObject()

        when (op.opType) {
            PortableDeltaCodec.OP_FAVORITE -> {
                val fp = resolveFilePath(p, libraryId, pathByMediaKey) ?: return
                if (!lwwAccept(lwwClocks, "media:$fp:isFavorite", clock)) return
                val fav = p.optBoolean("isFavorite", false)
                database.mediaDao().setFavorite(fp, fav)
                database.homeMediaSnapshotDao().setFavorite(fp, fav)
            }

            PortableDeltaCodec.OP_TRASH -> {
                val fp = resolveFilePath(p, libraryId, pathByMediaKey) ?: return
                if (!lwwAccept(lwwClocks, "media:$fp:isTrashed", clock)) return
                val trashed = p.optBoolean("isTrashed", true)
                if (trashed) {
                    val deletedAt = when {
                        p.has("deletedAtMs") && !p.isNull("deletedAtMs") -> p.optLong("deletedAtMs", op.timestampMs)
                        p.has("trashedAtMs") && !p.isNull("trashedAtMs") -> p.optLong("trashedAtMs", op.timestampMs)
                        else -> op.timestampMs
                    }
                    database.mediaDao().moveToTrash(listOf(fp), deletedAt)
                    database.homeMediaSnapshotDao().deleteByPaths(listOf(fp))
                } else {
                    database.mediaDao().restoreFromTrash(listOf(fp))
                    touchedPaths += fp
                }
            }

            PortableDeltaCodec.OP_PURGE -> {
                val fp = resolveFilePath(p, libraryId, pathByMediaKey) ?: return
                if (!lwwAccept(lwwClocks, "media:$fp:purged", clock)) return
                pathsToPurge += fp
                p.optNullableString("mediaKey")?.let { pathByMediaKey.remove(it) }
                val deletedAt = p.optLong("deletedAtMs", p.optLong("purgedAtMs", op.timestampMs))
                database.deletionTombstoneDao().upsert(
                    DeletionTombstoneEntity(
                        pathKey = sha256Hex(fp.toByteArray(StandardCharsets.UTF_8)),
                        filePath = fp,
                        operation = DeletionTombstoneEntity.OP_USER_PERMANENT,
                        state = DeletionTombstoneEntity.STATE_COMPLETED,
                        sourceVersion = "portable",
                        deletedAtMs = deletedAt,
                        createdAt = op.timestampMs,
                        updatedAt = op.timestampMs,
                    ),
                )
            }

            PortableDeltaCodec.OP_ALBUM_UPSERT -> {
                val au = p.optNullableString("albumUuid") ?: return
                val delClock = lwwClocks["album:$au:isDeleted"]
                if (delClock != null && compareClocks(delClock, clock) >= 0) return
                if (!lwwAccept(lwwClocks, "album:$au:upsert", clock)) return

                val existing = albumsByUuid[au]
                val name = p.optNullableString("name") ?: existing?.name ?: ""
                val coverPath = p.optNullableString("coverPath") ?: existing?.coverPath
                val sortOrder = if (p.has("sortOrder")) p.optInt("sortOrder", 0) else (existing?.sortOrder ?: 0)
                val createdAtMs = if (p.has("createdAtMs")) p.optLong("createdAtMs", op.timestampMs) else (existing?.createdAtMs ?: op.timestampMs)

                var nextParentUuid = existing?.parentUuid
                var nextParentId = existing?.parentId
                if (p.has("parentUuid")) {
                    val candidateParent = p.optNullableString("parentUuid")
                    if (candidateParent == null) {
                        nextParentUuid = null
                        nextParentId = null
                    } else if (!wouldCreateAlbumCycle(au, candidateParent, albumsByUuid)) {
                        nextParentUuid = candidateParent
                        nextParentId = albumsByUuid[candidateParent]?.albumId
                    }
                }

                if (existing != null) {
                    database.customAlbumDao().upsertAlbum(
                        CustomAlbumEntity(
                            albumId = existing.albumId,
                            parentId = nextParentId,
                            name = name,
                            coverPath = coverPath,
                            sortOrder = sortOrder,
                            createdAtMs = existing.createdAtMs,
                            updatedAtMs = op.timestampMs,
                            albumUuid = au,
                            isDeleted = false,
                        ),
                    )
                    existing.name = name
                    existing.parentId = nextParentId
                    existing.parentUuid = nextParentUuid
                    existing.coverPath = coverPath
                    existing.sortOrder = sortOrder
                    existing.updatedAtMs = op.timestampMs
                    existing.isDeleted = false
                } else {
                    val insertedId = database.customAlbumDao().insertAlbum(
                        CustomAlbumEntity(
                            parentId = nextParentId,
                            name = name,
                            coverPath = coverPath,
                            sortOrder = sortOrder,
                            createdAtMs = createdAtMs,
                            updatedAtMs = op.timestampMs,
                            albumUuid = au,
                            isDeleted = false,
                        ),
                    )
                    albumsByUuid[au] = AlbumState(
                        albumId = insertedId,
                        albumUuid = au,
                        parentId = nextParentId,
                        parentUuid = nextParentUuid,
                        name = name,
                        coverPath = coverPath,
                        sortOrder = sortOrder,
                        createdAtMs = createdAtMs,
                        updatedAtMs = op.timestampMs,
                        isDeleted = false,
                    )
                    albumUuidById[insertedId] = au
                }
            }

            PortableDeltaCodec.OP_ALBUM_MOVE -> {
                val au = p.optNullableString("albumUuid") ?: return
                val album = albumsByUuid[au] ?: return
                if (album.isDeleted) return
                val candidateParent = p.optNullableString("parentUuid")
                    ?: p.optNullableString("newParentUuid")
                if (candidateParent != null && wouldCreateAlbumCycle(au, candidateParent, albumsByUuid)) {
                    return
                }
                if (!lwwAccept(lwwClocks, "album:$au:parentUuid", clock)) return
                val nextParentId = candidateParent?.let { albumsByUuid[it]?.albumId }
                database.customAlbumDao().updateParent(album.albumId, nextParentId, op.timestampMs)
                album.parentUuid = candidateParent
                album.parentId = nextParentId
                album.updatedAtMs = op.timestampMs
            }

            PortableDeltaCodec.OP_ALBUM_DELETE -> {
                val au = p.optNullableString("albumUuid") ?: return
                if (!lwwAccept(lwwClocks, "album:$au:isDeleted", clock)) return
                val album = albumsByUuid[au]
                if (album != null) {
                    database.customAlbumDao().deleteMembersByAlbumIds(listOf(album.albumId))
                    database.customAlbumDao().softDeleteAlbumsByIds(listOf(album.albumId), op.timestampMs)
                    database.customAlbumDao().detachChildren(listOf(album.albumId), op.timestampMs)
                    album.isDeleted = true
                    album.parentId = null
                    album.parentUuid = null
                    album.updatedAtMs = op.timestampMs
                    for (other in albumsByUuid.values) {
                        if (other.parentUuid == au || other.parentId == album.albumId) {
                            other.parentUuid = null
                            other.parentId = null
                        }
                    }
                } else {
                    val insertedId = database.customAlbumDao().insertAlbum(
                        CustomAlbumEntity(
                            parentId = null,
                            name = "",
                            createdAtMs = op.timestampMs,
                            updatedAtMs = op.timestampMs,
                            albumUuid = au,
                            isDeleted = true,
                        ),
                    )
                    albumsByUuid[au] = AlbumState(insertedId, au, null, null, "", null, 0, op.timestampMs, op.timestampMs, true)
                    albumUuidById[insertedId] = au
                }
            }

            PortableDeltaCodec.OP_ALBUM_MEMBER_ADD -> {
                val au = p.optNullableString("albumUuid") ?: return
                val fp = resolveFilePath(p, libraryId, pathByMediaKey) ?: return
                if (!lwwAccept(lwwClocks, "album_member:$au:$fp", clock)) return
                val album = albumsByUuid[au] ?: return
                if (album.isDeleted) return
                database.customAlbumDao().insertMembers(
                    listOf(
                        CustomAlbumMediaEntity(
                            albumId = album.albumId,
                            filePath = fp,
                            addedAtMs = p.optLong("addedAtMs", op.timestampMs),
                        ),
                    ),
                )
            }

            PortableDeltaCodec.OP_ALBUM_MEMBER_REMOVE -> {
                val au = p.optNullableString("albumUuid") ?: return
                val fp = resolveFilePath(p, libraryId, pathByMediaKey) ?: return
                if (!lwwAccept(lwwClocks, "album_member:$au:$fp", clock)) return
                val album = albumsByUuid[au] ?: return
                database.customAlbumDao().removeMembers(album.albumId, listOf(fp))
            }

            PortableDeltaCodec.OP_TAG_UPSERT -> {
                val tu = p.optNullableString("tagUuid") ?: return
                val delClock = lwwClocks["tag:$tu:isDeleted"]
                if (delClock != null && compareClocks(delClock, clock) >= 0) return
                val prevUpsertClock = lwwClocks["tag:$tu:upsert"]
                if (prevUpsertClock != null && compareClocks(prevUpsertClock, clock) > 0) return

                val rawName = p.optString("name", "")
                val dispName = UserTagEntity.displayName(rawName).ifBlank { rawName }
                val normName = UserTagEntity.normalizeName(p.optNullableString("normalizedName") ?: dispName)
                    .ifBlank { p.optString("normalizedName", "") }
                if (normName.isBlank()) return

                val existingByUuid = tagsByUuid[tu]
                    ?: database.userTagDao().getByUuid(tu)?.let { tag ->
                        TagState(tag.tagId, tu, tag.name, tag.normalizedName, tag.colorHex, tag.pinned, tag.createdAtMs, tag.updatedAtMs, tag.isDeleted)
                    }
                val existingByNorm = tagsByNorm[normName]
                    ?: database.userTagDao().getByNormalizedNameAnyState(normName)?.let { tag ->
                        val resolvedUuid = tag.tagUuid.ifBlank { tagUuidById[tag.tagId] ?: "" }
                        TagState(tag.tagId, resolvedUuid, tag.name, tag.normalizedName, tag.colorHex, tag.pinned, tag.createdAtMs, tag.updatedAtMs, tag.isDeleted)
                    }

                if (existingByUuid != null) {
                    val existing = existingByUuid
                    val colorHex = p.optNullableString("colorHex") ?: existing.colorHex
                    val pinned = when {
                        p.has("pinned") -> p.optBoolean("pinned", false)
                        p.has("isPinned") -> p.optBoolean("isPinned", false)
                        else -> existing.pinned
                    }
                    val conflict = tagsByNorm[normName]
                        ?: database.userTagDao().getByNormalizedNameAnyState(normName)?.let { tag ->
                            val cUuid = tag.tagUuid.ifBlank { tagUuidById[tag.tagId] ?: "tag-${tag.tagId}" }
                            TagState(tag.tagId, cUuid, tag.name, tag.normalizedName, tag.colorHex, tag.pinned, tag.createdAtMs, tag.updatedAtMs, tag.isDeleted)
                        }
                    if (conflict != null && conflict.tagId != existing.tagId) {
                        val conflictUuid = conflict.tagUuid.ifBlank { tagUuidById[conflict.tagId] ?: "tag-${conflict.tagId}" }
                        if (conflict.isDeleted) {
                            val retired = nextRetiredNormalizedName(conflict.tagId, normName, tagsByNorm)
                            database.userTagDao().retireTombstonedNormalizedName(conflict.tagId, retired, conflict.updatedAtMs)
                            if (tagsByNorm[normName]?.tagId == conflict.tagId) {
                                tagsByNorm.remove(normName)
                            }
                            conflict.normalizedName = retired
                            tagsByNorm[retired] = conflict
                        } else {
                            val conflictClock = lwwClocks["tag:$conflictUuid:upsert"] ?: (conflict.updatedAtMs to "")
                            val cmp = compareClocks(clock, conflictClock)
                            val incomingWins = cmp > 0 || (cmp == 0 && tu > conflictUuid)
                            if (!incomingWins) {
                                // Preserve newer/winning active conflict; do not execute conflicting resurrectTag
                                tagsByNorm[normName] = conflict
                                tagsByUuid[conflictUuid] = conflict
                                tagsByNorm[existing.normalizedName] = existing
                                return
                            }
                            // Incoming op wins active collision: migrate refs from conflict -> existing, then retire conflict
                            val migratedPaths = collectTagFilePaths(conflict.tagId)
                            if (migratedPaths.isNotEmpty()) {
                                database.userTagDao().copyRefsToTag(conflict.tagId, existing.tagId)
                                database.userTagDao().deleteRefsByTagId(conflict.tagId)
                                touchedPaths += migratedPaths
                            }
                            val retired = nextRetiredNormalizedName(conflict.tagId, normName, tagsByNorm)
                            database.userTagDao().retireTag(conflict.tagId, retired, op.timestampMs)
                            if (tagsByNorm[normName]?.tagId == conflict.tagId) {
                                tagsByNorm.remove(normName)
                            }
                            conflict.normalizedName = retired
                            conflict.isDeleted = true
                            conflict.updatedAtMs = op.timestampMs
                            tagsByNorm[retired] = conflict
                            tagsByUuid[conflictUuid] = conflict
                            tagUuidAliasForRefs[conflictUuid] = tu
                            lwwClocks["tag:$conflictUuid:isDeleted"] = clock
                            lwwClocks["tag:$conflictUuid:upsert"] = clock
                        }
                    }

                    database.userTagDao().resurrectTag(
                        tagId = existing.tagId,
                        name = dispName,
                        normalizedName = normName,
                        colorHex = colorHex,
                        pinned = pinned,
                        tagUuid = tu,
                        updatedAtMs = op.timestampMs,
                    )
                    lwwClocks["tag:$tu:upsert"] = clock
                    tagUuidAliasForRefs.remove(tu)
                    if (tagsByNorm[existing.normalizedName]?.tagId == existing.tagId) {
                        tagsByNorm.remove(existing.normalizedName)
                    }
                    existing.tagUuid = tu
                    existing.name = dispName
                    existing.normalizedName = normName
                    existing.colorHex = colorHex
                    existing.pinned = pinned
                    existing.updatedAtMs = op.timestampMs
                    existing.isDeleted = false
                    tagsByUuid[tu] = existing
                    tagsByNorm[normName] = existing
                    tagUuidById[existing.tagId] = tu
                    touchedPaths += collectTagFilePaths(existing.tagId)
                } else if (existingByNorm != null) {
                    val prevUuid = existingByNorm.tagUuid
                    if (prevUuid.isBlank()) {
                        // Legacy un-UUID'd row: safe to claim in place with tu
                        val existingClock = existingByNorm.updatedAtMs to ""
                        val cmp = compareClocks(clock, existingClock)
                        if (existingByNorm.isDeleted && cmp <= 0) return
                        if (!existingByNorm.isDeleted && cmp < 0) return
                        val colorHex = p.optNullableString("colorHex") ?: existingByNorm.colorHex
                        val pinned = when {
                            p.has("pinned") -> p.optBoolean("pinned", false)
                            p.has("isPinned") -> p.optBoolean("isPinned", false)
                            else -> existingByNorm.pinned
                        }
                        database.userTagDao().resurrectTag(
                            tagId = existingByNorm.tagId,
                            name = dispName,
                            normalizedName = normName,
                            colorHex = colorHex,
                            pinned = pinned,
                            tagUuid = tu,
                            updatedAtMs = op.timestampMs,
                        )
                        lwwClocks["tag:$tu:upsert"] = clock
                        tagUuidAliasForRefs.remove(tu)
                        existingByNorm.tagUuid = tu
                        existingByNorm.name = dispName
                        existingByNorm.normalizedName = normName
                        existingByNorm.colorHex = colorHex
                        existingByNorm.pinned = pinned
                        existingByNorm.updatedAtMs = op.timestampMs
                        existingByNorm.isDeleted = false
                        tagsByUuid[tu] = existingByNorm
                        tagsByNorm[normName] = existingByNorm
                        tagUuidById[existingByNorm.tagId] = tu
                        touchedPaths += collectTagFilePaths(existingByNorm.tagId)
                    } else if (existingByNorm.isDeleted) {
                        // Case A: tombstoned row with different prevUuid — retire its normName and insert brand-new row for tu
                        val retired = nextRetiredNormalizedName(existingByNorm.tagId, normName, tagsByNorm)
                        database.userTagDao().retireTombstonedNormalizedName(existingByNorm.tagId, retired, existingByNorm.updatedAtMs)
                        if (tagsByNorm[normName]?.tagId == existingByNorm.tagId) {
                            tagsByNorm.remove(normName)
                        }
                        existingByNorm.normalizedName = retired
                        tagsByNorm[retired] = existingByNorm
                        tagsByUuid[prevUuid] = existingByNorm
                        tagUuidById[existingByNorm.tagId] = prevUuid

                        val colorHex = p.optNullableString("colorHex")
                        val pinned = when {
                            p.has("pinned") -> p.optBoolean("pinned", false)
                            p.has("isPinned") -> p.optBoolean("isPinned", false)
                            else -> false
                        }
                        val insertedId = database.userTagDao().insertTag(
                            UserTagEntity(
                                name = dispName,
                                normalizedName = normName,
                                colorHex = colorHex,
                                pinned = pinned,
                                createdAtMs = p.optLong("createdAtMs", op.timestampMs),
                                updatedAtMs = op.timestampMs,
                                tagUuid = tu,
                                isDeleted = false,
                            ),
                        )
                        val resolvedId = if (insertedId > 0L) insertedId else database.userTagDao().getByNormalizedNameAnyState(normName)?.tagId ?: return
                        val st = TagState(resolvedId, tu, dispName, normName, colorHex, pinned, p.optLong("createdAtMs", op.timestampMs), op.timestampMs, false)
                        lwwClocks["tag:$tu:upsert"] = clock
                        tagUuidAliasForRefs.remove(tu)
                        tagsByUuid[tu] = st
                        tagsByNorm[normName] = st
                        tagUuidById[resolvedId] = tu
                    } else {
                        // Case B: active row with different prevUuid — LWW + UUID tie-break without hijacking prevUuid's tagId
                        val existingClock = lwwClocks["tag:$prevUuid:upsert"] ?: (existingByNorm.updatedAtMs to "")
                        val cmp = compareClocks(clock, existingClock)
                        val incomingWins = cmp > 0 || (cmp == 0 && tu > prevUuid)
                        if (!incomingWins) {
                            tagUuidAliasForRefs[tu] = prevUuid
                            return
                        }
                        val migratedPaths = collectTagFilePaths(existingByNorm.tagId)
                        val retired = nextRetiredNormalizedName(existingByNorm.tagId, normName, tagsByNorm)
                        database.userTagDao().retireTag(existingByNorm.tagId, retired, op.timestampMs)
                        if (tagsByNorm[normName]?.tagId == existingByNorm.tagId) {
                            tagsByNorm.remove(normName)
                        }
                        existingByNorm.normalizedName = retired
                        existingByNorm.isDeleted = true
                        existingByNorm.updatedAtMs = op.timestampMs
                        tagsByNorm[retired] = existingByNorm
                        tagsByUuid[prevUuid] = existingByNorm
                        tagUuidById[existingByNorm.tagId] = prevUuid
                        lwwClocks["tag:$prevUuid:isDeleted"] = clock
                        lwwClocks["tag:$prevUuid:upsert"] = clock

                        val colorHex = p.optNullableString("colorHex")
                        val pinned = when {
                            p.has("pinned") -> p.optBoolean("pinned", false)
                            p.has("isPinned") -> p.optBoolean("isPinned", false)
                            else -> false
                        }
                        val insertedId = database.userTagDao().insertTag(
                            UserTagEntity(
                                name = dispName,
                                normalizedName = normName,
                                colorHex = colorHex,
                                pinned = pinned,
                                createdAtMs = p.optLong("createdAtMs", op.timestampMs),
                                updatedAtMs = op.timestampMs,
                                tagUuid = tu,
                                isDeleted = false,
                            ),
                        )
                        val resolvedId = if (insertedId > 0L) insertedId else database.userTagDao().getByNormalizedNameAnyState(normName)?.tagId ?: return
                        if (migratedPaths.isNotEmpty()) {
                            database.userTagDao().copyRefsToTag(existingByNorm.tagId, resolvedId)
                            database.userTagDao().deleteRefsByTagId(existingByNorm.tagId)
                            touchedPaths += migratedPaths
                        }
                        val st = TagState(resolvedId, tu, dispName, normName, colorHex, pinned, p.optLong("createdAtMs", op.timestampMs), op.timestampMs, false)
                        lwwClocks["tag:$tu:upsert"] = clock
                        tagUuidAliasForRefs[prevUuid] = tu
                        tagUuidAliasForRefs.remove(tu)
                        tagsByUuid[tu] = st
                        tagsByNorm[normName] = st
                        tagUuidById[resolvedId] = tu
                        touchedPaths += collectTagFilePaths(resolvedId)
                    }
                } else {
                    val colorHex = p.optNullableString("colorHex")
                    val pinned = when {
                        p.has("pinned") -> p.optBoolean("pinned", false)
                        p.has("isPinned") -> p.optBoolean("isPinned", false)
                        else -> false
                    }
                    val insertedId = database.userTagDao().insertTag(
                        UserTagEntity(
                            name = dispName,
                            normalizedName = normName,
                            colorHex = colorHex,
                            pinned = pinned,
                            createdAtMs = p.optLong("createdAtMs", op.timestampMs),
                            updatedAtMs = op.timestampMs,
                            tagUuid = tu,
                            isDeleted = false,
                        ),
                    )
                    val resolvedId = if (insertedId > 0L) insertedId else database.userTagDao().getByNormalizedNameAnyState(normName)?.tagId ?: return
                    val st = TagState(resolvedId, tu, dispName, normName, colorHex, pinned, p.optLong("createdAtMs", op.timestampMs), op.timestampMs, false)
                    lwwClocks["tag:$tu:upsert"] = clock
                    tagUuidAliasForRefs.remove(tu)
                    tagsByUuid[tu] = st
                    tagsByNorm[normName] = st
                    tagUuidById[resolvedId] = tu
                }
            }

            PortableDeltaCodec.OP_TAG_DELETE -> {
                val tu = p.optNullableString("tagUuid") ?: return
                if (!lwwAccept(lwwClocks, "tag:$tu:isDeleted", clock)) return
                val tag = tagsByUuid[tu] ?: return
                val affected = collectTagFilePaths(tag.tagId)
                database.userTagDao().deleteRefsByTagId(tag.tagId)
                database.userTagDao().softDeleteTagById(tag.tagId, op.timestampMs)
                tag.isDeleted = true
                tag.updatedAtMs = op.timestampMs
                touchedPaths += affected
            }

            PortableDeltaCodec.OP_TAG_REF_ADD -> {
                val rawTu = p.optNullableString("tagUuid") ?: return
                val fp = resolveFilePath(p, libraryId, pathByMediaKey) ?: return
                val tu = resolveTagUuidAlias(rawTu, tagUuidAliasForRefs)
                if (!lwwAccept(lwwClocks, "tag_ref:$tu:$fp", clock)) return
                val tag = tagsByUuid[tu] ?: return
                if (tag.isDeleted) return
                database.userTagDao().insertRefs(
                    listOf(
                        MediaTagRefEntity(
                            filePath = fp,
                            tagId = tag.tagId,
                            createdAtMs = p.optLong("createdAtMs", op.timestampMs),
                        ),
                    ),
                )
                touchedPaths += fp
            }

            PortableDeltaCodec.OP_TAG_REF_REMOVE -> {
                val rawTu = p.optNullableString("tagUuid") ?: return
                val fp = resolveFilePath(p, libraryId, pathByMediaKey) ?: return
                val tu = resolveTagUuidAlias(rawTu, tagUuidAliasForRefs)
                if (!lwwAccept(lwwClocks, "tag_ref:$tu:$fp", clock)) return
                val tag = tagsByUuid[tu] ?: return
                database.userTagDao().deleteRefsForTagAndFiles(tag.tagId, listOf(fp))
                touchedPaths += fp
            }

            PortableDeltaCodec.OP_PERSON_NAME_SET -> {
                if (isLite) return
                val cu = p.optNullableString("clusterUuid") ?: return
                if (!lwwAccept(lwwClocks, "person:$cu:personName", clock)) return
                val nameVal = p.optNullableString("personName")
                val clusterIds = resolveClusterIdsByUuid(cu)
                for (cid in clusterIds) {
                    ensureExactClusterUuidMeta(cid, cu, op.timestampMs)
                    database.faceClusterDao().setPersonName(cid, nameVal, op.timestampMs)
                    touchedPaths += database.faceDao().getFilePathsForCluster(cid)
                }
                updateFacesNameByClusterUuid(cu, nameVal)
            }

            PortableDeltaCodec.OP_PERSON_HIDE -> {
                if (isLite) return
                val cu = p.optNullableString("clusterUuid") ?: return
                if (!lwwAccept(lwwClocks, "person:$cu:status", clock)) return
                val hidden = when {
                    p.has("hidden") -> p.optBoolean("hidden", false)
                    p.has("isHidden") -> p.optBoolean("isHidden", false)
                    else -> p.optString("status", "").equals("HIDDEN", ignoreCase = true)
                }
                val status = if (hidden) FaceClusterMetaEntity.STATUS_HIDDEN else FaceClusterMetaEntity.STATUS_ACTIVE
                for (cid in resolveClusterIdsByUuid(cu)) {
                    ensureExactClusterUuidMeta(cid, cu, op.timestampMs)
                    database.faceClusterDao().setClusterStatus(cid, status, op.timestampMs)
                    touchedPaths += database.faceDao().getFilePathsForCluster(cid)
                }
            }

            PortableDeltaCodec.OP_PERSON_TAG_ADD -> {
                if (isLite) return
                val cu = p.optNullableString("clusterUuid") ?: return
                val rawTag = p.optNullableString("tagName") ?: p.optNullableString("normalizedTag") ?: return
                val normTag = UserTagEntity.normalizeName(p.optNullableString("normalizedTag") ?: rawTag)
                val dispTag = UserTagEntity.displayName(rawTag).ifBlank { normTag }
                if (normTag.isBlank()) return
                if (!lwwAccept(lwwClocks, "person_tag:$cu:$normTag", clock)) return
                database.faceClusterTagDao().upsert(
                    FaceClusterTagEntity(
                        clusterUuid = cu,
                        normalizedTag = normTag,
                        tagName = dispTag,
                        createdAtMs = op.timestampMs,
                        updatedAtMs = op.timestampMs,
                        isDeleted = false,
                    ),
                )
                for (cid in resolveClusterIdsByUuid(cu)) {
                    touchedPaths += database.faceDao().getFilePathsForCluster(cid)
                }
            }

            PortableDeltaCodec.OP_PERSON_TAG_REMOVE -> {
                if (isLite) return
                val cu = p.optNullableString("clusterUuid") ?: return
                val rawTag = p.optNullableString("tagName") ?: p.optNullableString("normalizedTag") ?: return
                val normTag = UserTagEntity.normalizeName(p.optNullableString("normalizedTag") ?: rawTag)
                if (normTag.isBlank()) return
                if (!lwwAccept(lwwClocks, "person_tag:$cu:$normTag", clock)) return
                database.faceClusterTagDao().markDeleted(cu, normTag, op.timestampMs)
                for (cid in resolveClusterIdsByUuid(cu)) {
                    touchedPaths += database.faceDao().getFilePathsForCluster(cid)
                }
            }

            PortableDeltaCodec.OP_FACE_MERGE -> {
                if (isLite) return
                val targetCu = p.optNullableString("targetClusterUuid") ?: return
                val sources = LinkedHashSet<String>()
                p.optNullableString("sourceClusterUuid")?.let { sources += it }
                p.optJSONArray("sourceClusterUuids")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optString(i, "").trim().takeIf { it.isNotEmpty() }?.let { sources += it }
                    }
                }
                val targetCids = resolveClusterIdsByUuid(targetCu)
                val targetCid = targetCids.firstOrNull() ?: targetCu
                val targetName = targetCids.firstNotNullOfOrNull { database.faceClusterDao().latestPersonName(it) }

                for (srcCu in sources) {
                    if (srcCu == targetCu) continue
                    val srcCids = resolveClusterIdsByUuid(srcCu)
                    val srcName = srcCids.firstNotNullOfOrNull { database.faceClusterDao().latestPersonName(it) }
                    val effectiveName = targetName ?: srcName
                    for (srcCid in srcCids) {
                        val affected = database.faceDao().getFilePathsForCluster(srcCid)
                        database.faceDao().reassignCluster(srcCid, targetCid)
                        if (affected.isNotEmpty()) {
                            affected.chunked(SQL_CHUNK).forEach { chunk ->
                                database.mediaDao().updateFaceClusterIdWhereMatches(chunk, srcCid, targetCid)
                            }
                            touchedPaths += affected
                        }
                        database.faceClusterDao().setClusterStatus(srcCid, FaceClusterMetaEntity.STATUS_HIDDEN, op.timestampMs)
                    }
                    reassignFacesClusterUuid(srcCu, targetCu, targetCid, effectiveName)
                    if (targetName == null && srcName != null) {
                        database.faceClusterDao().setPersonName(targetCid, srcName, op.timestampMs)
                    }
                    // Adopt active tags from source cluster
                    val srcTags = database.faceClusterTagDao().getActiveForCluster(srcCu)
                    if (srcTags.isNotEmpty()) {
                        val existingTargetTags = database.faceClusterTagDao().getActiveForCluster(targetCu)
                            .associateBy { it.normalizedTag }
                        val migrated = srcTags.filter { it.normalizedTag !in existingTargetTags }.map {
                            it.copy(clusterUuid = targetCu)
                        }
                        if (migrated.isNotEmpty()) {
                            database.faceClusterTagDao().upsertAll(migrated)
                        }
                        srcTags.forEach { st ->
                            database.faceClusterTagDao().markDeleted(srcCu, st.normalizedTag, op.timestampMs)
                        }
                    }
                }
            }

            PortableDeltaCodec.OP_FACE_REMOVE_OR_REASSIGN -> {
                if (isLite) return
                val faceKey = p.optNullableString("faceKey") ?: return
                if (!lwwAccept(lwwClocks, "face_struct:$faceKey", clock)) return
                val action = p.optString("action", "").trim().uppercase(Locale.ROOT)
                val targetCu = p.optNullableString("targetClusterUuid")
                val db = database.openHelper.writableDatabase
                val affectedPaths = ArrayList<String>()
                db.query("SELECT DISTINCT filePath FROM faces WHERE faceKey = ?", arrayOf(faceKey)).use { c ->
                    while (c.moveToNext()) {
                        c.getString(0)?.let { affectedPaths += it }
                    }
                }
                if (action == "REMOVE" || (action.isEmpty() && targetCu == null)) {
                    db.execSQL(
                        "UPDATE faces SET clusterId = NULL, clusterUuid = NULL, personName = NULL WHERE faceKey = ?",
                        arrayOf(faceKey),
                    )
                    for (fp in affectedPaths) {
                        val remaining = database.faceDao().getRemainingClusterIdForPhoto(fp)
                        if (remaining != null) {
                            database.mediaDao().setFaceClusterId(fp, remaining)
                        } else {
                            database.mediaDao().clearFaceClusterId(listOf(fp))
                        }
                    }
                } else if (action == "REASSIGN" && targetCu != null) {
                    val targetCid = resolveClusterIdsByUuid(targetCu).firstOrNull() ?: targetCu
                    val targetName = database.faceClusterDao().latestPersonName(targetCid)
                    db.execSQL(
                        "UPDATE faces SET clusterId = ?, clusterUuid = ?, personName = ? WHERE faceKey = ?",
                        arrayOf(targetCid, targetCu, targetName, faceKey),
                    )
                }
                touchedPaths += affectedPaths
            }
        }
    }

    private fun incomingTagWinsActiveCollision(
        incomingUpdatedAt: Long,
        incomingUuid: String,
        conflictUpdatedAt: Long,
        conflictUuid: String,
    ): Boolean {
        if (incomingUpdatedAt != conflictUpdatedAt) {
            return incomingUpdatedAt > conflictUpdatedAt
        }
        return incomingUuid > conflictUuid
    }

    private fun nextRetiredNormalizedName(
        tagId: Long,
        norm: String,
        tagsByNorm: Map<String, *>,
    ): String {
        val base = "__deleted_${tagId}_$norm"
        if (!tagsByNorm.containsKey(base)) return base
        var idx = 1
        while (true) {
            val candidate = "__deleted_${tagId}_${idx}_$norm"
            if (!tagsByNorm.containsKey(candidate)) return candidate
            idx++
        }
    }

    private fun resolveTagUuidAlias(uuid: String, aliases: Map<String, String>): String {
        var cur = uuid
        val visited = HashSet<String>(4)
        while (true) {
            if (!visited.add(cur)) return cur
            cur = aliases[cur] ?: return cur
        }
    }

    private fun wouldCreateAlbumCycle(
        albumUuid: String,
        candidateParentUuid: String?,
        albumsByUuid: Map<String, AlbumState>,
        desiredParentUuid: Map<String, String?>? = null,
    ): Boolean {
        if (candidateParentUuid.isNullOrBlank()) return false
        if (candidateParentUuid == albumUuid) return true
        val seen = HashSet<String>().apply { add(albumUuid) }
        var cur: String? = candidateParentUuid
        while (cur != null) {
            if (!seen.add(cur)) return true
            val parent = albumsByUuid[cur] ?: return true
            if (parent.isDeleted) return true
            cur = if (desiredParentUuid != null && cur in desiredParentUuid) {
                desiredParentUuid[cur]
            } else {
                parent.parentUuid
            }
        }
        return false
    }

    private fun seedLwwClock(
        lwwClocks: MutableMap<String, Pair<Long, String>>,
        key: String,
        timestampMs: Long,
    ) {
        val candidate = timestampMs to ""
        val prev = lwwClocks[key]
        if (prev == null || compareClocks(candidate, prev) > 0) {
            lwwClocks[key] = candidate
        }
    }

    private fun lwwAccept(
        lwwClocks: MutableMap<String, Pair<Long, String>>,
        key: String,
        opClock: Pair<Long, String>,
    ): Boolean {
        val prev = lwwClocks[key]
        if (prev != null && compareClocks(prev, opClock) > 0) {
            return false
        }
        lwwClocks[key] = opClock
        return true
    }

    private fun compareClocks(a: Pair<Long, String>, b: Pair<Long, String>): Int {
        val tsCmp = a.first.compareTo(b.first)
        if (tsCmp != 0) return tsCmp
        return a.second.compareTo(b.second)
    }

    private fun buildMediaEntity(
        row: JSONObject,
        extPath: String,
        libraryId: String,
        relPath: String?,
        existing: MediaEntity?,
        now: Long,
    ): MediaEntity {
        val fileName = row.optNullableString("fileName") ?: extPath.substringAfterLast('/')
        val rawType = row.optNullableString("mediaType")?.uppercase(Locale.ROOT)
        val mediaType = when {
            rawType == "VIDEO" -> MediaType.VIDEO
            rawType == "IMAGE" -> MediaType.IMAGE
            isVideoExtension(fileName) -> MediaType.VIDEO
            else -> existing?.mediaType ?: MediaType.IMAGE
        }
        val modifiedAtMs = row.optLong("modifiedAtMs", existing?.modifiedAtMs ?: now)
        val capturedAtMs = row.optLong("capturedAtMs", modifiedAtMs)
        val parentPath = extPath.substringBeforeLast('/', "ext://$libraryId")

        val rawAiLabels = if (isLite) {
            null
        } else {
            val raw = row.opt("aiLabels")
            when (raw) {
                is JSONArray -> {
                    val labels = ArrayList<String>(raw.length())
                    for (i in 0 until raw.length()) {
                        val s = raw.optString(i, "").trim()
                        if (s.isNotEmpty()) labels += s
                    }
                    labels.joinToString(",").ifEmpty { null }
                }
                is String -> raw.trim().ifEmpty { null }
                else -> existing?.aiLabels
            }
        }

        return MediaEntity(
            filePath = extPath,
            fileName = fileName,
            mediaType = mediaType,
            capturedAtMs = capturedAtMs,
            modifiedAtMs = modifiedAtMs,
            indexedAtMs = row.optLong("indexedAtMs", existing?.indexedAtMs ?: now),
            parentPath = parentPath,
            fileSize = row.optLong("fileSize", existing?.fileSize ?: 0L),
            isFavorite = row.optBoolean("isFavorite", existing?.isFavorite ?: false),
            isTrashed = row.optBoolean("isTrashed", existing?.isTrashed ?: false),
            width = row.optInt("width", existing?.width ?: 0),
            height = row.optInt("height", existing?.height ?: 0),
            mimeType = row.optString("mimeType", existing?.mimeType ?: ""),
            durationMs = row.optLong("durationMs", existing?.durationMs ?: 0L),
            latitude = row.optNullableDouble("latitude") ?: existing?.latitude,
            longitude = row.optNullableDouble("longitude") ?: existing?.longitude,
            make = row.optNullableString("make") ?: existing?.make,
            model = row.optNullableString("model") ?: existing?.model,
            aperture = row.optNullableString("aperture") ?: existing?.aperture,
            focalLength = row.optNullableString("focalLength") ?: existing?.focalLength,
            iso = row.optNullableString("iso") ?: existing?.iso,
            exposureTime = row.optNullableString("exposureTime") ?: existing?.exposureTime,
            orientation = row.optInt("orientation", existing?.orientation ?: 0),
            sceneType = if (isLite) null else (row.optNullableString("sceneType") ?: existing?.sceneType),
            thumbnailPath = existing?.thumbnailPath,
            fingerprintHead = row.optNullableString("fingerprintHead") ?: existing?.fingerprintHead,
            perceptualHash = row.optLong("perceptualHash", existing?.perceptualHash ?: 0L),
            ocrText = if (isLite) null else (row.optNullableString("ocrText") ?: existing?.ocrText),
            qualityScore = if (isLite) 0f else row.optDouble("qualityScore", existing?.qualityScore?.toDouble() ?: 0.0).toFloat(),
            deletedAtMs = row.optLong("deletedAtMs", existing?.deletedAtMs ?: 0L),
            isCorrupted = row.optBoolean("isCorrupted", existing?.isCorrupted ?: false),
            faceClusterId = if (isLite) null else (row.optNullableString("faceClusterId") ?: existing?.faceClusterId),
            scanGeneration = existing?.scanGeneration ?: 0L,
            mediaDomain = if (isLite) null else (row.optNullableString("mediaDomain") ?: existing?.mediaDomain),
            aiLabels = rawAiLabels,
            aigcPrompt = if (isLite) null else (row.optNullableString("aigcPrompt") ?: existing?.aigcPrompt),
            aigcModel = if (isLite) null else (row.optNullableString("aigcModel") ?: existing?.aigcModel),
            libraryId = libraryId,
            relativePath = relPath?.takeIf { it.isNotBlank() } ?: existing?.relativePath,
            mediaKey = row.optNullableString("mediaKey") ?: existing?.mediaKey,
            isOnline = true,
            syncTier = normalizeSyncTier(row.optNullableString("syncTier") ?: existing?.syncTier),
            contentFingerprint = row.optNullableString("contentFingerprint") ?: existing?.contentFingerprint,
        )
    }

    private fun resolveFilePath(
        obj: JSONObject,
        libraryId: String,
        pathByMediaKey: Map<String, String>,
    ): String? {
        val mk = obj.optNullableString("mediaKey")
        if (!mk.isNullOrBlank()) {
            pathByMediaKey[mk]?.let { return it }
        }
        val rel = obj.optNullableString("relativePath")
        if (!rel.isNullOrBlank()) {
            return runCatching { MediaLocator.toExternalPath(libraryId, rel) }.getOrNull()
        }
        return obj.optNullableString("filePath")
    }

    private fun loadExistingMediaKeyMap(libraryId: String): MutableMap<String, String> {
        val map = HashMap<String, String>()
        val db = database.openHelper.readableDatabase
        db.query(
            "SELECT filePath, mediaKey FROM media_items WHERE libraryId = ? AND mediaKey IS NOT NULL AND mediaKey != ''",
            arrayOf(libraryId),
        ).use { c ->
            while (c.moveToNext()) {
                val fp = c.getString(0) ?: continue
                val mk = c.getString(1) ?: continue
                map[mk] = fp
            }
        }
        return map
    }

    private fun collectAllMediaPathsForLibrary(libraryId: String): Set<String> {
        val out = HashSet<String>()
        val db = database.openHelper.readableDatabase
        db.query("SELECT filePath FROM media_items WHERE libraryId = ?", arrayOf(libraryId)).use { c ->
            while (c.moveToNext()) {
                c.getString(0)?.let { out += it }
            }
        }
        return out
    }

    private suspend fun collectTagFilePaths(tagId: Long): List<String> {
        val out = ArrayList<String>()
        var afterPath: String? = null
        while (true) {
            val page = database.userTagDao().getFilePathsByTagIdAfter(tagId, afterPath, SQL_CHUNK)
            if (page.isEmpty()) break
            out += page
            afterPath = page.last()
            if (page.size < SQL_CHUNK) break
        }
        return out
    }

    private fun resolveClusterIdsByUuid(clusterUuid: String): List<String> {
        val out = LinkedHashSet<String>()
        val db = database.openHelper.readableDatabase
        db.query(
            "SELECT DISTINCT clusterId FROM face_cluster_meta WHERE clusterUuid = ? AND clusterId IS NOT NULL AND clusterId != ''",
            arrayOf(clusterUuid),
        ).use { c ->
            while (c.moveToNext()) {
                c.getString(0)?.let { out += it }
            }
        }
        db.query(
            "SELECT DISTINCT clusterId FROM faces WHERE clusterUuid = ? AND clusterId IS NOT NULL AND clusterId != ''",
            arrayOf(clusterUuid),
        ).use { c ->
            while (c.moveToNext()) {
                c.getString(0)?.let { out += it }
            }
        }
        if (out.isEmpty() && clusterUuid.startsWith("clu-")) {
            out += clusterUuid.removePrefix("clu-")
        }
        if (out.isEmpty()) {
            out += clusterUuid
        }
        return out.toList()
    }

    private suspend fun ensureExactClusterUuidMeta(clusterId: String, clusterUuid: String, now: Long) {
        val existingUuid = database.faceClusterDao().latestClusterUuid(clusterId)
        if (existingUuid.isNullOrBlank()) {
            val gen = database.faceClusterDao().ensureActiveGeneration(now)
            val existingMeta = database.faceClusterDao().getMeta(gen, clusterId)
            if (existingMeta == null) {
                database.faceClusterDao().upsertMetaWithClusterUuid(
                    FaceClusterMetaEntity(
                        generation = gen,
                        clusterId = clusterId,
                        personName = database.faceClusterDao().latestPersonName(clusterId),
                        status = database.faceClusterDao().latestStatus(clusterId) ?: FaceClusterMetaEntity.STATUS_ACTIVE,
                        providerScope = "portable",
                        modelScope = "portable",
                        createdAt = now,
                        updatedAt = now,
                        clusterUuid = clusterUuid,
                    ),
                )
            } else {
                database.faceClusterDao().upsertMetaWithClusterUuid(
                    existingMeta.copy(clusterUuid = clusterUuid, updatedAt = now),
                )
            }
        }
    }

    private fun updateFacesNameByClusterUuid(clusterUuid: String, personName: String?) {
        database.openHelper.writableDatabase.execSQL(
            "UPDATE faces SET personName = ? WHERE clusterUuid = ?",
            arrayOf(personName, clusterUuid),
        )
    }

    private fun reassignFacesClusterUuid(
        sourceClusterUuid: String,
        targetClusterUuid: String,
        targetClusterId: String,
        personName: String?,
    ) {
        database.openHelper.writableDatabase.execSQL(
            "UPDATE faces SET clusterUuid = ?, clusterId = ?, personName = COALESCE(?, personName) WHERE clusterUuid = ?",
            arrayOf(targetClusterUuid, targetClusterId, personName, sourceClusterUuid),
        )
    }

    private suspend fun listNonDirEntries(
        backend: StorageBackend,
        relDir: String,
    ) = runCatching { backend.listFiles(relDir) }
        .getOrDefault(emptyList())
        .filter { !it.isDirectory }
        .sortedBy { it.name }

    private suspend fun deviceIdForSync(): String =
        prefsStore?.getOrCreateDeviceId() ?: defaultDeviceId

    private suspend fun loadAppliedPatchIds(libraryId: String): Set<String> =
        prefsStore?.getAppliedPatchIds(libraryId)
            ?: inMemoryAppliedPatches[libraryId].orEmpty()

    private suspend fun saveAppliedPatchIds(libraryId: String, ids: Set<String>) {
        if (prefsStore != null) {
            prefsStore.setAppliedPatchIds(libraryId, ids)
        } else {
            inMemoryAppliedPatches[libraryId] = ids.toMutableSet()
        }
    }

    private fun nextTimestamp(): Long {
        val now = clockMs()
        return monotonicClock.updateAndGet { prev -> maxOf(now, prev + 1L) }
    }

    private fun decodeCompactEmbeddingBlob(
        row: JSONObject,
        declaredCodecId: String,
    ): Pair<ByteArray, String>? {
        val b64 = row.optNullableString("embeddingB64")
        if (!b64.isNullOrBlank()) {
            val raw = Base64.getDecoder().decode(b64)
            if (raw.isEmpty()) return null
            if (EmbeddingCodec.isQuantized(raw)) {
                return raw to EmbeddingCodec.CODEC_ID_SQ8
            }
            val compacted = runCatching {
                val floats = EmbeddingCodec.decode(raw)
                if (floats.isNotEmpty()) EmbeddingCodec.encodeQuantized(floats) else null
            }.getOrNull()
            if (compacted != null) {
                return compacted to EmbeddingCodec.CODEC_ID_SQ8
            }
            return raw to declaredCodecId
        }
        val vec = row.optJSONArray("vector")
        if (vec != null && vec.length() > 0) {
            val floats = FloatArray(vec.length()) { i -> vec.getDouble(i).toFloat() }
            val compacted = runCatching { EmbeddingCodec.encodeQuantized(floats) }.getOrNull()
            return if (compacted != null) {
                compacted to EmbeddingCodec.CODEC_ID_SQ8
            } else {
                EmbeddingCodec.encode(floats) to declaredCodecId
            }
        }
        return null
    }

    private fun inferDimFromBlob(blob: ByteArray): Int =
        if (EmbeddingCodec.isQuantized(blob)) {
            (blob.size - 12).coerceAtLeast(0)
        } else {
            blob.size / Float.SIZE_BYTES
        }

    private fun parseCsvOrArrayString(raw: Any?): String = when (raw) {
        is JSONArray -> {
            val sb = StringBuilder()
            for (i in 0 until raw.length()) {
                if (i > 0) sb.append(',')
                sb.append(raw.getDouble(i).toFloat())
            }
            sb.toString()
        }
        is String -> raw
        else -> ""
    }

    private fun isSafePatchZipEntryName(name: String, isDirectory: Boolean): Boolean {
        if (name.isBlank() || '\u0000' in name) return false
        if (name.startsWith("/") || '\\' in name) return false
        if (name.length >= 2 && name[0].isLetter() && name[1] == ':') return false
        if (name.any { it.code < 32 || it.code == 127 }) return false
        val stripped = if (isDirectory && name.endsWith('/')) name.dropLast(1) else name
        if (stripped.isEmpty() || stripped.endsWith('/')) return false
        val segments = stripped.split('/')
        return segments.none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun readBoundedStreamBytes(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n.toLong()
            if (total > maxBytes) {
                throw SecurityException("Patch entry exceeds max allowed bytes ($maxBytes)")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun verifyPatchCentralDirectoryNoSymlinks(
        patchFilename: String,
        streamMonitor: PatchZipStreamMonitor,
        expectedEntryCount: Int,
    ) {
        val combined = streamMonitor.readTailWithRemaining(MAX_PATCH_CENTRAL_DIR_BYTES)
        if (combined.size < 22) {
            throw SecurityException("Patch '$patchFilename' missing ZIP EOCD (truncated or malformed)")
        }
        var eocdPos = -1
        for (i in combined.size - 22 downTo 0) {
            if (combined[i] == 0x50.toByte() &&
                combined[i + 1] == 0x4B.toByte() &&
                combined[i + 2] == 0x05.toByte() &&
                combined[i + 3] == 0x06.toByte()
            ) {
                val commentLen = (combined[i + 20].toInt() and 0xFF) or
                    ((combined[i + 21].toInt() and 0xFF) shl 8)
                if (i + 22 + commentLen == combined.size) {
                    eocdPos = i
                    break
                }
            }
        }
        if (eocdPos < 0) {
            throw SecurityException("Patch '$patchFilename' ZIP EOCD signature not found")
        }

        val eocdBuf = ByteBuffer.wrap(combined, eocdPos, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
        val diskNumber = eocdBuf.getShort(4).toInt() and 0xFFFF
        val cdDiskNumber = eocdBuf.getShort(6).toInt() and 0xFFFF
        val entriesOnDisk = eocdBuf.getShort(8).toInt() and 0xFFFF
        val totalEntries = eocdBuf.getShort(10).toInt() and 0xFFFF
        val cdSize = eocdBuf.getInt(12).toLong() and 0xFFFFFFFFL
        val cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL
        if (diskNumber == 0xFFFF || cdDiskNumber == 0xFFFF ||
            entriesOnDisk == 0xFFFF || totalEntries == 0xFFFF ||
            cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL
        ) {
            throw SecurityException("Unsupported ZIP64 or spanned archive in patch '$patchFilename'")
        }
        if (diskNumber != 0 || cdDiskNumber != 0 || entriesOnDisk != totalEntries) {
            throw SecurityException("Unsupported spanned or multi-disk archive in patch '$patchFilename'")
        }
        if (eocdPos >= 20) {
            val locSig = ByteBuffer.wrap(combined, eocdPos - 20, 4).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
            if (locSig == 0x07064B50) {
                throw SecurityException("Unsupported ZIP64 archive (locator present) in patch '$patchFilename'")
            }
        }
        if (totalEntries == 0 && expectedEntryCount == 0 && cdSize == 0L) {
            return
        }
        if (totalEntries <= 0) {
            throw SecurityException("Patch '$patchFilename' central directory is empty")
        }
        if (totalEntries > MAX_PATCH_ENTRIES) {
            throw SecurityException(
                "Patch '$patchFilename' central directory entry count exceeds limit ($totalEntries > $MAX_PATCH_ENTRIES)",
            )
        }
        if (cdSize > eocdPos.toLong()) {
            throw SecurityException("Patch '$patchFilename' central directory size exceeds bounded buffer ($cdSize)")
        }
        val cdStart = eocdPos - cdSize.toInt()
        var pos = cdStart
        var parsedEntries = 0
        while (pos < eocdPos) {
            parsedEntries++
            if (parsedEntries > MAX_PATCH_ENTRIES) {
                throw SecurityException("Patch '$patchFilename' central directory entries exceed limit ($MAX_PATCH_ENTRIES)")
            }
            if (eocdPos - pos < 46) {
                throw SecurityException("Truncated ZIP central directory header in patch '$patchFilename'")
            }
            val hdr = ByteBuffer.wrap(combined, pos, 46).slice().order(ByteOrder.LITTLE_ENDIAN)
            val sig = hdr.getInt(0)
            if (sig != 0x02014B50) {
                throw SecurityException("Invalid ZIP central directory signature in patch '$patchFilename'")
            }
            val nameLen = hdr.getShort(28).toInt() and 0xFFFF
            val extraLen = hdr.getShort(30).toInt() and 0xFFFF
            val commentLen = hdr.getShort(32).toInt() and 0xFFFF
            val externalAttr = hdr.getInt(38)
            val unixMode = (externalAttr ushr 16) and 0xFFFF

            val nextPos = pos + 46 + nameLen + extraLen + commentLen
            if (nextPos > eocdPos) {
                throw SecurityException("ZIP central directory entry extends past EOCD in patch '$patchFilename'")
            }
            val entryName = String(combined, pos + 46, nameLen, StandardCharsets.UTF_8)
            if ((unixMode and UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK_TYPE) {
                throw SecurityException("ZIP symlink entry forbidden in patch '$patchFilename': '$entryName'")
            }
            pos = nextPos
        }
        if (parsedEntries != totalEntries || parsedEntries != expectedEntryCount) {
            throw SecurityException(
                "Patch '$patchFilename' central directory entry count mismatch " +
                    "(parsed=$parsedEntries, declared=$totalEntries, stream=$expectedEntryCount)",
            )
        }
    }

    private class PatchZipStreamMonitor(
        delegate: InputStream,
    ) : FilterInputStream(delegate) {
        var compressedBytesRead: Long = 0L
            private set
        private val tailBuf = ByteArray(PATCH_CENTRAL_DIR_TAIL_WINDOW_BYTES)
        private var tailWritePos = 0
        private var tailFilled = false

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                compressedBytesRead++
                if (compressedBytesRead > MAX_PATCH_ARCHIVE_BYTES) {
                    throw SecurityException("Patch archive compressed size exceeds limit ($MAX_PATCH_ARCHIVE_BYTES B)")
                }
                appendTailByte(b.toByte())
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                compressedBytesRead += n.toLong()
                if (compressedBytesRead > MAX_PATCH_ARCHIVE_BYTES) {
                    throw SecurityException("Patch archive compressed size exceeds limit ($MAX_PATCH_ARCHIVE_BYTES B)")
                }
                appendTailBytes(b, off, n)
            }
            return n
        }

        private fun appendTailByte(v: Byte) {
            tailBuf[tailWritePos] = v
            tailWritePos = (tailWritePos + 1) % tailBuf.size
            if (tailWritePos == 0) tailFilled = true
        }

        private fun appendTailBytes(b: ByteArray, off: Int, len: Int) {
            if (len >= tailBuf.size) {
                System.arraycopy(b, off + len - tailBuf.size, tailBuf, 0, tailBuf.size)
                tailWritePos = 0
                tailFilled = true
                return
            }
            val firstPart = minOf(len, tailBuf.size - tailWritePos)
            System.arraycopy(b, off, tailBuf, tailWritePos, firstPart)
            if (len > firstPart) {
                System.arraycopy(b, off + firstPart, tailBuf, 0, len - firstPart)
                tailFilled = true
            }
            tailWritePos = (tailWritePos + len) % tailBuf.size
            if (tailWritePos == 0) tailFilled = true
        }

        fun readTailWithRemaining(maxRemainingBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            if (tailFilled) {
                out.write(tailBuf, tailWritePos, tailBuf.size - tailWritePos)
                out.write(tailBuf, 0, tailWritePos)
            } else if (tailWritePos > 0) {
                out.write(tailBuf, 0, tailWritePos)
            }
            val buf = ByteArray(8192)
            var remainingRead = 0
            while (true) {
                val n = `in`.read(buf)
                if (n < 0) break
                remainingRead += n
                compressedBytesRead += n.toLong()
                if (compressedBytesRead > MAX_PATCH_ARCHIVE_BYTES) {
                    throw SecurityException("Patch archive compressed size exceeds limit ($MAX_PATCH_ARCHIVE_BYTES B)")
                }
                if (remainingRead > maxRemainingBytes) {
                    throw SecurityException("Patch ZIP central directory exceeds max allowed bytes ($maxRemainingBytes)")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private class BoundedPatchEntryInputStream(
        private val delegate: InputStream,
        private val patchFilename: String,
        private val entryName: String,
        private val entryMaxBytes: Long,
        private val declaredCompressedSize: Long,
        private val streamMonitor: PatchZipStreamMonitor,
        private val entryCompressedStart: Long,
        initialTotalUncompressed: Long,
    ) : InputStream() {
        private var entryUncompressedBytes = 0L
        var totalUncompressedBytes = initialTotalUncompressed
            private set

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) {
                recordRead(1L)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                recordRead(n.toLong())
            }
            return n
        }

        private fun recordRead(count: Long) {
            entryUncompressedBytes += count
            totalUncompressedBytes += count
            if (entryUncompressedBytes > entryMaxBytes) {
                throw SecurityException(
                    "Patch '$patchFilename' entry '$entryName' uncompressed size exceeds limit ($entryMaxBytes B)",
                )
            }
            if (totalUncompressedBytes > MAX_PATCH_TOTAL_BYTES) {
                throw SecurityException(
                    "Patch '$patchFilename' total uncompressed size exceeds limit ($MAX_PATCH_TOTAL_BYTES B)",
                )
            }
            if (entryUncompressedBytes > PATCH_RATIO_CHECK_THRESHOLD_BYTES) {
                val entryCompressed = if (declaredCompressedSize > 0L) {
                    declaredCompressedSize
                } else {
                    (streamMonitor.compressedBytesRead - entryCompressedStart).coerceAtLeast(1L)
                }
                if (entryCompressed <= 0L ||
                    entryCompressed > Long.MAX_VALUE / MAX_PATCH_COMPRESSION_RATIO ||
                    entryUncompressedBytes > entryCompressed * MAX_PATCH_COMPRESSION_RATIO
                ) {
                    throw SecurityException(
                        "Suspected zip bomb in patch '$patchFilename' entry '$entryName' " +
                            "(uncompressed=$entryUncompressedBytes, compressed=$entryCompressed, maxRatio=${MAX_PATCH_COMPRESSION_RATIO}x)",
                    )
                }
            }
            if (totalUncompressedBytes > PATCH_RATIO_CHECK_THRESHOLD_BYTES) {
                val totalCompressed = streamMonitor.compressedBytesRead.coerceAtLeast(1L)
                if (totalCompressed > Long.MAX_VALUE / MAX_PATCH_COMPRESSION_RATIO ||
                    totalUncompressedBytes > totalCompressed * MAX_PATCH_COMPRESSION_RATIO
                ) {
                    throw SecurityException(
                        "Suspected archive-level zip bomb in patch '$patchFilename' " +
                            "(totalUncompressed=$totalUncompressedBytes, totalCompressed=$totalCompressed, maxRatio=${MAX_PATCH_COMPRESSION_RATIO}x)",
                    )
                }
            }
        }
    }

    private fun tableNameFromFilename(entryName: String): String? {
        val base = entryName.substringAfterLast('/')
        if (!base.endsWith(".ndjson", ignoreCase = true)) return null
        val stem = base.dropLast(".ndjson".length)
        if (stem in SNAPSHOT_TABLE_NAMES) return stem
        for (table in SNAPSHOT_TABLE_NAMES) {
            val prefix = "${table}_"
            if (stem.startsWith(prefix) && stem.removePrefix(prefix).all { it.isDigit() }) {
                return table
            }
        }
        return null
    }

    companion object {
        private const val SQL_CHUNK = 400
        private const val STREAM_ROW_BATCH_SIZE = 2000
        private const val STREAM_IO_BUFFER_BYTES = 256 * 1024
        private const val IN_MEMORY_SHARD_STAGE_THRESHOLD_BYTES = 256L * 1024L
        private const val SHARD_PREFETCH_CONCURRENCY = 3
        private const val SHARD_PREFETCH_BUFFER = 2
        private const val PROGRESS_EMIT_INTERVAL_NANOS = 150_000_000L
        private const val SPEED_WINDOW_NANOS = 500_000_000L
        private const val PENDING_FLUSH_BATCH = 500
        private val CORE_BROWSE_TABLES = setOf(
            "deletion_tombstones",
            "media",
            "custom_albums",
            "custom_album_media",
            "user_tags",
            "media_tag_refs",
        )
        private val CANONICAL_STREAM_TABLE_ORDER = listOf(
            "deletion_tombstones",
            "media",
            "custom_albums",
            "custom_album_media",
            "user_tags",
            "media_tag_refs",
            "face_cluster_meta",
            "face_cluster_prototypes",
            "face_cluster_tags",
            "faces",
            "embeddings",
            "video_segment_embeddings",
            "analysis_state",
            "feature_store",
            "fts",
        )
        private const val MAX_PATCH_ENTRIES = 512
        private const val MAX_PATCH_ENTRY_BYTES = 128L * 1024L * 1024L
        private const val MAX_PATCH_MANIFEST_BYTES = 4L * 1024L * 1024L
        private const val MAX_PATCH_TOTAL_BYTES = 512L * 1024L * 1024L
        private const val MAX_PATCH_ARCHIVE_BYTES = 512L * 1024L * 1024L
        private const val MAX_PATCH_COMPRESSION_RATIO = 50L
        private const val PATCH_RATIO_CHECK_THRESHOLD_BYTES = 1024L * 1024L
        private const val PATCH_CENTRAL_DIR_TAIL_WINDOW_BYTES = 8192
        private const val MAX_PATCH_CENTRAL_DIR_BYTES = 8 * 1024 * 1024
        private const val PATCH_SKIP_BUFFER_SIZE = 16 * 1024
        private const val UNIX_FILE_TYPE_MASK = 0xF000
        private const val UNIX_SYMLINK_TYPE = 0xA000

        private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "mkv", "avi", "webm", "m4v", "3gp")

        private val AI_ONLY_TABLES = setOf(
            "faces",
            "embeddings",
            "video_segment_embeddings",
            "analysis_state",
            "feature_store",
            "face_cluster_meta",
            "face_cluster_prototypes",
            "face_cluster_tags",
        )

        private val SNAPSHOT_TABLE_NAMES = setOf(
            "media",
            "faces",
            "embeddings",
            "video_segment_embeddings",
            "fts",
            "analysis_state",
            "feature_store",
            "face_cluster_meta",
            "face_cluster_prototypes",
            "face_cluster_tags",
            "custom_albums",
            "custom_album_media",
            "user_tags",
            "media_tag_refs",
            "deletion_tombstones",
        )

        fun normalizeSyncTier(raw: String?): String = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "PC_HIGH" -> "PC_HIGH"
            "MOBILE_FALLBACK" -> "MOBILE_FALLBACK"
            else -> "LOCAL"
        }

        fun tierRank(tier: String?): Int = when (tier?.trim()?.uppercase(Locale.ROOT)) {
            "PC_HIGH" -> 2
            "MOBILE_FALLBACK" -> 1
            else -> 0
        }

        private fun isVideoExtension(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase(Locale.ROOT) in VIDEO_EXTENSIONS

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

        private fun ByteArray.toHexLower(): String {
            val hex = "0123456789abcdef"
            val sb = StringBuilder(size * 2)
            for (b in this) {
                val v = b.toInt() and 0xFF
                sb.append(hex[v ushr 4])
                sb.append(hex[v and 0x0F])
            }
            return sb.toString()
        }

        private fun JSONObject.optNullableString(key: String): String? {
            if (!has(key) || isNull(key)) return null
            val v = optString(key, "").trim()
            return v.ifEmpty { null }
        }

        private fun JSONObject.optNullableDouble(key: String): Double? {
            if (!has(key) || isNull(key)) return null
            val v = optDouble(key, Double.NaN)
            return if (v.isFinite()) v else null
        }
    }
}
