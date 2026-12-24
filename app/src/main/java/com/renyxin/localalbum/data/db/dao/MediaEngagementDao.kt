package com.renyxin.localalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import com.renyxin.localalbum.data.db.entity.MediaEngagementSignalEntity

/**
 * 目录级探索曝光与点击统计聚合行（由 `album_snapshot_directories` 与互动信号表实时聚合）。
 */
data class DirectoryEngagementSummary(
    val directoryPath: String,
    val mediaCount: Int,
    val latestCapturedAtMs: Long,
    val totalExposures: Long,
    val totalOpens: Long,
    val lastExposedAtMs: Long,
)

@Dao
interface MediaEngagementDao {

    @Query(
        """
        INSERT INTO media_engagement_signals (
            filePath, parentPath, openCount, totalDwellMs, maxVideoWatchRatio, zoomCount,
            findSimilarCount, lastOpenedAtMs, exposureCount, lastExposedAtMs, dislikedAtMs
        ) VALUES (
            :filePath, :parentPath, 1, :dwellDeltaMs, :videoWatchRatio, :zoomDelta,
            0, :nowMs, 0, 0, 0
        )
        ON CONFLICT(filePath) DO UPDATE SET
            parentPath = excluded.parentPath,
            openCount = openCount + 1,
            totalDwellMs = totalDwellMs + :dwellDeltaMs,
            maxVideoWatchRatio = MAX(maxVideoWatchRatio, :videoWatchRatio),
            zoomCount = zoomCount + :zoomDelta,
            lastOpenedAtMs = MAX(lastOpenedAtMs, :nowMs)
        """,
    )
    suspend fun recordOpenVisitRaw(
        filePath: String,
        parentPath: String,
        dwellDeltaMs: Long,
        videoWatchRatio: Float,
        zoomDelta: Int,
        nowMs: Long,
    )

    suspend fun recordOpenVisit(
        filePath: String,
        parentPath: String,
        dwellDeltaMs: Long,
        videoWatchRatio: Float,
        zoomed: Boolean,
        nowMs: Long,
    ) {
        recordOpenVisitRaw(
            filePath = filePath,
            parentPath = parentPath,
            dwellDeltaMs = dwellDeltaMs.coerceAtLeast(0L),
            videoWatchRatio = videoWatchRatio.coerceIn(0f, 1f),
            zoomDelta = if (zoomed) 1 else 0,
            nowMs = nowMs,
        )
    }

    @Query(
        """
        INSERT INTO media_engagement_signals (
            filePath, parentPath, openCount, totalDwellMs, maxVideoWatchRatio, zoomCount,
            findSimilarCount, lastOpenedAtMs, exposureCount, lastExposedAtMs, dislikedAtMs
        ) VALUES (
            :filePath, :parentPath, 0, 0, 0, 0,
            1, :nowMs, 0, 0, 0
        )
        ON CONFLICT(filePath) DO UPDATE SET
            parentPath = excluded.parentPath,
            findSimilarCount = findSimilarCount + 1,
            lastOpenedAtMs = MAX(lastOpenedAtMs, :nowMs)
        """,
    )
    suspend fun recordFindSimilar(
        filePath: String,
        parentPath: String,
        nowMs: Long,
    )

    @Query(
        """
        INSERT INTO media_engagement_signals (
            filePath, parentPath, openCount, totalDwellMs, maxVideoWatchRatio, zoomCount,
            findSimilarCount, lastOpenedAtMs, exposureCount, lastExposedAtMs, dislikedAtMs
        ) VALUES (
            :filePath, :parentPath, 0, 0, 0, 0,
            0, 0, 1, :nowMs, 0
        )
        ON CONFLICT(filePath) DO UPDATE SET
            parentPath = excluded.parentPath,
            exposureCount = exposureCount + 1,
            lastExposedAtMs = MAX(lastExposedAtMs, :nowMs)
        """,
    )
    suspend fun recordExposureSingle(
        filePath: String,
        parentPath: String,
        nowMs: Long,
    )

    @Transaction
    suspend fun recordExposureBatch(items: List<Pair<String, String>>, nowMs: Long) {
        if (items.isEmpty()) return
        for ((filePath, parentPath) in items) {
            if (filePath.isBlank()) continue
            recordExposureSingle(filePath, parentPath, nowMs)
        }
    }

    @Query(
        """
        INSERT INTO media_engagement_signals (
            filePath, parentPath, openCount, totalDwellMs, maxVideoWatchRatio, zoomCount,
            findSimilarCount, lastOpenedAtMs, exposureCount, lastExposedAtMs, dislikedAtMs
        ) VALUES (
            :filePath, :parentPath, 0, 0, 0, 0,
            0, 0, 0, 0, :dislikedAtMs
        )
        ON CONFLICT(filePath) DO UPDATE SET
            parentPath = excluded.parentPath,
            dislikedAtMs = :dislikedAtMs
        """,
    )
    suspend fun setDisliked(
        filePath: String,
        parentPath: String,
        dislikedAtMs: Long,
    )

    @Query("UPDATE media_engagement_signals SET dislikedAtMs = 0 WHERE filePath = :filePath")
    suspend fun clearDisliked(filePath: String)

    @Query("SELECT * FROM media_engagement_signals WHERE lastOpenedAtMs > 0 AND dislikedAtMs = 0 ORDER BY lastOpenedAtMs DESC LIMIT :limit")
    suspend fun getRecentOpened(limit: Int): List<MediaEngagementSignalEntity>

    @Query(
        """
        SELECT * FROM media_engagement_signals
        WHERE dislikedAtMs = 0
          AND (totalDwellMs >= 3000 OR zoomCount > 0 OR maxVideoWatchRatio >= 0.30 OR findSimilarCount > 0 OR openCount > 0)
        ORDER BY (
            (CASE WHEN totalDwellMs >= 3000 THEN MIN(totalDwellMs / 15000.0, 2.0) * 1.5 ELSE 0 END) +
            (CASE WHEN zoomCount > 0 THEN 0.8 ELSE 0 END) +
            (CASE WHEN maxVideoWatchRatio >= 0.30 THEN maxVideoWatchRatio * 1.8 ELSE 0 END) +
            findSimilarCount * 1.6 +
            MIN(openCount, 3) * 0.4
        ) DESC, lastOpenedAtMs DESC
        LIMIT :limit
        """,
    )
    suspend fun getStrongPositive(limit: Int): List<MediaEngagementSignalEntity>

    @Query("SELECT * FROM media_engagement_signals WHERE dislikedAtMs >= :sinceMs ORDER BY dislikedAtMs DESC LIMIT :limit")
    suspend fun getDislikedSince(sinceMs: Long, limit: Int): List<MediaEngagementSignalEntity>

    @Query("SELECT * FROM media_engagement_signals WHERE filePath IN (:paths)")
    suspend fun getByFilePaths(paths: List<String>): List<MediaEngagementSignalEntity>

    @Query(
        """
        SELECT
            d.directoryPath AS directoryPath,
            d.mediaCount AS mediaCount,
            d.latestCapturedAtMs AS latestCapturedAtMs,
            COALESCE(e.totalExposures, 0) AS totalExposures,
            COALESCE(e.totalOpens, 0) AS totalOpens,
            COALESCE(e.lastExposedAtMs, 0) AS lastExposedAtMs
        FROM album_snapshot_directories d
        LEFT JOIN (
            SELECT
                parentPath,
                SUM(exposureCount) AS totalExposures,
                SUM(openCount) AS totalOpens,
                MAX(lastExposedAtMs) AS lastExposedAtMs
            FROM media_engagement_signals
            GROUP BY parentPath
        ) e ON e.parentPath = d.directoryPath
        WHERE d.mediaCount > 0
        """,
    )
    suspend fun getDirectoryEngagementSummaries(): List<DirectoryEngagementSummary>

    @Query("SELECT COUNT(*) FROM media_engagement_signals")
    suspend fun countAll(): Int

    @Query(
        """
        SELECT filePath FROM media_engagement_signals
        WHERE openCount = 0 AND findSimilarCount = 0 AND dislikedAtMs = 0
        ORDER BY lastExposedAtMs ASC
        LIMIT :limit
        """,
    )
    suspend fun getOldestExposureOnlyPaths(limit: Int): List<String>

    @Query("DELETE FROM media_engagement_signals WHERE filePath IN (:paths)")
    @Transaction
    suspend fun deleteByFilePaths(paths: List<String>)

    @Query("DELETE FROM media_engagement_signals WHERE parentPath = :prefix OR parentPath LIKE :prefix || '/%'")
    suspend fun deleteByParentPathPrefix(prefix: String)

    @Query("DELETE FROM media_engagement_signals")
    suspend fun clearAll()

    @Transaction
    suspend fun pruneOldestExposureOnly(targetMaxRows: Int): Int {
        val total = countAll()
        val excess = total - targetMaxRows
        if (excess <= 0) return 0
        var deleted = 0
        var remaining = excess
        while (remaining > 0) {
            val batchSize = minOf(remaining, 500)
            val stalePaths = getOldestExposureOnlyPaths(batchSize)
            if (stalePaths.isEmpty()) break
            deleteByFilePaths(stalePaths)
            deleted += stalePaths.size
            remaining -= stalePaths.size
        }
        return deleted
    }
}
