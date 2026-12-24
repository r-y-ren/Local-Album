package com.renyxin.localalbum.core.storage

import android.os.StatFs
import com.renyxin.localalbum.data.db.dao.RemoteCacheAccessUpdate
import com.renyxin.localalbum.data.db.dao.RemoteCacheDao
import com.renyxin.localalbum.data.db.dao.ThumbnailCacheDao
import com.renyxin.localalbum.data.db.entity.RemoteCacheEntryEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Bridge allowing [RemoteCacheManager] to coordinate budget & eviction with Way 3 Media3 `SimpleCache`. */
interface VideoCacheBridge {
    fun usedBytes(): Long
    fun updateBudget(maxBytes: Long)
    fun evictLibrary(libraryId: String)
    fun evictAll()
    fun removeResources(extPaths: Collection<String>)
}

data class RemoteCacheUsageSnapshot(
    val way1ThumbBytes: Long = 0L,
    val way2OriginalBytes: Long = 0L,
    val way3VideoBytes: Long = 0L,
    val way1EntryCount: Int = 0,
    val way2EntryCount: Int = 0,
    val budget: RemoteCacheBudgetSnapshot = RemoteCacheBudgetPolicy.compute(
        userMaxBytes = RemoteCacheBudgetPolicy.DEFAULT_MAX_BYTES,
        userThumbCapBytes = RemoteCacheBudgetPolicy.DEFAULT_THUMB_CAP_BYTES,
        ratios = RemoteCacheRatios.DEFAULT,
        currentCacheUsedBytes = 0L,
        totalStorageBytes = 0L,
        availableStorageBytes = 0L,
    ),
    val availableStorageBytes: Long = 0L,
    val totalStorageBytes: Long = 0L,
) {
    val totalUsedBytes: Long
        get() = way1ThumbBytes + way2OriginalBytes + way3VideoBytes
}

/**
 * Computer-architecture inspired persistent L2 cache under `filesDir/remote_cache/`:
 * - Way 1 (`thumbs/<ab>/<sha256>.webp`): remote `grid`/`preview`/`faces` & `.localalbum/` assets.
 * - Way 2 (`originals/<ab>/<sha256>.<ext>`): remote originals shared across Viewer/Telephoto/Share/OCR.
 * - Way 3 (`video/`): isolated Media3 `SimpleCache` managed via [VideoCacheBridge].
 *
 * Features: pure-memory fast lookup index (0 SQLite on hit), debounced metadata flush,
 * scan-resistant S3-FIFO/SLRU eviction, ref-counted single-flight downloads, and 0-RTT lazy coherence.
 */
class RemoteCacheManager(
    val rootDir: File,
    private val dao: RemoteCacheDao,
    private val backendRegistry: StorageBackendRegistry,
    private val prefsStore: ExternalVolumePreferencesStore,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val storageStatsProvider: (File) -> Pair<Long, Long> = ::defaultStatFsBytes,
    videoCacheBridge: VideoCacheBridge? = null,
    private val recentTouchProtectionMs: Long = DEFAULT_RECENT_TOUCH_PROTECTION_MS,
    private val promotionCooldownMs: Long = DEFAULT_PROMOTION_COOLDOWN_MS,
    private val originalRevalidateTtlMs: Long = DEFAULT_ORIGINAL_REVALIDATE_TTL_MS,
    private val thumbRevalidateTtlMs: Long = DEFAULT_THUMB_REVALIDATE_TTL_MS,
    private val flushDebounceMs: Long = DEFAULT_FLUSH_DEBOUNCE_MS,
    private val waitForInitialize: Boolean = false,
) {
    private data class IndexEntry(
        val cacheKey: String,
        val extPath: String,
        val libraryId: String,
        val way: String,
        val sizeClass: String,
        val relFilePath: String,
        val byteSize: Long,
        @Volatile var remoteSize: Long,
        @Volatile var remoteModifiedAtMs: Long,
        @Volatile var queueTier: Int,
        @Volatile var hitCount: Int,
        val createdAtMs: Long,
        @Volatile var lastAccessAtMs: Long,
        @Volatile var lastValidatedAtMs: Long,
    ) {
        fun toEntity(): RemoteCacheEntryEntity = RemoteCacheEntryEntity(
            cacheKey = cacheKey,
            extPath = extPath,
            libraryId = libraryId,
            way = way,
            sizeClass = sizeClass,
            relFilePath = relFilePath,
            byteSize = byteSize,
            remoteSize = remoteSize,
            remoteModifiedAtMs = remoteModifiedAtMs,
            queueTier = queueTier,
            hitCount = hitCount,
            createdAtMs = createdAtMs,
            lastAccessAtMs = lastAccessAtMs,
            lastValidatedAtMs = lastValidatedAtMs,
            state = RemoteCacheEntryEntity.STATE_READY,
        )
    }

    private class InFlightDownload(
        val deferred: Deferred<File?>,
        val job: Job,
        val waiters: AtomicInteger = AtomicInteger(0),
    )

    val thumbsDir: File = File(rootDir, SUBDIR_THUMBS)
    val originalsDir: File = File(rootDir, SUBDIR_ORIGINALS)
    val videoDir: File = File(rootDir, SUBDIR_VIDEO)

    @Volatile
    private var videoCacheBridge: VideoCacheBridge? = videoCacheBridge

    @Volatile
    private var thumbPackBridge: ThumbPackBridge? = null

    private val initStarted = AtomicBoolean(false)
    private val initCompleted = CompletableDeferred<Unit>()

    suspend fun awaitInitialized() {
        if (waitForInitialize && !initCompleted.isCompleted) {
            initCompleted.await()
        }
    }
    private val index = ConcurrentHashMap<String, IndexEntry>()
    private val pendingUpserts = ConcurrentHashMap<String, RemoteCacheEntryEntity>()
    private val dirtyKeys = ConcurrentHashMap.newKeySet<String>()
    private val revalidatingKeys = ConcurrentHashMap.newKeySet<String>()
    private val inFlightOriginals = ConcurrentHashMap<String, InFlightDownload>()
    private val evictionMutex = Mutex()
    private val flushMutex = Mutex()
    private val flushJobLock = Any()
    private var scheduledFlushJob: Job? = null
    private val totalThumbBytes = AtomicLong(0L)
    private val totalOriginalBytes = AtomicLong(0L)
    private val totalThumbCount = AtomicInteger(0)
    private val totalOriginalCount = AtomicInteger(0)
    private val commitsSinceBudgetRefresh = AtomicInteger(0)
    @Volatile
    private var cachedBudget: RemoteCacheBudgetSnapshot? = null
    @Volatile
    private var lastBudgetRefreshAtMs: Long = 0L
    @Volatile
    private var lastUsagePublishAtMs: Long = 0L
    @Volatile
    private var lastTotalStorageBytes: Long = 0L
    @Volatile
    private var lastAvailableStorageBytes: Long = 0L

    private val _usage = MutableStateFlow(RemoteCacheUsageSnapshot())
    val usage: StateFlow<RemoteCacheUsageSnapshot> = _usage.asStateFlow()

    fun attachVideoCacheBridge(bridge: VideoCacheBridge) {
        videoCacheBridge = bridge
        val budget = computeCurrentBudget()
        bridge.updateBudget(budget.way3VideoBytes)
        publishUsageSnapshot(budget)
    }

    fun attachThumbPackBridge(bridge: ThumbPackBridge) {
        thumbPackBridge = bridge
        publishUsageSnapshot(computeCurrentBudget())
    }

    fun notifyExternalWayChanged() {
        val budget = computeCurrentBudget()
        publishUsageSnapshot(budget)
    }

    fun observeUsage(): StateFlow<RemoteCacheUsageSnapshot> = usage

    fun wayUsedBytes(way: RemoteCacheWay): Long = when (way) {
        RemoteCacheWay.THUMBS ->
            totalThumbBytes.get().coerceAtLeast(0L) + (thumbPackBridge?.usedBytes()?.coerceAtLeast(0L) ?: 0L)
        RemoteCacheWay.ORIGINALS -> totalOriginalBytes.get().coerceAtLeast(0L)
        RemoteCacheWay.VIDEO -> videoCacheBridge?.usedBytes()?.coerceAtLeast(0L) ?: 0L
    }

    fun wayEntryCount(way: RemoteCacheWay): Int = when (way) {
        RemoteCacheWay.THUMBS ->
            totalThumbCount.get().coerceAtLeast(0) + (thumbPackBridge?.entryCount()?.coerceAtLeast(0) ?: 0)
        RemoteCacheWay.ORIGINALS -> totalOriginalCount.get().coerceAtLeast(0)
        RemoteCacheWay.VIDEO -> 0
    }

    /**
     * Hydrates the in-memory index from Room once and reconciles `thumbs/` and `originals/`
     * against disk (purging `.tmp_*` / untracked files and missing-file DB rows).
     * Never touches `video/`, which is owned exclusively by Media3 `SimpleCache`.
     */
    suspend fun initializeAndReconcile() = withContext(Dispatchers.IO) {
        if (!initStarted.compareAndSet(false, true)) {
            initCompleted.await()
            return@withContext
        }
        try {
            thumbsDir.mkdirs()
            originalsDir.mkdirs()
            videoDir.mkdirs()

            val readyRows = runCatching { dao.getAllReady() }.getOrDefault(emptyList())
            val trackedRelThumbs = HashSet<String>()
            val trackedRelOriginals = HashSet<String>()
            val staleDbKeys = ArrayList<String>()

            index.clear()
            totalThumbBytes.set(0L)
            totalOriginalBytes.set(0L)
            totalThumbCount.set(0)
            totalOriginalCount.set(0)

            for (row in readyRows) {
                val file = fileFor(row.way, row.relFilePath)
                if (!file.isFile || file.length() != row.byteSize || row.byteSize < 0L) {
                    staleDbKeys += row.cacheKey
                    continue
                }
                val entry = IndexEntry(
                    cacheKey = row.cacheKey,
                    extPath = row.extPath,
                    libraryId = row.libraryId,
                    way = row.way,
                    sizeClass = row.sizeClass,
                    relFilePath = row.relFilePath,
                    byteSize = row.byteSize,
                    remoteSize = row.remoteSize,
                    remoteModifiedAtMs = row.remoteModifiedAtMs,
                    queueTier = row.queueTier,
                    hitCount = row.hitCount,
                    createdAtMs = row.createdAtMs,
                    lastAccessAtMs = row.lastAccessAtMs,
                    lastValidatedAtMs = row.lastValidatedAtMs,
                )
                index[row.cacheKey] = entry
                adjustCounters(entry.way, deltaBytes = entry.byteSize, deltaCount = 1)
                when (row.way) {
                    RemoteCacheEntryEntity.WAY_THUMBS -> trackedRelThumbs += normalizeRel(row.relFilePath)
                    RemoteCacheEntryEntity.WAY_ORIGINALS -> trackedRelOriginals += normalizeRel(row.relFilePath)
                }
            }

            if (staleDbKeys.isNotEmpty()) {
                staleDbKeys.chunked(SQL_CHUNK_SIZE).forEach { chunk ->
                    runCatching { dao.deleteByKeys(chunk) }
                }
            }

            sweepUntrackedFiles(thumbsDir, trackedRelThumbs)
            sweepUntrackedFiles(originalsDir, trackedRelOriginals)

            applyBudgetAndTrim()
        } finally {
            if (!initCompleted.isCompleted) {
                initCompleted.complete(Unit)
            }
        }
    }

    /**
     * One-time idempotent cleanup of legacy volatile `cacheDir/ext_share/` and `ext://` entries
     * from `thumbnail_cache_entries` / `cacheDir/thumbnails/`, leaving local thumbnails untouched.
     */
    suspend fun cleanupLegacyCacheDirOnce(
        cacheDir: File,
        thumbnailCacheDao: ThumbnailCacheDao,
    ) = withContext(Dispatchers.IO) {
        val marker = File(rootDir, LEGACY_CLEANUP_MARKER)
        if (marker.isFile) return@withContext
        rootDir.mkdirs()
        runCatching {
            val legacyShareDir = File(cacheDir, ExternalShareCache.CACHE_SUBDIR)
            if (legacyShareDir.exists()) {
                legacyShareDir.deleteRecursively()
            }
        }
        runCatching {
            val legacyThumbPaths = thumbnailCacheDao.getPathsForExternalEntries()
            legacyThumbPaths.forEach { path ->
                runCatching { File(path).delete() }
            }
            thumbnailCacheDao.deleteExternalEntries()
        }
        runCatching { marker.writeText("done") }
    }

    fun getCachedThumb(
        extPath: String,
        sizeClass: String,
        faceKey: String? = null,
    ): File? {
        val key = thumbCacheKey(extPath, sizeClass, faceKey)
        return getCachedByKey(key, interactive = false, ttlMs = thumbRevalidateTtlMs)
    }

    fun getCachedOriginal(
        extPath: String,
        interactive: Boolean = false,
    ): File? {
        val key = originalCacheKey(extPath)
        return getCachedByKey(key, interactive = interactive, ttlMs = originalRevalidateTtlMs)
    }

    /** Non-touching existence check for background prewarming (never bumps hitCount or promotes tier). */
    fun hasCachedThumb(
        extPath: String,
        sizeClass: String,
        faceKey: String? = null,
    ): Boolean {
        if (!initCompleted.isCompleted) return false
        val entry = index[thumbCacheKey(extPath, sizeClass, faceKey)] ?: return false
        val file = fileFor(entry.way, entry.relFilePath)
        return file.isFile && file.length() == entry.byteSize
    }

    /** Non-touching existence check for background prewarming (never bumps hitCount or promotes tier). */
    fun hasCachedOriginal(extPath: String): Boolean {
        if (!initCompleted.isCompleted) return false
        val entry = index[originalCacheKey(extPath)] ?: return false
        val file = fileFor(entry.way, entry.relFilePath)
        return file.isFile && file.length() == entry.byteSize
    }

    /** Returns the effective three-way cache budget after initializing the index. */
    suspend fun currentBudgetSnapshot(): RemoteCacheBudgetSnapshot {
        initCompleted.await()
        return computeCurrentBudget()
    }

    private fun getCachedByKey(
        cacheKey: String,
        interactive: Boolean,
        ttlMs: Long,
    ): File? {
        if (!initCompleted.isCompleted) return null
        val entry = index[cacheKey] ?: return null
        val file = fileFor(entry.way, entry.relFilePath)
        val fileLen = if (file.isFile) file.length() else -1L
        if (fileLen <= 0L || (fileLen != entry.byteSize && index[cacheKey] === entry)) {
            if (index[cacheKey] === entry) {
                scope.launch(Dispatchers.IO) {
                    if (index[cacheKey] === entry) {
                        val recheck = fileFor(entry.way, entry.relFilePath)
                        if (!recheck.isFile || recheck.length() != entry.byteSize) {
                            removeEntriesByKeys(listOf(cacheKey))
                        }
                    }
                }
            }
            return null
        }

        val now = clockMs()
        val prevAccess = entry.lastAccessAtMs
        val newHitCount = entry.hitCount + 1
        var promoted = entry.queueTier
        if (promoted == RemoteCacheEntryEntity.TIER_PROBATION) {
            if (interactive || (now - prevAccess) >= promotionCooldownMs) {
                promoted = RemoteCacheEntryEntity.TIER_PROTECTED
            }
        }
        entry.hitCount = newHitCount
        entry.lastAccessAtMs = now
        entry.queueTier = promoted
        markDirtyAndMaybeFlush(cacheKey)

        if ((now - entry.lastValidatedAtMs) > ttlMs) {
            scheduleBackgroundRevalidation(entry)
        }
        return file
    }

    suspend fun putThumbBytes(
        extPath: String,
        sizeClass: String,
        bytes: ByteArray,
        faceKey: String? = null,
        remoteSize: Long = -1L,
        remoteModifiedAtMs: Long = -1L,
    ): File? = withContext(Dispatchers.IO) {
        if (bytes.isEmpty()) return@withContext null
        initCompleted.await()
        val parts = MediaLocator.parseExternalPath(extPath) ?: return@withContext null
        val key = thumbCacheKey(extPath, sizeClass, faceKey)
        val relFilePath = shardPath(key, "webp")
        val target = fileFor(RemoteCacheEntryEntity.WAY_THUMBS, relFilePath)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".tmp_${key}_${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
            }
            commitEntryFile(
                tmpFile = tmp,
                targetFile = target,
                cacheKey = key,
                extPath = extPath,
                libraryId = parts.libraryId,
                way = RemoteCacheEntryEntity.WAY_THUMBS,
                sizeClass = sizeClass,
                relFilePath = relFilePath,
                remoteSize = remoteSize,
                remoteModifiedAtMs = remoteModifiedAtMs,
                interactive = false,
            )
        } catch (t: Throwable) {
            tmp.delete()
            null
        }
    }

    suspend fun putThumbFile(
        extPath: String,
        sizeClass: String,
        sourceFile: File,
        faceKey: String? = null,
        moveIfPossible: Boolean = true,
        remoteSize: Long = -1L,
        remoteModifiedAtMs: Long = -1L,
    ): File? = withContext(Dispatchers.IO) {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) return@withContext null
        initCompleted.await()
        val parts = MediaLocator.parseExternalPath(extPath) ?: return@withContext null
        val key = thumbCacheKey(extPath, sizeClass, faceKey)
        val relFilePath = shardPath(key, "webp")
        val target = fileFor(RemoteCacheEntryEntity.WAY_THUMBS, relFilePath)
        target.parentFile?.mkdirs()
        val staged = if (moveIfPossible && sourceFile.parentFile == target.parentFile) {
            sourceFile
        } else {
            val tmp = File(target.parentFile, ".tmp_${key}_${UUID.randomUUID()}")
            runCatching {
                sourceFile.copyTo(tmp, overwrite = true)
                if (moveIfPossible) sourceFile.delete()
                tmp
            }.getOrElse {
                tmp.delete()
                return@withContext null
            }
        }
        commitEntryFile(
            tmpFile = staged,
            targetFile = target,
            cacheKey = key,
            extPath = extPath,
            libraryId = parts.libraryId,
            way = RemoteCacheEntryEntity.WAY_THUMBS,
            sizeClass = sizeClass,
            relFilePath = relFilePath,
            remoteSize = remoteSize,
            remoteModifiedAtMs = remoteModifiedAtMs,
            interactive = false,
        )
    }

    /**
     * Promotes an already-downloaded image original temp file into Way 2 if it fits within
     * [RemoteCacheBudgetPolicy.backgroundPromoteOriginalCap]. Returns the cached file or `null`.
     */
    suspend fun promoteOriginalFile(
        extPath: String,
        sourceFile: File,
        remoteSize: Long = -1L,
        remoteModifiedAtMs: Long = -1L,
        respectWatermark: Boolean = true,
    ): File? = withContext(Dispatchers.IO) {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) return@withContext null
        initCompleted.await()
        val budget = cachedBudget ?: computeCurrentBudget().also {
            cachedBudget = it
            lastBudgetRefreshAtMs = clockMs()
        }
        val way2Watermark = (budget.way2OriginalBytes * PROMOTE_WATERMARK).toLong()
        if (respectWatermark && wayUsedBytes(RemoteCacheWay.ORIGINALS) >= way2Watermark) {
            return@withContext null
        }
        val maxPromote = RemoteCacheBudgetPolicy.backgroundPromoteOriginalCap(budget.way2OriginalBytes)
        if (maxPromote <= 0L || sourceFile.length() > maxPromote) return@withContext null

        val parts = MediaLocator.parseExternalPath(extPath) ?: return@withContext null
        val key = originalCacheKey(extPath)
        if (index.containsKey(key)) return@withContext getCachedOriginal(extPath, interactive = false)

        val ext = sanitizeExtension(parts.relativePath)
        val relFilePath = shardPath(key, ext)
        val target = fileFor(RemoteCacheEntryEntity.WAY_ORIGINALS, relFilePath)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".tmp_${key}_${UUID.randomUUID()}")
        try {
            sourceFile.copyTo(tmp, overwrite = true)
            commitEntryFile(
                tmpFile = tmp,
                targetFile = target,
                cacheKey = key,
                extPath = extPath,
                libraryId = parts.libraryId,
                way = RemoteCacheEntryEntity.WAY_ORIGINALS,
                sizeClass = MediaCoilModel.SIZE_ORIGINAL,
                relFilePath = relFilePath,
                remoteSize = remoteSize.takeIf { it >= 0L } ?: tmp.length(),
                remoteModifiedAtMs = remoteModifiedAtMs,
                interactive = false,
            )
        } catch (_: Throwable) {
            tmp.delete()
            null
        }
    }

    suspend fun getOrFetchOriginal(
        extPath: String,
        interactive: Boolean = true,
        priority: SmbIoPriority = if (interactive) SmbIoPriority.INTERACTIVE else SmbIoPriority.PREFETCH,
    ): File? = try {
        getOrFetchOriginalOrThrow(extPath, interactive = interactive, priority = priority)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        null
    }

    /**
     * Single-flight, ref-counted original fetch into Way 2 (`originals/`).
     * Throws [RemoteMediaOfflineUncachedException] when offline and not cached.
     */
    suspend fun getOrFetchOriginalOrThrow(
        extPath: String,
        interactive: Boolean = true,
        priority: SmbIoPriority = if (interactive) SmbIoPriority.INTERACTIVE else SmbIoPriority.PREFETCH,
    ): File {
        initCompleted.await()
        getCachedOriginal(extPath, interactive = interactive)?.let { return it }

        val parts = MediaLocator.parseExternalPath(extPath)
            ?: throw IOException("Invalid external path: $extPath")
        val backend = backendRegistry.getBackend(parts.libraryId)
            ?: throw RemoteMediaOfflineUncachedException(
                extPath = extPath,
                libraryId = parts.libraryId,
                sizeClass = MediaCoilModel.SIZE_ORIGINAL,
            )

        val key = originalCacheKey(extPath)
        val inFlight = getOrCreateInFlightOriginal(key, extPath, parts, backend, interactive, priority)
        inFlight.waiters.incrementAndGet()
        var released = false
        return try {
            val result = inFlight.deferred.await()
            result ?: throw IOException("Failed to fetch remote original: $extPath")
        } catch (c: CancellationException) {
            released = true
            val remaining = inFlight.waiters.decrementAndGet()
            if (remaining <= 0 && !inFlight.deferred.isCompleted) {
                inFlightOriginals.remove(key, inFlight)
                inFlight.job.cancel(c)
            }
            throw c
        } finally {
            if (!released) {
                inFlight.waiters.decrementAndGet()
            }
        }
    }

    private fun getOrCreateInFlightOriginal(
        key: String,
        extPath: String,
        parts: MediaLocator.ExternalPathParts,
        backend: StorageBackend,
        interactive: Boolean,
        priority: SmbIoPriority,
    ): InFlightDownload {
        inFlightOriginals[key]?.let { existing ->
            if (!existing.job.isCancelled && !existing.deferred.isCompleted) {
                return existing
            }
        }
        val holder = CompletableDeferred<File?>()
        val createdRef = AtomicReference<InFlightDownload?>(null)
        val job = scope.launch(Dispatchers.IO + SmbPriorityContext(priority), start = CoroutineStart.LAZY) {
            val ext = sanitizeExtension(parts.relativePath)
            val relFilePath = shardPath(key, ext)
            val target = fileFor(RemoteCacheEntryEntity.WAY_ORIGINALS, relFilePath)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".tmp_${key}_${UUID.randomUUID()}")
            try {
                val remoteStat = runCatching { backend.stat(parts.relativePath) }.getOrNull()
                if (remoteStat?.isDirectory == true) {
                    throw IOException("Remote path is a directory: $extPath")
                }
                backend.openInputStream(parts.relativePath).use { input ->
                    streamToTempFile(input, tmp)
                }
                val actualSize = tmp.length()
                if (remoteStat != null && remoteStat.byteSize > 0L && actualSize != remoteStat.byteSize) {
                    throw IOException(
                        "Truncated remote original transfer: expected=${remoteStat.byteSize} actual=$actualSize for $extPath",
                    )
                }
                val budget = computeCurrentBudget().also {
                    cachedBudget = it
                    lastBudgetRefreshAtMs = clockMs()
                }
                val admissionCap = RemoteCacheBudgetPolicy.interactiveOriginalAdmissionCap(budget.way2OriginalBytes)
                val committed = if (admissionCap > 0L && actualSize <= admissionCap) {
                    commitEntryFile(
                        tmpFile = tmp,
                        targetFile = target,
                        cacheKey = key,
                        extPath = extPath,
                        libraryId = parts.libraryId,
                        way = RemoteCacheEntryEntity.WAY_ORIGINALS,
                        sizeClass = MediaCoilModel.SIZE_ORIGINAL,
                        relFilePath = relFilePath,
                        remoteSize = remoteStat?.byteSize ?: actualSize,
                        remoteModifiedAtMs = remoteStat?.modifiedAtMs ?: -1L,
                        interactive = interactive,
                    )
                } else {
                    // Oversized file: keep in a transient `.oversize_*` file cleaned on next sweep
                    // rather than failing to display or evicting half of Way 2.
                    val oversizeName = if (ext.isNotEmpty()) ".oversize_$key.$ext" else ".oversize_$key"
                    val oversizeFile = File(originalsDir, oversizeName)
                    originalsDir.mkdirs()
                    moveReplacing(tmp, oversizeFile)
                    if (oversizeFile.isFile) oversizeFile else null
                }
                holder.complete(committed)
            } catch (c: CancellationException) {
                tmp.delete()
                holder.cancel(c)
                throw c
            } catch (t: Throwable) {
                tmp.delete()
                holder.completeExceptionally(t)
            } finally {
                val created = createdRef.get()
                if (created != null) {
                    inFlightOriginals.remove(key, created)
                }
            }
        }
        val created = InFlightDownload(deferred = holder, job = job)
        createdRef.set(created)
        val raced = inFlightOriginals.putIfAbsent(key, created)
        return if (raced != null && !raced.job.isCancelled && !raced.deferred.isCompleted) {
            job.cancel()
            raced
        } else {
            inFlightOriginals[key] = created
            job.start()
            created
        }
    }

    suspend fun invalidatePaths(extPaths: Collection<String>) = withContext(Dispatchers.IO) {
        if (extPaths.isEmpty()) return@withContext
        val pathSet = extPaths.toHashSet()
        val keys = index.values.filter { it.extPath in pathSet }.map { it.cacheKey }
        if (keys.isNotEmpty()) {
            removeEntriesByKeys(keys)
        }
        videoCacheBridge?.removeResources(pathSet)
    }

    suspend fun evictLibrary(libraryId: String) = withContext(Dispatchers.IO) {
        val keys = index.values.filter { it.libraryId == libraryId }.map { it.cacheKey }
        if (keys.isNotEmpty()) {
            removeEntriesByKeys(keys)
        }
        thumbPackBridge?.evictLibrary(libraryId)
        videoCacheBridge?.evictLibrary(libraryId)
        publishUsageSnapshot(computeCurrentBudget())
    }

    suspend fun evictWay(way: RemoteCacheWay) = withContext(Dispatchers.IO) {
        if (way == RemoteCacheWay.VIDEO) {
            videoCacheBridge?.evictAll()
            publishUsageSnapshot(computeCurrentBudget())
            return@withContext
        }
        val entityWay = way.toEntityWay()
        val keys = index.values.filter { it.way == entityWay }.map { it.cacheKey }
        if (keys.isNotEmpty()) {
            removeEntriesByKeys(keys)
        }
        if (way == RemoteCacheWay.THUMBS) {
            thumbPackBridge?.evictAll()
        }
        publishUsageSnapshot(computeCurrentBudget())
    }

    suspend fun evictAll() = withContext(Dispatchers.IO) {
        val keys = index.keys.toList()
        if (keys.isNotEmpty()) {
            removeEntriesByKeys(keys)
        }
        thumbPackBridge?.evictAll()
        videoCacheBridge?.evictAll()
        publishUsageSnapshot(computeCurrentBudget())
    }

    /**
     * Recomputes budget from current prefs + `StatFs` and trims in strict priority order:
     * Way 3 (`VIDEO`) -> Way 2 (`ORIGINALS`) -> Way 1 (`THUMBS`).
     *
     * When [onUserBudgetChanged] is true and current total usage already exceeds the newly
     * shrunk effective budget, immediately clears all Way 3 (`VIDEO`) and Way 2 (`ORIGINALS`)
     * entries to honor the smaller limit without waiting for recent-touch expiry, while only
     * trimming Way 1 (`THUMBS`) if Way 1 itself exceeds its new ceiling.
     */
    suspend fun applyBudgetAndTrim(onUserBudgetChanged: Boolean = false): RemoteCacheUsageSnapshot = withContext(Dispatchers.IO) {
        evictionMutex.withLock {
            val budget = computeCurrentBudget()
            val totalUsed = wayUsedBytes(RemoteCacheWay.VIDEO) +
                wayUsedBytes(RemoteCacheWay.ORIGINALS) +
                wayUsedBytes(RemoteCacheWay.THUMBS)
            val userShrankOverUsed = onUserBudgetChanged && totalUsed > budget.effectiveTotalBytes

            if (userShrankOverUsed) {
                videoCacheBridge?.evictAll()
                val originalKeys = index.values
                    .filter { it.way == RemoteCacheEntryEntity.WAY_ORIGINALS }
                    .map { it.cacheKey }
                if (originalKeys.isNotEmpty()) {
                    removeEntriesByKeys(originalKeys)
                }
                videoCacheBridge?.updateBudget(budget.way3VideoBytes)
                val looseBudget = (budget.way1ThumbBytes - (thumbPackBridge?.usedBytes() ?: 0L)).coerceAtLeast(0L)
                trimWayLocked(
                    way = RemoteCacheEntryEntity.WAY_THUMBS,
                    budgetBytes = looseBudget,
                    ignoreRecentTouch = true,
                )
                val remainingForPacks = (budget.way1ThumbBytes - totalThumbBytes.get().coerceAtLeast(0L)).coerceAtLeast(0L)
                if ((thumbPackBridge?.usedBytes() ?: 0L) > remainingForPacks) {
                    thumbPackBridge?.trimToBudget(remainingForPacks)
                }
            } else {
                val emergency = onUserBudgetChanged || (budget.isDiskClamped && totalUsed > budget.effectiveTotalBytes)
                // 1. Way 3 (VIDEO) trims first
                videoCacheBridge?.updateBudget(budget.way3VideoBytes)
                // 2. Way 2 (ORIGINALS)
                trimWayLocked(
                    way = RemoteCacheEntryEntity.WAY_ORIGINALS,
                    budgetBytes = budget.way2OriginalBytes,
                    ignoreRecentTouch = emergency,
                )
                // 3. Way 1 (THUMBS: trim loose thumbs first, then oldest grid .tpack segments)
                val looseBudget = (budget.way1ThumbBytes - (thumbPackBridge?.usedBytes() ?: 0L)).coerceAtLeast(0L)
                trimWayLocked(
                    way = RemoteCacheEntryEntity.WAY_THUMBS,
                    budgetBytes = looseBudget,
                    ignoreRecentTouch = emergency,
                )
                val remainingForPacks = (budget.way1ThumbBytes - totalThumbBytes.get().coerceAtLeast(0L)).coerceAtLeast(0L)
                if ((thumbPackBridge?.usedBytes() ?: 0L) > remainingForPacks) {
                    thumbPackBridge?.trimToBudget(remainingForPacks)
                }
            }
            val refreshedBudget = computeCurrentBudget()
            publishUsageSnapshot(refreshedBudget)
        }
    }

    private suspend fun commitEntryFile(
        tmpFile: File,
        targetFile: File,
        cacheKey: String,
        extPath: String,
        libraryId: String,
        way: String,
        sizeClass: String,
        relFilePath: String,
        remoteSize: Long,
        remoteModifiedAtMs: Long,
        interactive: Boolean,
    ): File? {
        if (!moveReplacing(tmpFile, targetFile) || !targetFile.isFile) {
            tmpFile.delete()
            return null
        }
        val now = clockMs()
        val byteSize = targetFile.length()
        val prev = index[cacheKey]
        val entry = IndexEntry(
            cacheKey = cacheKey,
            extPath = extPath,
            libraryId = libraryId,
            way = way,
            sizeClass = sizeClass,
            relFilePath = relFilePath,
            byteSize = byteSize,
            remoteSize = remoteSize,
            remoteModifiedAtMs = remoteModifiedAtMs,
            queueTier = if (interactive) RemoteCacheEntryEntity.TIER_PROTECTED else RemoteCacheEntryEntity.TIER_PROBATION,
            hitCount = if (interactive) 1 else 0,
            createdAtMs = prev?.createdAtMs ?: now,
            lastAccessAtMs = now,
            lastValidatedAtMs = now,
        )
        if (prev != null) {
            adjustCounters(prev.way, deltaBytes = -prev.byteSize, deltaCount = -1)
            if (prev.relFilePath != entry.relFilePath) {
                runCatching { fileFor(prev.way, prev.relFilePath).delete() }
            }
        }
        index[cacheKey] = entry
        adjustCounters(entry.way, deltaBytes = entry.byteSize, deltaCount = 1)
        dirtyKeys.remove(cacheKey)
        pendingUpserts[cacheKey] = entry.toEntity()
        scheduleMetadataOrUpsertFlush()
        val refreshCount = commitsSinceBudgetRefresh.incrementAndGet()
        val existingBudget = cachedBudget
        val budgetStale = existingBudget == null ||
            refreshCount >= BUDGET_REFRESH_COMMIT_INTERVAL ||
            (now - lastBudgetRefreshAtMs) >= BUDGET_REFRESH_INTERVAL_MS
        val snapshotBudget = if (budgetStale) {
            computeCurrentBudget().also {
                cachedBudget = it
                lastBudgetRefreshAtMs = now
                commitsSinceBudgetRefresh.set(0)
            }
        } else {
            existingBudget
        }
        val wayCeiling = when (entry.way) {
            RemoteCacheEntryEntity.WAY_THUMBS -> snapshotBudget.way1ThumbBytes
            RemoteCacheEntryEntity.WAY_ORIGINALS -> snapshotBudget.way2OriginalBytes
            else -> snapshotBudget.effectiveTotalBytes
        }
        val wayUsed = if (entry.way == RemoteCacheEntryEntity.WAY_THUMBS) {
            wayUsedBytes(RemoteCacheWay.THUMBS)
        } else {
            totalOriginalBytes.get()
        }
        val totalUsed = wayUsedBytes(RemoteCacheWay.THUMBS) + totalOriginalBytes.get() + wayUsedBytes(RemoteCacheWay.VIDEO)
        if (snapshotBudget.isDiskClamped || wayUsed > wayCeiling || totalUsed > snapshotBudget.effectiveTotalBytes) {
            applyBudgetAndTrim()
        } else if (budgetStale || (now - lastUsagePublishAtMs) >= USAGE_PUBLISH_DEBOUNCE_MS) {
            publishUsageSnapshot(snapshotBudget)
        }
        return if (index.containsKey(cacheKey) && targetFile.isFile) targetFile else null
    }

    private suspend fun trimWayLocked(
        way: String,
        budgetBytes: Long,
        ignoreRecentTouch: Boolean,
    ) {
        val currentBytes = if (way == RemoteCacheEntryEntity.WAY_THUMBS) totalThumbBytes else totalOriginalBytes
        var used = currentBytes.get()
        if (used <= budgetBytes) return

        val now = clockMs()
        val protectedBefore = now - recentTouchProtectionMs
        val snapshot = index.values.filter { it.way == way }
        val probation = snapshot
            .filter { it.queueTier == RemoteCacheEntryEntity.TIER_PROBATION }
            .sortedWith(compareBy<IndexEntry> { it.lastAccessAtMs }.thenBy { it.cacheKey })
        val protected = snapshot
            .filter { it.queueTier == RemoteCacheEntryEntity.TIER_PROTECTED }
            .sortedWith(compareBy<IndexEntry> { it.lastAccessAtMs }.thenBy { it.cacheKey })

        val toEvict = ArrayList<String>()
        val targetProbation = (budgetBytes * PROBATION_FRACTION).toLong()
        val probationBytes = probation.sumOf { it.byteSize }

        fun drainList(list: List<IndexEntry>, allowRecent: Boolean) {
            for (candidate in list) {
                if (used <= budgetBytes) return
                if (!allowRecent && candidate.lastAccessAtMs >= protectedBefore) continue
                toEvict += candidate.cacheKey
                used = (used - candidate.byteSize).coerceAtLeast(0L)
            }
        }

        // Drain oldest Probation entries first (S3-FIFO / SLRU scan resistance).
        if (probationBytes > targetProbation || used > budgetBytes) {
            drainList(probation, allowRecent = false)
        }
        if (used > budgetBytes) {
            drainList(protected, allowRecent = false)
        }
        if (used > budgetBytes && ignoreRecentTouch) {
            val evictedSet = toEvict.toHashSet()
            drainList(probation.filterNot { it.cacheKey in evictedSet }, allowRecent = true)
            drainList(protected.filterNot { it.cacheKey in evictedSet }, allowRecent = true)
        }
        if (toEvict.isNotEmpty()) {
            removeEntriesByKeys(toEvict)
        }
    }

    private suspend fun removeEntriesByKeys(keys: List<String>) {
        val unique = keys.distinct()
        val deletedKeys = ArrayList<String>(unique.size)
        for (key in unique) {
            val removed = index.remove(key) ?: continue
            pendingUpserts.remove(key)
            dirtyKeys.remove(key)
            adjustCounters(removed.way, deltaBytes = -removed.byteSize, deltaCount = -1)
            runCatching { fileFor(removed.way, removed.relFilePath).delete() }
            deletedKeys += key
        }
        if (deletedKeys.isNotEmpty()) {
            flushMutex.withLock {
                for (key in deletedKeys) {
                    pendingUpserts.remove(key)
                    dirtyKeys.remove(key)
                }
                deletedKeys.chunked(SQL_CHUNK_SIZE).forEach { chunk ->
                    runCatching { dao.deleteByKeys(chunk) }
                }
            }
        }
    }

    private fun scheduleBackgroundRevalidation(entry: IndexEntry) {
        val parts = MediaLocator.parseExternalPath(entry.extPath) ?: return
        val backend = backendRegistry.getBackend(parts.libraryId) ?: return
        if (!revalidatingKeys.add(entry.cacheKey)) return
        scope.launch(Dispatchers.IO + SmbPriorityContext(SmbIoPriority.BACKGROUND)) {
            try {
                val stat = try {
                    backend.stat(parts.relativePath)
                } catch (_: FileNotFoundException) {
                    removeEntriesByKeys(listOf(entry.cacheKey))
                    return@launch
                } catch (_: Throwable) {
                    return@launch
                }
                val current = index[entry.cacheKey] ?: return@launch
                val changed = stat != null && (
                    (current.remoteSize >= 0L && stat.byteSize != current.remoteSize) ||
                        (current.remoteModifiedAtMs >= 0L && stat.modifiedAtMs != current.remoteModifiedAtMs)
                    )
                if (changed) {
                    removeEntriesByKeys(listOf(entry.cacheKey))
                } else {
                    current.lastValidatedAtMs = clockMs()
                    markDirtyAndMaybeFlush(entry.cacheKey)
                }
            } finally {
                revalidatingKeys.remove(entry.cacheKey)
            }
        }
    }

    private fun markDirtyAndMaybeFlush(cacheKey: String) {
        dirtyKeys.add(cacheKey)
        scheduleMetadataOrUpsertFlush()
    }

    private fun scheduleMetadataOrUpsertFlush() {
        if (pendingUpserts.size + dirtyKeys.size >= FLUSH_BATCH_THRESHOLD) {
            scope.launch(Dispatchers.IO) { flushDirtyMetadata() }
            return
        }
        val delayMs = if (pendingUpserts.isNotEmpty()) {
            minOf(flushDebounceMs, UPSERT_FLUSH_DEBOUNCE_MS)
        } else {
            flushDebounceMs
        }
        synchronized(flushJobLock) {
            if (scheduledFlushJob?.isActive == true) return
            scheduledFlushJob = scope.launch(Dispatchers.IO) {
                delay(delayMs)
                flushDirtyMetadata()
            }
        }
    }

    internal suspend fun flushDirtyMetadata() {
        flushMutex.withLock {
            if (pendingUpserts.isNotEmpty()) {
                val snapshot = pendingUpserts.entries.toList()
                val toPersist = ArrayList<RemoteCacheEntryEntity>(snapshot.size)
                for ((key, entity) in snapshot) {
                    if (pendingUpserts.remove(key, entity) && index.containsKey(key)) {
                        toPersist += entity
                    }
                }
                if (toPersist.isNotEmpty()) {
                    toPersist.chunked(SQL_CHUNK_SIZE).forEach { chunk ->
                        runCatching { dao.upsertAll(chunk) }
                    }
                }
            }
            if (dirtyKeys.isEmpty()) return
            val snapshotKeys = dirtyKeys.toList()
            dirtyKeys.removeAll(snapshotKeys.toSet())
            val updates = snapshotKeys.mapNotNull { key ->
                index[key]?.let { entry ->
                    RemoteCacheAccessUpdate(
                        cacheKey = entry.cacheKey,
                        lastAccessAtMs = entry.lastAccessAtMs,
                        hitCount = entry.hitCount,
                        queueTier = entry.queueTier,
                        lastValidatedAtMs = entry.lastValidatedAtMs,
                    )
                }
            }
            if (updates.isNotEmpty()) {
                runCatching { dao.updateAccessBatch(updates) }
            }
        }
    }

    private fun computeCurrentBudget(): RemoteCacheBudgetSnapshot {
        val prefs = runCatching {
            kotlinx.coroutines.runBlocking { prefsStore.currentSnapshot() }
        }.getOrNull()
        val userMax = prefs?.remoteCacheMaxBytes ?: RemoteCacheBudgetPolicy.DEFAULT_MAX_BYTES
        val userThumbCap = prefs?.remoteCacheThumbCapBytes ?: RemoteCacheBudgetPolicy.DEFAULT_THUMB_CAP_BYTES
        val ratios = prefs?.remoteCacheRatios ?: RemoteCacheRatios.DEFAULT
        val currentUsed = wayUsedBytes(RemoteCacheWay.THUMBS) +
            wayUsedBytes(RemoteCacheWay.ORIGINALS) +
            wayUsedBytes(RemoteCacheWay.VIDEO)
        val (totalStorage, availStorage) = runCatching { storageStatsProvider(rootDir) }
            .getOrDefault(0L to 0L)
        lastTotalStorageBytes = totalStorage
        lastAvailableStorageBytes = availStorage
        return RemoteCacheBudgetPolicy.compute(
            userMaxBytes = userMax,
            userThumbCapBytes = userThumbCap,
            ratios = ratios,
            currentCacheUsedBytes = currentUsed,
            totalStorageBytes = totalStorage,
            availableStorageBytes = availStorage,
        ).also {
            cachedBudget = it
            lastBudgetRefreshAtMs = clockMs()
        }
    }

    private fun publishUsageSnapshot(budget: RemoteCacheBudgetSnapshot): RemoteCacheUsageSnapshot {
        val snap = RemoteCacheUsageSnapshot(
            way1ThumbBytes = wayUsedBytes(RemoteCacheWay.THUMBS),
            way2OriginalBytes = wayUsedBytes(RemoteCacheWay.ORIGINALS),
            way3VideoBytes = wayUsedBytes(RemoteCacheWay.VIDEO),
            way1EntryCount = wayEntryCount(RemoteCacheWay.THUMBS),
            way2EntryCount = wayEntryCount(RemoteCacheWay.ORIGINALS),
            budget = budget,
            availableStorageBytes = lastAvailableStorageBytes,
            totalStorageBytes = lastTotalStorageBytes,
        )
        lastUsagePublishAtMs = clockMs()
        _usage.value = snap
        return snap
    }

    private fun adjustCounters(way: String, deltaBytes: Long, deltaCount: Int) {
        if (way == RemoteCacheEntryEntity.WAY_THUMBS) {
            totalThumbBytes.addAndGet(deltaBytes)
            totalThumbCount.addAndGet(deltaCount)
        } else {
            totalOriginalBytes.addAndGet(deltaBytes)
            totalOriginalCount.addAndGet(deltaCount)
        }
    }

    private fun fileFor(way: String, relFilePath: String): File {
        val base = if (way == RemoteCacheEntryEntity.WAY_THUMBS) thumbsDir else originalsDir
        return File(base, relFilePath)
    }

    private fun sweepUntrackedFiles(baseDir: File, trackedRelPaths: Set<String>) {
        if (!baseDir.isDirectory) return
        val basePath = baseDir.toPath().toAbsolutePath().normalize()
        runCatching {
            Files.walk(basePath).use { stream ->
                stream
                    .filter { it != basePath && Files.isRegularFile(it) }
                    .forEach { filePath ->
                        val rel = basePath.relativize(filePath).toString().replace('\\', '/')
                        val name = filePath.fileName.toString()
                        if (name.startsWith(".tmp_") || name.startsWith(".oversize_") || rel !in trackedRelPaths) {
                            runCatching { Files.deleteIfExists(filePath) }
                        }
                    }
            }
        }
    }

    private fun moveReplacing(src: File, dst: File): Boolean = runCatching {
        Files.move(
            src.toPath(),
            dst.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }.recoverCatching {
        Files.move(
            src.toPath(),
            dst.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
    }.isSuccess

    private suspend fun streamToTempFile(input: InputStream, tmp: File) {
        val ctx = kotlin.coroutines.coroutineContext
        FileOutputStream(tmp).use { output ->
            val buf = ByteArray(STREAM_BUFFER_BYTES)
            while (true) {
                ctx.ensureActive()
                val read = input.read(buf)
                if (read <= 0) break
                output.write(buf, 0, read)
            }
            output.flush()
        }
    }

    private fun RemoteCacheWay.toEntityWay(): String = when (this) {
        RemoteCacheWay.THUMBS -> RemoteCacheEntryEntity.WAY_THUMBS
        RemoteCacheWay.ORIGINALS -> RemoteCacheEntryEntity.WAY_ORIGINALS
        RemoteCacheWay.VIDEO -> error("VIDEO way is managed by VideoCacheBridge")
    }

    private fun normalizeRel(rel: String): String = rel.replace('\\', '/').trimStart('/')

    private fun shardPath(cacheKey: String, ext: String): String {
        val shard = cacheKey.take(2)
        return if (ext.isNotEmpty()) "$shard/$cacheKey.$ext" else "$shard/$cacheKey"
    }

    private fun sanitizeExtension(relPath: String): String {
        val fileName = relPath.substringAfterLast('/')
        val dot = fileName.lastIndexOf('.')
        if (dot < 0 || dot == fileName.lastIndex) return ""
        return fileName.substring(dot + 1)
            .lowercase(Locale.ROOT)
            .filter { it in 'a'..'z' || it in '0'..'9' }
            .take(10)
    }

    companion object {
        const val ROOT_DIR_NAME = "remote_cache"
        const val SUBDIR_THUMBS = "thumbs"
        const val SUBDIR_ORIGINALS = "originals"
        const val SUBDIR_VIDEO = "video"
        const val DEFAULT_RECENT_TOUCH_PROTECTION_MS = 2L * 60_000L
        const val DEFAULT_PROMOTION_COOLDOWN_MS = 30_000L
        const val DEFAULT_ORIGINAL_REVALIDATE_TTL_MS = 10L * 60_000L
        const val DEFAULT_THUMB_REVALIDATE_TTL_MS = 30L * 60_000L
        const val DEFAULT_FLUSH_DEBOUNCE_MS = 5_000L
        private const val UPSERT_FLUSH_DEBOUNCE_MS = 2_000L
        private const val FLUSH_BATCH_THRESHOLD = 64
        private const val BUDGET_REFRESH_COMMIT_INTERVAL = 32
        private const val BUDGET_REFRESH_INTERVAL_MS = 2_000L
        private const val USAGE_PUBLISH_DEBOUNCE_MS = 300L
        private const val PROMOTE_WATERMARK = 0.85
        private const val PROBATION_FRACTION = 0.20
        private const val STREAM_BUFFER_BYTES = 128 * 1024
        private const val SQL_CHUNK_SIZE = 500
        private const val LEGACY_CLEANUP_MARKER = ".legacy_cleanup_v1"

        fun thumbCacheKey(
            extPath: String,
            sizeClass: String,
            faceKey: String? = null,
        ): String = sha256Hex("thumb:$sizeClass:${faceKey.orEmpty()}:$extPath")

        fun originalCacheKey(extPath: String): String = sha256Hex("orig:$extPath")

        fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

        fun defaultStatFsBytes(dir: File): Pair<Long, Long> {
            dir.mkdirs()
            val stat = StatFs(dir.absolutePath)
            return stat.totalBytes to stat.availableBytes
        }
    }
}
