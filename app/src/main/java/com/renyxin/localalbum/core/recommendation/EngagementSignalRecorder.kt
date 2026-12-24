package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.data.db.dao.MediaEngagementDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 精选推荐本地互动信号采集器：
 * - 停留时长 `< 800ms` 不计入 `totalDwellMs`，单次封顶 `60_000ms`；
 * - 网格曝光在内存去重缓冲后按 [flushDelayMs] 防抖批量落库；
 * - 总行数超出 [maxRows] 时惰性裁剪最早的纯曝光记录至 [pruneTargetRows]（绝不删除点击或负反馈记录）。
 */
class EngagementSignalRecorder(
    private val dao: MediaEngagementDao,
    private val scope: CoroutineScope,
    private val onStrongSignalMutated: () -> Unit = {},
    private val flushDelayMs: Long = DEFAULT_FLUSH_DELAY_MS,
    private val maxRows: Int = DEFAULT_MAX_ROWS,
    private val pruneTargetRows: Int = DEFAULT_PRUNE_TARGET_ROWS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val bufferLock = Any()
    private val pendingExposures = LinkedHashMap<String, String>()
    private val flushMutex = Mutex()
    private var scheduledFlushJob: Job? = null
    @Volatile
    private var strongSignalCountSinceNotify: Int = 0

    suspend fun recordViewerVisit(
        filePath: String,
        parentPath: String,
        rawDwellMs: Long,
        videoWatchRatio: Float = 0f,
        zoomed: Boolean = false,
    ) {
        if (filePath.isBlank()) return
        val clampedDwell = when {
            rawDwellMs < MIN_VALID_DWELL_MS -> 0L
            rawDwellMs > MAX_SINGLE_VISIT_DWELL_MS -> MAX_SINGLE_VISIT_DWELL_MS
            else -> rawDwellMs
        }
        val safeRatio = if (videoWatchRatio.isFinite()) videoWatchRatio.coerceIn(0f, 1f) else 0f
        dao.recordOpenVisit(
            filePath = filePath,
            parentPath = parentPath,
            dwellDeltaMs = clampedDwell,
            videoWatchRatio = safeRatio,
            zoomed = zoomed,
            nowMs = clock(),
        )
        val isStrong = clampedDwell >= 3_000L || zoomed || safeRatio >= 0.30f
        if (isStrong) {
            strongSignalCountSinceNotify++
            if (strongSignalCountSinceNotify >= STRONG_SIGNAL_NOTIFY_THRESHOLD) {
                strongSignalCountSinceNotify = 0
                onStrongSignalMutated()
            }
        }
    }

    suspend fun recordFindSimilar(filePath: String, parentPath: String) {
        if (filePath.isBlank()) return
        dao.recordFindSimilar(filePath = filePath, parentPath = parentPath, nowMs = clock())
        strongSignalCountSinceNotify = 0
        onStrongSignalMutated()
    }

    fun recordExposure(filePath: String, parentPath: String) {
        if (filePath.isBlank()) return
        synchronized(bufferLock) {
            pendingExposures[filePath] = parentPath
            if (pendingExposures.size >= MAX_PENDING_EXPOSURE_BATCH) {
                scheduledFlushJob?.cancel()
                scheduledFlushJob = scope.launch { flushNow() }
            } else if (scheduledFlushJob?.isActive != true) {
                scheduledFlushJob = scope.launch {
                    delay(flushDelayMs)
                    flushNow()
                }
            }
        }
    }

    suspend fun flushNow() {
        flushMutex.withLock {
            val batch = synchronized(bufferLock) {
                if (pendingExposures.isEmpty()) return
                pendingExposures.entries.map { it.key to it.value }.also {
                    pendingExposures.clear()
                }
            }
            dao.recordExposureBatch(batch, clock())
            if (dao.countAll() > maxRows) {
                dao.pruneOldestExposureOnly(pruneTargetRows)
            }
        }
    }

    suspend fun markDisliked(filePath: String, parentPath: String): Long {
        if (filePath.isBlank()) return 0L
        val now = clock()
        dao.setDisliked(filePath = filePath, parentPath = parentPath, dislikedAtMs = now)
        onStrongSignalMutated()
        return now
    }

    suspend fun undoDislike(filePath: String) {
        if (filePath.isBlank()) return
        dao.clearDisliked(filePath)
        onStrongSignalMutated()
    }

    suspend fun deleteForPaths(paths: List<String>) {
        if (paths.isEmpty()) return
        paths.chunked(500).forEach { dao.deleteByFilePaths(it) }
        onStrongSignalMutated()
    }

    suspend fun deleteForLibraryPrefix(prefix: String) {
        if (prefix.isBlank()) return
        dao.deleteByParentPathPrefix(prefix)
        onStrongSignalMutated()
    }

    suspend fun clearAll() {
        synchronized(bufferLock) {
            pendingExposures.clear()
            scheduledFlushJob?.cancel()
            scheduledFlushJob = null
        }
        strongSignalCountSinceNotify = 0
        dao.clearAll()
        onStrongSignalMutated()
    }

    companion object {
        const val MIN_VALID_DWELL_MS = 800L
        const val MAX_SINGLE_VISIT_DWELL_MS = 60_000L
        const val DEFAULT_FLUSH_DELAY_MS = 1_500L
        const val DEFAULT_MAX_ROWS = 50_000
        const val DEFAULT_PRUNE_TARGET_ROWS = 40_000
        const val MAX_PENDING_EXPOSURE_BATCH = 64
        const val STRONG_SIGNAL_NOTIFY_THRESHOLD = 3
    }
}
