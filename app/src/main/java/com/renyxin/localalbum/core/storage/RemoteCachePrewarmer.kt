package com.renyxin.localalbum.core.storage

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import com.renyxin.localalbum.core.image.RobustImageDecode
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.core.thumbnail.ThumbnailSpec
import com.renyxin.localalbum.data.db.dao.ExternalPrewarmMediaRow
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.LibraryVolumeDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Live status snapshot exposed to Settings UI while background cache prewarming runs. */
data class RemoteCachePrewarmState(
    val isPrewarming: Boolean = false,
    val activeLibraryId: String? = null,
    val phaseLabel: String = "",
    val warmedCount: Int = 0,
    val scannedCount: Int = 0,
    val packCompleted: Int = 0,
    val packTotal: Int = 0,
    val bytesPerSec: Long = 0L,
)

/**
 * Automatically prewarms L2 `filesDir/remote_cache/` on mount / first open under
 * [SmbIoPriority.PREFETCH] so foreground viewer opens and scrolling are never blocked.
 *
 * Key properties:
 * - Strictly lock-guarded single-instance warmup job per library (zero orphaned duplicate coroutines).
 * - Pure index-backed keyset cursor pagination on `(libraryId, isOnline, isTrashed, capturedAtMs)`
 *   with SQL-level `mediaType` filtering (zero `OFFSET` or full-table sorts).
 * - Four phases gated by an 85% way watermark so prewarming never triggers self-eviction:
 *   1. Face avatars (`人脸头像` -> Way 1 `faces`, 4-way parallel)
 *   2. Grid thumbnails (`缩略图` -> Way 1 `grid`, 4-way parallel, one-time remote dir probe,
 *      <=128 KiB JPEG EXIF fast-path, strict byte-length check, watermark-gated Way 2 promotion)
 *   3. Photo originals (`原图` -> Way 2, Wi-Fi/unmetered or USB only)
 *   4. Video headers & trailing `moov` (`视频片头` -> Way 3, Wi-Fi/unmetered or USB only)
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class RemoteCachePrewarmer(
    private val context: Context? = null,
    private val mediaDao: MediaDao,
    private val faceDao: FaceDao? = null,
    private val volumeDao: LibraryVolumeDao? = null,
    private val backendRegistry: StorageBackendRegistry,
    private val remoteCacheManager: RemoteCacheManager,
    private val remoteVideoCache: RemoteVideoCache? = null,
    private val thumbPackStore: ThumbPackStore? = null,
    private val scope: CoroutineScope,
    private val isUnmeteredNetwork: () -> Boolean = { defaultIsUnmeteredNetwork(context) },
    private val fallbackImageThumbFetcher: (suspend (StorageBackend, ExternalPrewarmMediaRow) -> Boolean)? = null,
    private val fallbackVideoPosterFetcher: (suspend (StorageBackend, ExternalPrewarmMediaRow) -> Boolean)? = null,
    private val itemPacingDelayMs: Long = DEFAULT_ITEM_PACING_MS,
) {
    private val _state = MutableStateFlow(RemoteCachePrewarmState())
    val state: StateFlow<RemoteCachePrewarmState> = _state.asStateFlow()

    private val jobsLock = Any()
    private val jobsByLibrary = HashMap<String, Job>()
    private var volumeScanJob: Job? = null
    private val activeWarmups = AtomicInteger(0)
    private val completedResidualPackVersion = ConcurrentHashMap<String, String>()

    /**
     * Schedules low-priority background prewarming for [libraryId].
     * When [forceRestart] is false, skips if a warmup job for [libraryId] is already active.
     */
    fun scheduleWarmup(libraryId: String, forceRestart: Boolean = false) {
        if (libraryId.isBlank()) return
        synchronized(jobsLock) {
            val existing = jobsByLibrary[libraryId]
            if (!forceRestart && existing?.isActive == true) {
                logInfo("skip duplicate scheduleWarmup library=$libraryId (already active)")
                return
            }
            existing?.cancel()
            val job = scope.launch(Dispatchers.IO + SmbPriorityContext(SmbIoPriority.PREFETCH)) {
                activeWarmups.incrementAndGet()
                try {
                    warmLibrary(libraryId)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    logInfo("warmLibrary failed library=$libraryId err=${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    val myJob = coroutineContext[Job]
                    synchronized(jobsLock) {
                        if (jobsByLibrary[libraryId] === myJob) {
                            jobsByLibrary.remove(libraryId)
                        }
                    }
                    if (activeWarmups.decrementAndGet() <= 0) {
                        activeWarmups.set(0)
                        _state.value = RemoteCachePrewarmState()
                    }
                }
            }
            jobsByLibrary[libraryId] = job
        }
    }

    /** Schedules prewarming for all currently online external volumes (debounced when restarting). */
    fun scheduleWarmupForOnlineVolumes(forceRestart: Boolean = false) {
        val dao = volumeDao ?: return
        synchronized(jobsLock) {
            volumeScanJob?.cancel()
            volumeScanJob = scope.launch(Dispatchers.IO) {
                if (forceRestart) {
                    delay(VOLUME_SCAN_DEBOUNCE_MS)
                }
                val onlineIds = runCatching {
                    dao.getAll().filter { it.isOnline }.map { it.libraryId }
                }.getOrDefault(emptyList())
                onlineIds.forEach { scheduleWarmup(it, forceRestart = forceRestart) }
            }
        }
    }

    fun cancelLibrary(libraryId: String) {
        val toCancel = synchronized(jobsLock) {
            jobsByLibrary.remove(libraryId)
        }
        toCancel?.cancel()
        val hasActive = synchronized(jobsLock) { jobsByLibrary.isNotEmpty() }
        if (!hasActive) {
            _state.value = RemoteCachePrewarmState()
        }
    }

    fun cancelAll() {
        val jobs = synchronized(jobsLock) {
            val copy = jobsByLibrary.values.toList()
            jobsByLibrary.clear()
            volumeScanJob?.cancel()
            volumeScanJob = null
            copy
        }
        jobs.forEach { it.cancel() }
        _state.value = RemoteCachePrewarmState()
    }

    internal fun activeJobCountForTest(): Int = synchronized(jobsLock) {
        jobsByLibrary.values.count { it.isActive }
    }

    internal suspend fun warmLibrary(libraryId: String) =
        withContext(Dispatchers.IO + SmbPriorityContext(SmbIoPriority.PREFETCH)) {
            val backend = backendRegistry.getBackend(libraryId) ?: run {
                logInfo("skip warmLibrary=$libraryId (offline)")
                return@withContext
            }
            val startMs = safeElapsedMs()
            val warmed = AtomicInteger(0)
            val scannedTotal = AtomicInteger(0)
            val exifHits = AtomicInteger(0)
            val fullDecodes = AtomicInteger(0)
            val localOrigReuses = AtomicInteger(0)
            val remoteThumbHits = AtomicInteger(0)

            fun updateStatus(phase: String, force: Boolean = false) {
                val count = warmed.get()
                val scannedNow = scannedTotal.get()
                if (
                    force ||
                    (count > 0 && count % STATUS_UPDATE_STEP == 0) ||
                    (scannedNow > 0 && scannedNow % SCAN_STATUS_UPDATE_STEP == 0)
                ) {
                    _state.value = RemoteCachePrewarmState(
                        isPrewarming = true,
                        activeLibraryId = libraryId,
                        phaseLabel = phase,
                        warmedCount = count,
                        scannedCount = scannedNow,
                    )
                }
            }

            try {
                val startBudget = remoteCacheManager.currentBudgetSnapshot()
                logInfo(
                    "start library=$libraryId channel=${backend.channel} " +
                        "budgetMB(t=${toMb(startBudget.way1ThumbBytes)},o=${toMb(startBudget.way2OriginalBytes)},v=${toMb(startBudget.way3VideoBytes)}) " +
                        "usedMB(t=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS))}," +
                        "o=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.ORIGINALS))}," +
                        "v=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.VIDEO))})",
                )

                // Phase 0: Immutable LSM thumbnail packfiles (`faces` -> newest-to-oldest `grid`, 20-50 MB/s, zero unpack).
                val packBudget = remoteCacheManager.currentBudgetSnapshot()
                val packResult = if (thumbPackStore != null && packBudget.way1ThumbBytes > 0L) {
                    val phaseStart = safeElapsedMs()
                    updateStatus("缩略图极速包", force = true)
                    var lastLocalCount = -1
                    val syncRes = thumbPackStore.syncLibraryPacks(
                        libraryId = libraryId,
                        backend = backend,
                        maxWay1Bytes = packBudget.way1ThumbBytes,
                    ) { progress ->
                        _state.value = RemoteCachePrewarmState(
                            isPrewarming = true,
                            activeLibraryId = libraryId,
                            phaseLabel = "缩略图极速包",
                            warmedCount = progress.readyEntries,
                            scannedCount = progress.readyEntries,
                            packCompleted = progress.completedPacks,
                            packTotal = progress.totalPacks,
                            bytesPerSec = progress.bytesPerSec,
                        )
                        if (progress.completedPacks != lastLocalCount) {
                            lastLocalCount = progress.completedPacks
                            remoteCacheManager.notifyExternalWayChanged()
                        }
                    }
                    remoteCacheManager.notifyExternalWayChanged()
                    if (syncRes.hasRemotePacks) {
                        logInfo(
                            "phase=packs library=$libraryId total=${syncRes.totalPacks} local=${syncRes.localPacks} " +
                                "downloaded=${syncRes.downloadedPacks} entries=${syncRes.readyEntries} " +
                                "stoppedByBudget=${syncRes.stoppedByBudget} elapsedMs=${safeElapsedMs() - phaseStart}",
                        )
                    }
                    syncRes
                } else {
                    ThumbPackSyncResult(hasRemotePacks = false)
                }

                // Phase 1 & 2: Residual loose thumbs (skipped when all packs for this packVersion are already synced & scanned once)
                val allPacksLocal = packResult.hasRemotePacks &&
                    !packResult.stoppedByBudget &&
                    packResult.localPacks == packResult.totalPacks &&
                    packResult.packVersion != null
                val skipResidualScan = allPacksLocal &&
                    completedResidualPackVersion[libraryId] == packResult.packVersion
                if (skipResidualScan) {
                    logInfo("phase=residual_skip library=$libraryId packVersion=${packResult.packVersion} (already scanned)")
                } else {
                // Phase 1: Face avatars (Way 1 `faces`, keyset PK scan + sliding worker pool; skips pack-covered keys)
                val budget1 = remoteCacheManager.currentBudgetSnapshot()
                val way1Limit = (budget1.way1ThumbBytes * WAY_FILL_WATERMARK).toLong()
                if (!packResult.stoppedByBudget && way1Limit > 0L && remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS) < way1Limit) {
                    val phaseStart = safeElapsedMs()
                    updateStatus("人脸头像", force = true)
                    val hasRemoteFaceThumbs = runCatching {
                        backend.exists(".localalbum/thumbs/faces")
                    }.getOrDefault(true)
                    val faceCounter = AtomicInteger(0)
                    val seenFaceThumbs = HashSet<String>()
                    var afterFaceId = 0L
                    var faceCandidates = 0
                    val activeFaceDao = faceDao
                    if (activeFaceDao != null) {
                        while (faceCandidates < MAX_FACE_PREWARM) {
                            if (backendRegistry.getBackend(libraryId) == null) return@withContext
                            if (remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS) >= way1Limit) break
                            val rows = runCatching {
                                activeFaceDao.getExternalFaceThumbRowsAfter(libraryId, afterFaceId, PAGE_SIZE)
                            }.getOrDefault(emptyList())
                            if (rows.isEmpty()) break
                            afterFaceId = rows.last().faceId
                            val uniquePaths = ArrayList<String>(rows.size)
                            for (row in rows) {
                                if (faceCandidates >= MAX_FACE_PREWARM) break
                                if (seenFaceThumbs.add(row.thumbnailPath)) {
                                    uniquePaths += row.thumbnailPath
                                    faceCandidates++
                                }
                            }
                            if (uniquePaths.isNotEmpty()) {
                                runSlidingPool(uniquePaths, itemPacingDelayMs) { rawThumb ->
                                    val activeBackend = backendRegistry.getBackend(libraryId) ?: return@runSlidingPool false
                                    if (remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS) >= way1Limit) return@runSlidingPool false
                                    val (extPath, relPath) = normalizeFaceThumbPath(libraryId, rawThumb) ?: return@runSlidingPool true
                                    if (!hasRemoteFaceThumbs && relPath.startsWith(".localalbum/thumbs/faces/")) return@runSlidingPool true
                                    val faceHexKey = ThumbPackStore.extractHexKeyFromRelPath(relPath)
                                    if (faceHexKey != null && thumbPackStore?.hasLocalThumb(libraryId, "faces", faceHexKey) == true) {
                                        return@runSlidingPool true
                                    }
                                    if (remoteCacheManager.hasCachedThumb(extPath, MediaCoilModel.SIZE_FACES)) return@runSlidingPool true
                                    val bytes = readOptionalBytes(activeBackend, relPath) ?: return@runSlidingPool true
                                    val saved = remoteCacheManager.putThumbBytes(
                                        extPath = extPath,
                                        sizeClass = MediaCoilModel.SIZE_FACES,
                                        bytes = bytes,
                                    )
                                    if (saved != null) {
                                        faceCounter.incrementAndGet()
                                        warmed.incrementAndGet()
                                        updateStatus("人脸头像")
                                    }
                                    true
                                }
                            }
                            if (rows.size < PAGE_SIZE) break
                        }
                    }
                    logInfo(
                        "phase=faces library=$libraryId candidates=$faceCandidates hasDir=$hasRemoteFaceThumbs " +
                            "warmed=${faceCounter.get()} elapsedMs=${safeElapsedMs() - phaseStart} " +
                            "way1MB=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS))}",
                    )
                }

                // Phase 2: Grid thumbnails (Way 1 `grid`, pure DESC index scan + sliding worker pool; skips pack-covered keys)
                val budget2 = remoteCacheManager.currentBudgetSnapshot()
                val way1ThumbLimit = (budget2.way1ThumbBytes * WAY_FILL_WATERMARK).toLong()
                if (!packResult.stoppedByBudget && way1ThumbLimit > 0L && remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS) < way1ThumbLimit) {
                    val phaseStart = safeElapsedMs()
                    val gridCounter = AtomicInteger(0)
                    var scanned = 0
                    updateStatus("缩略图", force = true)
                    val hasRemoteGridThumbs = runCatching {
                        backend.exists(".localalbum/thumbs/grid")
                    }.getOrDefault(false)
                    var cursorCapturedAtMs = Long.MAX_VALUE
                    while (scanned < MAX_THUMB_PREWARM) {
                        val activeBackend = backendRegistry.getBackend(libraryId) ?: return@withContext
                        if (remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS) >= way1ThumbLimit) break
                        val (page, nextCursor) = fetchPrewarmPage(libraryId, null, cursorCapturedAtMs)
                        if (page.isEmpty()) break
                        scanned += page.size

                        runSlidingPool(page, itemPacingDelayMs) { item ->
                            if (backendRegistry.getBackend(libraryId) == null) return@runSlidingPool false
                            if (remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS) >= way1ThumbLimit) return@runSlidingPool false
                            val currentScan = scannedTotal.incrementAndGet()
                            val mediaKey = item.mediaKey?.takeIf { it.isNotBlank() }
                            if (mediaKey != null && thumbPackStore?.hasLocalThumb(libraryId, "grid", mediaKey) == true) {
                                if (currentScan % SCAN_STATUS_UPDATE_STEP == 0) updateStatus("缩略图")
                                return@runSlidingPool true
                            }
                            if (remoteCacheManager.hasCachedThumb(item.filePath, ThumbnailIdentity.SIZE_GRID)) {
                                if (currentScan % SCAN_STATUS_UPDATE_STEP == 0) updateStatus("缩略图")
                                return@runSlidingPool true
                            }
                            val cached = fetchGridThumb(
                                backend = activeBackend,
                                item = item,
                                hasRemoteGridThumbs = hasRemoteGridThumbs,
                                remoteThumbHits = remoteThumbHits,
                                localOrigReuses = localOrigReuses,
                                exifHits = exifHits,
                                fullDecodes = fullDecodes,
                            )
                            if (cached) {
                                gridCounter.incrementAndGet()
                                warmed.incrementAndGet()
                                updateStatus("缩略图")
                            } else if (currentScan % SCAN_STATUS_UPDATE_STEP == 0) {
                                updateStatus("缩略图")
                            }
                            true
                        }
                        if (nextCursor == null) break
                        cursorCapturedAtMs = nextCursor
                    }
                    logInfo(
                        "phase=grid library=$libraryId scanned=$scanned hasDir=$hasRemoteGridThumbs " +
                            "warmed=${gridCounter.get()} remoteHits=${remoteThumbHits.get()} " +
                            "localOrigReuses=${localOrigReuses.get()} exifHits=${exifHits.get()} fullDecodes=${fullDecodes.get()} " +
                            "elapsedMs=${safeElapsedMs() - phaseStart} " +
                            "way1MB=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS))}",
                    )
                }
                if (allPacksLocal && packResult.packVersion != null) {
                    completedResidualPackVersion[libraryId] = packResult.packVersion
                }
                }

                // Wi-Fi / unmetered gate for heavy Way 2 & Way 3 prewarming over SMB.
                val currentBackend = backendRegistry.getBackend(libraryId) ?: return@withContext
                if (currentBackend.channel == StorageChannel.SMB && !isUnmeteredNetwork()) {
                    logInfo("stop library=$libraryId reason=metered_smb")
                    return@withContext
                }

                // Phase 3: Photo originals (Way 2, SQL-filtered IMAGE pure DESC index scan)
                val budget3 = remoteCacheManager.currentBudgetSnapshot()
                val way2Limit = (budget3.way2OriginalBytes * WAY_FILL_WATERMARK).toLong()
                val origCap = minOf(
                    MAX_PREWARM_ORIGINAL_FILE_BYTES,
                    RemoteCacheBudgetPolicy.backgroundPromoteOriginalCap(budget3.way2OriginalBytes),
                )
                if (way2Limit > 0L && origCap > 0L && remoteCacheManager.wayUsedBytes(RemoteCacheWay.ORIGINALS) < way2Limit) {
                    val phaseStart = safeElapsedMs()
                    var fetchedOriginals = 0
                    var cursorCapturedAtMs = Long.MAX_VALUE
                    updateStatus("原图", force = true)
                    while (fetchedOriginals < MAX_ORIGINAL_PREWARM) {
                        if (backendRegistry.getBackend(libraryId) == null) return@withContext
                        if (currentBackend.channel == StorageChannel.SMB && !isUnmeteredNetwork()) return@withContext
                        if (remoteCacheManager.wayUsedBytes(RemoteCacheWay.ORIGINALS) >= way2Limit) break
                        val (page, nextCursor) = fetchPrewarmPage(libraryId, "IMAGE", cursorCapturedAtMs)
                        if (page.isEmpty()) break

                        for (item in page) {
                            if (fetchedOriginals >= MAX_ORIGINAL_PREWARM) break
                            if (backendRegistry.getBackend(libraryId) == null) return@withContext
                            if (currentBackend.channel == StorageChannel.SMB && !isUnmeteredNetwork()) return@withContext
                            if (remoteCacheManager.wayUsedBytes(RemoteCacheWay.ORIGINALS) >= way2Limit) break
                            if (item.fileSize <= 0L || item.fileSize > origCap) continue
                            if (remoteCacheManager.hasCachedOriginal(item.filePath)) continue
                            val file = remoteCacheManager.getOrFetchOriginal(
                                extPath = item.filePath,
                                interactive = false,
                                priority = SmbIoPriority.PREFETCH,
                            )
                            if (file != null && file.isFile) {
                                fetchedOriginals++
                                warmed.incrementAndGet()
                                updateStatus("原图")
                            }
                            if (itemPacingDelayMs > 0L) delay(itemPacingDelayMs)
                        }
                        if (nextCursor == null) break
                        cursorCapturedAtMs = nextCursor
                    }
                    logInfo(
                        "phase=originals library=$libraryId warmed=$fetchedOriginals " +
                            "elapsedMs=${safeElapsedMs() - phaseStart} " +
                            "way2MB=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.ORIGINALS))}",
                    )
                }

                // Phase 4: Video headers & trailing moov (Way 3, SQL-filtered VIDEO pure DESC index scan)
                val videoCache = remoteVideoCache ?: return@withContext
                val budget4 = remoteCacheManager.currentBudgetSnapshot()
                val way3Limit = (budget4.way3VideoBytes * WAY_FILL_WATERMARK).toLong()
                if (way3Limit > 0L && remoteCacheManager.wayUsedBytes(RemoteCacheWay.VIDEO) < way3Limit) {
                    val phaseStart = safeElapsedMs()
                    var prefetchedVideos = 0
                    var cursorCapturedAtMs = Long.MAX_VALUE
                    updateStatus("视频片头", force = true)
                    while (prefetchedVideos < MAX_VIDEO_PREWARM) {
                        if (backendRegistry.getBackend(libraryId) == null) return@withContext
                        if (currentBackend.channel == StorageChannel.SMB && !isUnmeteredNetwork()) return@withContext
                        if (remoteCacheManager.wayUsedBytes(RemoteCacheWay.VIDEO) >= way3Limit) break
                        val (page, nextCursor) = fetchPrewarmPage(libraryId, "VIDEO", cursorCapturedAtMs)
                        if (page.isEmpty()) break

                        for (item in page) {
                            if (prefetchedVideos >= MAX_VIDEO_PREWARM) break
                            if (backendRegistry.getBackend(libraryId) == null) return@withContext
                            if (currentBackend.channel == StorageChannel.SMB && !isUnmeteredNetwork()) return@withContext
                            if (remoteCacheManager.wayUsedBytes(RemoteCacheWay.VIDEO) >= way3Limit) break
                            val alreadyCached = videoCache.getCachedBytes(item.filePath, item.fileSize)
                            val neededHead = if (item.fileSize > 0L) {
                                minOf(RemoteVideoCache.PREFETCH_HEAD_BYTES, item.fileSize)
                            } else {
                                RemoteVideoCache.PREFETCH_HEAD_BYTES
                            }
                            if (alreadyCached >= neededHead) continue
                            videoCache.prefetchHeader(item.filePath, item.fileSize, backendRegistry)
                            prefetchedVideos++
                            warmed.incrementAndGet()
                            updateStatus("视频片头")
                            if (itemPacingDelayMs > 0L) delay(itemPacingDelayMs)
                        }
                        if (nextCursor == null) break
                        cursorCapturedAtMs = nextCursor
                    }
                    logInfo(
                        "phase=videos library=$libraryId warmed=$prefetchedVideos " +
                            "elapsedMs=${safeElapsedMs() - phaseStart} " +
                            "way3MB=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.VIDEO))}",
                    )
                }

                logInfo(
                    "done library=$libraryId totalWarmed=${warmed.get()} totalScanned=${scannedTotal.get()} " +
                        "totalElapsedMs=${safeElapsedMs() - startMs} " +
                        "usedMB(t=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.THUMBS))}," +
                        "o=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.ORIGINALS))}," +
                        "v=${toMb(remoteCacheManager.wayUsedBytes(RemoteCacheWay.VIDEO))})",
                )
            } finally {
                withContext(NonCancellable) {
                    runCatching { remoteCacheManager.flushDirtyMetadata() }
                }
            }
        }

    /**
     * Fetches one page strictly ordered by `capturedAtMs DESC` using the covering index with zero
     * `TEMP B-TREE`. When the page is full, drains exact timestamp ties at `last.capturedAtMs` so
     * the next query (`capturedAtMs < last.capturedAtMs`) is completely lossless.
     */
    private suspend fun fetchPrewarmPage(
        libraryId: String,
        mediaType: String?,
        beforeCapturedAtMs: Long,
    ): Pair<List<ExternalPrewarmMediaRow>, Long?> {
        val page = runCatching {
            mediaDao.getExternalPrewarmCandidatesBefore(
                libraryId = libraryId,
                mediaType = mediaType,
                beforeCapturedAtMs = beforeCapturedAtMs,
                limit = PAGE_SIZE,
            )
        }.getOrDefault(emptyList())
        if (page.isEmpty()) return emptyList<ExternalPrewarmMediaRow>() to null
        if (page.size < PAGE_SIZE) return page to null

        val lastTs = page.last().capturedAtMs
        val seenPaths = page.asSequence().filter { it.capturedAtMs == lastTs }.mapTo(HashSet()) { it.filePath }
        val ties = runCatching {
            mediaDao.getExternalPrewarmCandidatesAtTimestamp(
                libraryId = libraryId,
                mediaType = mediaType,
                capturedAtMs = lastTs,
            )
        }.getOrDefault(emptyList()).filter { it.filePath !in seenPaths }

        val combined = if (ties.isEmpty()) page else page + ties
        return combined to lastTs
    }

    /**
     * Executes [worker] across [items] using a continuous sliding pool of [PREWARM_THUMB_CONCURRENCY]
     * coroutines (zero `chunked().awaitAll()` straggler barrier). When [pacingDelayMs] > 0, runs
     * sequentially so tests and paced workloads stop deterministically on cancellation.
     */
    private suspend fun <T> runSlidingPool(
        items: List<T>,
        pacingDelayMs: Long,
        worker: suspend (T) -> Boolean,
    ) {
        if (items.isEmpty()) return
        if (pacingDelayMs > 0L) {
            for (item in items) {
                if (!worker(item)) break
                delay(pacingDelayMs)
            }
            return
        }
        val workerCount = minOf(PREWARM_THUMB_CONCURRENCY, items.size)
        val nextIndex = AtomicInteger(0)
        coroutineScope {
            repeat(workerCount) {
                launch {
                    while (true) {
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= items.size) break
                        if (!worker(items[idx])) break
                    }
                }
            }
        }
    }

    private suspend fun fetchGridThumb(
        backend: StorageBackend,
        item: ExternalPrewarmMediaRow,
        hasRemoteGridThumbs: Boolean,
        remoteThumbHits: AtomicInteger,
        localOrigReuses: AtomicInteger,
        exifHits: AtomicInteger,
        fullDecodes: AtomicInteger,
    ): Boolean {
        if (hasRemoteGridThumbs) {
            val mediaKey = item.mediaKey?.takeIf { it.isNotBlank() }
            if (mediaKey != null) {
                val relThumb = runCatching {
                    MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, mediaKey)
                }.getOrNull()
                if (relThumb != null) {
                    val bytes = readOptionalBytes(backend, relThumb)
                    if (bytes != null) {
                        val saved = remoteCacheManager.putThumbBytes(
                            extPath = item.filePath,
                            sizeClass = ThumbnailIdentity.SIZE_GRID,
                            bytes = bytes,
                        )
                        if (saved != null) {
                            remoteThumbHits.incrementAndGet()
                            return true
                        }
                    }
                }
            }
        }
        return if (item.mediaType.equals("VIDEO", ignoreCase = true)) {
            if (fallbackVideoPosterFetcher != null) {
                fallbackVideoPosterFetcher.invoke(backend, item)
            } else {
                defaultFallbackVideoPoster(backend, item)
            }
        } else {
            if (item.fileSize > MAX_FALLBACK_IMAGE_BYTES) return false
            if (fallbackImageThumbFetcher != null) {
                fallbackImageThumbFetcher.invoke(backend, item)
            } else {
                defaultFallbackImageThumb(backend, item, localOrigReuses, exifHits, fullDecodes)
            }
        }
    }

    private suspend fun defaultFallbackImageThumb(
        backend: StorageBackend,
        item: ExternalPrewarmMediaRow,
        localOrigReuses: AtomicInteger,
        exifHits: AtomicInteger,
        fullDecodes: AtomicInteger,
    ): Boolean {
        // Zero-RTT local reuse: if Way 2 already holds the original on disk, decode directly from it.
        val cachedOrig = remoteCacheManager.getCachedOriginal(item.filePath, interactive = false)
        if (cachedOrig != null && cachedOrig.isFile && cachedOrig.length() > 0L) {
            val localWebp = runCatching {
                val decoded = RobustImageDecode.decodeFileWithExifForCover(cachedOrig, ThumbnailSpec.GRID_PX)
                    ?: return@runCatching null
                val scaled = RemoteThumbExtractor.scaleBitmapToTarget(decoded, ThumbnailSpec.GRID_PX, cropSquare = true)
                try {
                    RemoteThumbExtractor.encodeWebpBytes(scaled)
                } finally {
                    if (scaled !== decoded) decoded.recycle()
                    scaled.recycle()
                }
            }.getOrNull()
            if (localWebp != null && localWebp.isNotEmpty()) {
                val saved = remoteCacheManager.putThumbBytes(
                    extPath = item.filePath,
                    sizeClass = ThumbnailIdentity.SIZE_GRID,
                    bytes = localWebp,
                )
                if (saved != null) {
                    localOrigReuses.incrementAndGet()
                    return true
                }
            }
        }

        val parts = MediaLocator.parseExternalPath(item.filePath) ?: return false
        // Fast path: JPEG embedded EXIF thumbnail (reads <=128 KiB over SMB, avoids bloating Way 2).
        if (item.fileSize > EXIF_FAST_PATH_MIN_BYTES && RemoteThumbExtractor.isJpegPath(parts.relativePath)) {
            val exifWebp = RemoteThumbExtractor.tryExtractExifThumbWebp(
                backend = backend,
                relPath = parts.relativePath,
                targetPx = ThumbnailSpec.GRID_PX,
                cropSquare = true,
            )
            if (exifWebp != null && exifWebp.isNotEmpty()) {
                val saved = remoteCacheManager.putThumbBytes(
                    extPath = item.filePath,
                    sizeClass = ThumbnailIdentity.SIZE_GRID,
                    bytes = exifWebp,
                )
                if (saved != null) {
                    exifHits.incrementAndGet()
                    return true
                }
            }
        }
        remoteCacheManager.thumbsDir.mkdirs()
        val tmp = File(remoteCacheManager.thumbsDir, ".prewarm_${UUID.randomUUID()}.tmp")
        return try {
            val remoteStat = runCatching { backend.stat(parts.relativePath) }.getOrNull()
            backend.openInputStream(parts.relativePath).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            val actualLen = tmp.length()
            if (!tmp.isFile || actualLen <= 0L) return false
            // Never decode truncated JPEGs (Skia renders missing scanlines as solid gray!).
            if (remoteStat != null && remoteStat.byteSize > 0L && actualLen != remoteStat.byteSize) {
                return false
            }
            val decoded = runCatching {
                RobustImageDecode.decodeFileWithExifForCover(tmp, ThumbnailSpec.GRID_PX)
            }.getOrNull()
            // Promote to Way 2 only when unmetered/USB and strictly under the 85% watermark.
            if (backend.channel != StorageChannel.SMB || isUnmeteredNetwork()) {
                val budget = remoteCacheManager.currentBudgetSnapshot()
                val way2Watermark = (budget.way2OriginalBytes * WAY_FILL_WATERMARK).toLong()
                if (remoteCacheManager.wayUsedBytes(RemoteCacheWay.ORIGINALS) < way2Watermark) {
                    runCatching {
                        remoteCacheManager.promoteOriginalFile(
                            extPath = item.filePath,
                            sourceFile = tmp,
                            remoteSize = remoteStat?.byteSize ?: actualLen,
                            remoteModifiedAtMs = remoteStat?.modifiedAtMs ?: -1L,
                            respectWatermark = true,
                        )
                    }
                }
            }
            if (decoded == null) return false
            val scaled = RemoteThumbExtractor.scaleBitmapToTarget(decoded, ThumbnailSpec.GRID_PX, cropSquare = true)
            val bytes = try {
                RemoteThumbExtractor.encodeWebpBytes(scaled)
            } finally {
                if (scaled !== decoded) decoded.recycle()
                scaled.recycle()
            }
            val saved = bytes.isNotEmpty() && remoteCacheManager.putThumbBytes(
                extPath = item.filePath,
                sizeClass = ThumbnailIdentity.SIZE_GRID,
                bytes = bytes,
                remoteSize = remoteStat?.byteSize ?: -1L,
                remoteModifiedAtMs = remoteStat?.modifiedAtMs ?: -1L,
            ) != null
            if (saved) fullDecodes.incrementAndGet()
            saved
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        } finally {
            tmp.delete()
        }
    }

    private suspend fun defaultFallbackVideoPoster(
        backend: StorageBackend,
        item: ExternalPrewarmMediaRow,
    ): Boolean {
        val parts = MediaLocator.parseExternalPath(item.filePath) ?: return false
        return withTimeoutOrNull(VIDEO_POSTER_TIMEOUT_MS) {
            try {
                val reader = backend.openRandomAccess(parts.relativePath)
                val bitmap = StorageMediaDataSource(reader).use { ds ->
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(ds)
                        val frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: retriever.frameAtTime
                            ?: return@withTimeoutOrNull false
                        if (frame.width <= 0 || frame.height <= 0) return@withTimeoutOrNull false
                        RemoteThumbExtractor.scaleBitmapToTarget(frame, ThumbnailSpec.GRID_PX, cropSquare = true)
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
                val bytes = try {
                    RemoteThumbExtractor.encodeWebpBytes(bitmap)
                } finally {
                    bitmap.recycle()
                }
                bytes.isNotEmpty() && remoteCacheManager.putThumbBytes(
                    extPath = item.filePath,
                    sizeClass = ThumbnailIdentity.SIZE_GRID,
                    bytes = bytes,
                ) != null
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                false
            }
        } ?: false
    }

    private suspend fun readOptionalBytes(backend: StorageBackend, relPath: String): ByteArray? = try {
        backend.openInputStream(relPath).use { it.readBytes() }.takeIf { it.isNotEmpty() }
    } catch (c: CancellationException) {
        throw c
    } catch (_: FileNotFoundException) {
        null
    } catch (t: Throwable) {
        if (SmbConnectionPool.isTransportOrSessionError(t)) {
            throw t
        }
        null
    }

    private fun normalizeFaceThumbPath(libraryId: String, rawThumb: String): Pair<String, String>? {
        val trimmed = rawThumb.trim()
        if (trimmed.isEmpty()) return null
        return when {
            MediaLocator.isExternalPath(trimmed) -> {
                val parts = MediaLocator.parseExternalPath(trimmed) ?: return null
                if (parts.libraryId != libraryId) return null
                trimmed to parts.relativePath
            }
            trimmed.startsWith(".localalbum/") -> {
                val extPath = runCatching { MediaLocator.toExternalPath(libraryId, trimmed) }.getOrNull() ?: return null
                extPath to trimmed
            }
            else -> null
        }
    }

    private fun toMb(bytes: Long): String = "${bytes / (1024L * 1024L)}"

    private fun safeElapsedMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)

    private fun logInfo(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    companion object {
        private const val TAG = "RemoteCachePrewarmer"
        const val WAY_FILL_WATERMARK: Double = 0.85
        const val PAGE_SIZE: Int = 200
        const val PREWARM_THUMB_CONCURRENCY: Int = 6
        const val MAX_FACE_PREWARM: Int = 2_000
        const val MAX_THUMB_PREWARM: Int = 100_000
        const val MAX_ORIGINAL_PREWARM: Int = 500
        const val MAX_VIDEO_PREWARM: Int = 200
        const val MAX_FALLBACK_IMAGE_BYTES: Long = 24L * 1024L * 1024L
        const val EXIF_FAST_PATH_MIN_BYTES: Long = 512L * 1024L
        const val MAX_PREWARM_ORIGINAL_FILE_BYTES: Long = 32L * 1024L * 1024L
        const val DEFAULT_ITEM_PACING_MS: Long = 0L
        private const val VIDEO_POSTER_TIMEOUT_MS: Long = 8_000L
        private const val VOLUME_SCAN_DEBOUNCE_MS: Long = 250L
        private const val STATUS_UPDATE_STEP: Int = 10
        private const val SCAN_STATUS_UPDATE_STEP: Int = 100

        private fun defaultIsUnmeteredNetwork(context: Context?): Boolean {
            if (context == null) return false
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }
    }
}
