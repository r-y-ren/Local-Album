package com.renyxin.localalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.renyxin.localalbum.data.db.entity.FaceEntity
import kotlinx.coroutines.flow.Flow

/**
 * 人脸数据访问对象（Phase 3.3 人脸聚类）。
 *
 * 提供人脸记录的增删改查，以及按聚类分组查询的能力。
 */
@Dao
interface FaceDao {

    // ---- 插入 ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    @Transaction
    suspend fun insertFaces(faces: List<FaceEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFace(face: FaceEntity): Long

    // ---- 删除 ----

    @Query("DELETE FROM faces WHERE filePath = :filePath")
    suspend fun deleteByFilePath(filePath: String)

    @Query("DELETE FROM faces WHERE filePath IN (:filePaths)")
    @Transaction
    suspend fun deleteByFilePaths(filePaths: List<String>)

    @Query("DELETE FROM faces")
    @Transaction
    suspend fun clearAll()

    // ---- 查询 ----

    /** 仅供 DatabaseExporter 历史单 JSON 兼容导出，运行时路径禁止调用。 */
    @Deprecated("Legacy single-JSON export only; use keyset paging for bounded export")
    @Query("SELECT * FROM faces")
    suspend fun getAllForLegacyExport(): List<FaceEntity>

    @Query("SELECT * FROM faces ORDER BY faceId LIMIT :limit OFFSET :offset")
    suspend fun getPaged(limit: Int, offset: Int): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE faceId > :afterId ORDER BY faceId LIMIT :limit")
    suspend fun getPagedAfter(afterId: Long, limit: Int): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE filePath = :filePath")
    suspend fun getByFilePath(filePath: String): List<FaceEntity>

    /** 仅读取当前分析批次的人脸，用于首次建立小范围人物簇。 */
    @Query("SELECT * FROM faces WHERE filePath IN (:filePaths)")
    suspend fun getByFilePaths(filePaths: List<String>): List<FaceEntity>

    /** 维护专用：按 faceId keyset 有界读取已有聚类，禁止 getAll/全量 DBSCAN。 */
    @Query("""
        SELECT * FROM faces
        WHERE faceId > :afterId AND clusterId IS NOT NULL AND clusterId NOT LIKE 'pending:%'
        ORDER BY faceId LIMIT :limit
    """)
    suspend fun getClusteredAfter(afterId: Long, limit: Int): List<FaceEntity>

    /** 按 faceId keyset 有界读取尚未分配聚类且所属媒体在线未回收的人脸（如 PC 伴侣导入的未聚类人脸）。 */
    @Query("""
        SELECT f.* FROM faces f
        CROSS JOIN media_items m ON m.filePath = f.filePath
        WHERE f.faceId > :afterId
          AND (f.clusterId IS NULL OR f.clusterId LIKE 'pending:%')
          AND m.isTrashed = 0 AND m.isOnline = 1
        ORDER BY f.faceId ASC LIMIT :limit
    """)
    suspend fun getUnclusteredOnlineAfter(afterId: Long, limit: Int): List<FaceEntity>

    /** 统计当前在线未回收且尚未分配稳定聚类的人脸数量。 */
    @Query("""
        SELECT COUNT(*) FROM faces f
        INNER JOIN media_items m ON m.filePath = f.filePath AND m.isTrashed = 0 AND m.isOnline = 1
        WHERE f.clusterId IS NULL OR f.clusterId LIKE 'pending:%'
    """)
    suspend fun countUnclusteredOnlineFaces(): Int

    /** 维护专用：pending 也按稳定 keyset 分批，供原型两阶段归并。 */
    @Query("SELECT * FROM faces WHERE faceId > :afterId ORDER BY faceId LIMIT :limit")
    suspend fun getMaintenanceBatchAfter(afterId: Long, limit: Int): List<FaceEntity>

    @Query("""
        SELECT f.* FROM faces f
        INNER JOIN media_items m ON m.filePath = f.filePath AND m.isTrashed = 0 AND m.isOnline = 1
        WHERE f.clusterId = :clusterId
        ORDER BY f.detectedAtMs DESC
    """)
    suspend fun getByCluster(clusterId: String): List<FaceEntity>

    @Query("""
        SELECT f.* FROM faces f
        INNER JOIN media_items m ON m.filePath = f.filePath AND m.isTrashed = 0 AND m.isOnline = 1
        WHERE f.clusterId = :clusterId
        ORDER BY f.detectedAtMs DESC
    """)
    fun getByClusterFlow(clusterId: String): Flow<List<FaceEntity>>

    /**
     * 查询所有非空 clusterId（去重），用于人脸相册分组展示。
     */
    @Query("""
        SELECT DISTINCT f.clusterId FROM faces f
        INNER JOIN media_items m ON m.filePath = f.filePath AND m.isTrashed = 0 AND m.isOnline = 1
        WHERE f.clusterId IS NOT NULL AND f.clusterId NOT LIKE 'pending:%'
    """)
    suspend fun getClusterIds(): List<String>

    /**
     * 查询每个可见聚类的代表信息（clusterId + 去重后的照片数量 + 最佳人脸头像路径）。
     * - 优先选取已裁剪人脸头像且人脸框面积最大的代表图（避免全身远景糊脸）；
     * - 自动过滤回收站照片（media_items.isTrashed = 0）、离线外置卷（media_items.isOnline = 1）与状态为 HIDDEN 的已隐藏人物。
     */
    @Query("""
        SELECT f1.clusterId, COUNT(DISTINCT f1.filePath) AS faceCount,
               (SELECT f2.thumbnailPath FROM faces f2
                 INNER JOIN media_items m2 ON m2.filePath = f2.filePath AND m2.isTrashed = 0 AND m2.isOnline = 1
                 WHERE f2.clusterId = f1.clusterId
                 ORDER BY CASE WHEN (f2.thumbnailPath IS NOT NULL AND f2.thumbnailPath != f2.filePath) OR (f2.faceKey IS NOT NULL AND f2.faceKey != '') THEN 0 ELSE 1 END ASC,
                          (f2.boxRight - f2.boxLeft) * (f2.boxBottom - f2.boxTop) DESC,
                          f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1) AS representativeThumb,
               (SELECT f2.faceKey FROM faces f2
                 INNER JOIN media_items m2 ON m2.filePath = f2.filePath AND m2.isTrashed = 0 AND m2.isOnline = 1
                 WHERE f2.clusterId = f1.clusterId
                 ORDER BY CASE WHEN (f2.thumbnailPath IS NOT NULL AND f2.thumbnailPath != f2.filePath) OR (f2.faceKey IS NOT NULL AND f2.faceKey != '') THEN 0 ELSE 1 END ASC,
                          (f2.boxRight - f2.boxLeft) * (f2.boxBottom - f2.boxTop) DESC,
                          f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1) AS representativeFaceKey,
               (SELECT f2.filePath FROM faces f2
                 INNER JOIN media_items m2 ON m2.filePath = f2.filePath AND m2.isTrashed = 0 AND m2.isOnline = 1
                 WHERE f2.clusterId = f1.clusterId
                 ORDER BY CASE WHEN (f2.thumbnailPath IS NOT NULL AND f2.thumbnailPath != f2.filePath) OR (f2.faceKey IS NOT NULL AND f2.faceKey != '') THEN 0 ELSE 1 END ASC,
                          (f2.boxRight - f2.boxLeft) * (f2.boxBottom - f2.boxTop) DESC,
                          f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1) AS representativeFilePath,
               COALESCE(
                 (SELECT meta.personName FROM face_cluster_meta meta
                   WHERE meta.clusterId = f1.clusterId AND meta.personName IS NOT NULL
                   ORDER BY meta.generation DESC LIMIT 1),
                 (SELECT f3.personName FROM faces f3
                   WHERE f3.clusterId = f1.clusterId AND f3.personName IS NOT NULL
                   LIMIT 1)
               ) AS personName,
               COALESCE(
                 (SELECT meta.clusterUuid FROM face_cluster_meta meta
                   WHERE meta.clusterId = f1.clusterId AND meta.clusterUuid IS NOT NULL AND meta.clusterUuid != ''
                   ORDER BY meta.generation DESC LIMIT 1),
                 NULLIF(f1.clusterUuid, ''),
                 'clu-' || f1.clusterId
               ) AS clusterUuid
        FROM faces f1
        INNER JOIN media_items m ON m.filePath = f1.filePath AND m.isTrashed = 0 AND m.isOnline = 1
        WHERE f1.clusterId IS NOT NULL AND f1.clusterId NOT LIKE 'pending:%'
          AND NOT EXISTS (
            SELECT 1 FROM face_cluster_meta hm
            WHERE hm.clusterId = f1.clusterId
              AND hm.status = 'HIDDEN'
              AND hm.generation = (SELECT MAX(m2.generation) FROM face_cluster_meta m2 WHERE m2.clusterId = f1.clusterId)
          )
        GROUP BY f1.clusterId
        ORDER BY faceCount DESC, f1.clusterId ASC
    """)
    suspend fun getClusterSummaries(): List<FaceClusterSummary>

    /**
     * 查询每个可见聚类的代表信息（Flow 版本，用于 UI 实时更新）。
     */
    @Query("""
        SELECT f1.clusterId, COUNT(DISTINCT f1.filePath) AS faceCount,
               (SELECT f2.thumbnailPath FROM faces f2
                 INNER JOIN media_items m2 ON m2.filePath = f2.filePath AND m2.isTrashed = 0 AND m2.isOnline = 1
                 WHERE f2.clusterId = f1.clusterId
                 ORDER BY CASE WHEN (f2.thumbnailPath IS NOT NULL AND f2.thumbnailPath != f2.filePath) OR (f2.faceKey IS NOT NULL AND f2.faceKey != '') THEN 0 ELSE 1 END ASC,
                          (f2.boxRight - f2.boxLeft) * (f2.boxBottom - f2.boxTop) DESC,
                          f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1) AS representativeThumb,
               (SELECT f2.faceKey FROM faces f2
                 INNER JOIN media_items m2 ON m2.filePath = f2.filePath AND m2.isTrashed = 0 AND m2.isOnline = 1
                 WHERE f2.clusterId = f1.clusterId
                 ORDER BY CASE WHEN (f2.thumbnailPath IS NOT NULL AND f2.thumbnailPath != f2.filePath) OR (f2.faceKey IS NOT NULL AND f2.faceKey != '') THEN 0 ELSE 1 END ASC,
                          (f2.boxRight - f2.boxLeft) * (f2.boxBottom - f2.boxTop) DESC,
                          f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1) AS representativeFaceKey,
               (SELECT f2.filePath FROM faces f2
                 INNER JOIN media_items m2 ON m2.filePath = f2.filePath AND m2.isTrashed = 0 AND m2.isOnline = 1
                 WHERE f2.clusterId = f1.clusterId
                 ORDER BY CASE WHEN (f2.thumbnailPath IS NOT NULL AND f2.thumbnailPath != f2.filePath) OR (f2.faceKey IS NOT NULL AND f2.faceKey != '') THEN 0 ELSE 1 END ASC,
                          (f2.boxRight - f2.boxLeft) * (f2.boxBottom - f2.boxTop) DESC,
                          f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1) AS representativeFilePath,
               COALESCE(
                 (SELECT meta.personName FROM face_cluster_meta meta
                   WHERE meta.clusterId = f1.clusterId AND meta.personName IS NOT NULL
                   ORDER BY meta.generation DESC LIMIT 1),
                 (SELECT f3.personName FROM faces f3
                   WHERE f3.clusterId = f1.clusterId AND f3.personName IS NOT NULL
                   LIMIT 1)
               ) AS personName,
               COALESCE(
                 (SELECT meta.clusterUuid FROM face_cluster_meta meta
                   WHERE meta.clusterId = f1.clusterId AND meta.clusterUuid IS NOT NULL AND meta.clusterUuid != ''
                   ORDER BY meta.generation DESC LIMIT 1),
                 NULLIF(f1.clusterUuid, ''),
                 'clu-' || f1.clusterId
               ) AS clusterUuid
        FROM faces f1
        INNER JOIN media_items m ON m.filePath = f1.filePath AND m.isTrashed = 0 AND m.isOnline = 1
        WHERE f1.clusterId IS NOT NULL AND f1.clusterId NOT LIKE 'pending:%'
          AND NOT EXISTS (
            SELECT 1 FROM face_cluster_meta hm
            WHERE hm.clusterId = f1.clusterId
              AND hm.status = 'HIDDEN'
              AND hm.generation = (SELECT MAX(m2.generation) FROM face_cluster_meta m2 WHERE m2.clusterId = f1.clusterId)
          )
        GROUP BY f1.clusterId
        ORDER BY faceCount DESC, f1.clusterId ASC
    """)
    fun getClusterSummariesFlow(): Flow<List<FaceClusterSummary>>

    /** 查询已隐藏人物聚类列表（供用户在人物页恢复显示）。 */
    @Query("""
        SELECT f1.clusterId, COUNT(DISTINCT f1.filePath) AS faceCount,
               (SELECT f2.thumbnailPath FROM faces f2
                 INNER JOIN media_items m2 ON m2.filePath = f2.filePath AND m2.isTrashed = 0 AND m2.isOnline = 1
                 WHERE f2.clusterId = f1.clusterId
                 ORDER BY CASE WHEN (f2.thumbnailPath IS NOT NULL AND f2.thumbnailPath != f2.filePath) OR (f2.faceKey IS NOT NULL AND f2.faceKey != '') THEN 0 ELSE 1 END ASC,
                          (f2.boxRight - f2.boxLeft) * (f2.boxBottom - f2.boxTop) DESC,
                          f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1) AS representativeThumb,
               (SELECT f2.faceKey FROM faces f2
                 INNER JOIN media_items m2 ON m2.filePath = f2.filePath AND m2.isTrashed = 0 AND m2.isOnline = 1
                 WHERE f2.clusterId = f1.clusterId
                 ORDER BY CASE WHEN (f2.thumbnailPath IS NOT NULL AND f2.thumbnailPath != f2.filePath) OR (f2.faceKey IS NOT NULL AND f2.faceKey != '') THEN 0 ELSE 1 END ASC,
                          (f2.boxRight - f2.boxLeft) * (f2.boxBottom - f2.boxTop) DESC,
                          f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1) AS representativeFaceKey,
               (SELECT f2.filePath FROM faces f2
                 INNER JOIN media_items m2 ON m2.filePath = f2.filePath AND m2.isTrashed = 0 AND m2.isOnline = 1
                 WHERE f2.clusterId = f1.clusterId
                 ORDER BY CASE WHEN (f2.thumbnailPath IS NOT NULL AND f2.thumbnailPath != f2.filePath) OR (f2.faceKey IS NOT NULL AND f2.faceKey != '') THEN 0 ELSE 1 END ASC,
                          (f2.boxRight - f2.boxLeft) * (f2.boxBottom - f2.boxTop) DESC,
                          f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1) AS representativeFilePath,
               COALESCE(
                 (SELECT meta.personName FROM face_cluster_meta meta
                   WHERE meta.clusterId = f1.clusterId AND meta.personName IS NOT NULL
                   ORDER BY meta.generation DESC LIMIT 1),
                 (SELECT f3.personName FROM faces f3
                   WHERE f3.clusterId = f1.clusterId AND f3.personName IS NOT NULL
                   LIMIT 1)
               ) AS personName,
               COALESCE(
                 (SELECT meta.clusterUuid FROM face_cluster_meta meta
                   WHERE meta.clusterId = f1.clusterId AND meta.clusterUuid IS NOT NULL AND meta.clusterUuid != ''
                   ORDER BY meta.generation DESC LIMIT 1),
                 NULLIF(f1.clusterUuid, ''),
                 'clu-' || f1.clusterId
               ) AS clusterUuid
        FROM faces f1
        INNER JOIN media_items m ON m.filePath = f1.filePath AND m.isTrashed = 0 AND m.isOnline = 1
        WHERE f1.clusterId IS NOT NULL AND f1.clusterId NOT LIKE 'pending:%'
          AND EXISTS (
            SELECT 1 FROM face_cluster_meta hm
            WHERE hm.clusterId = f1.clusterId
              AND hm.status = 'HIDDEN'
              AND hm.generation = (SELECT MAX(m2.generation) FROM face_cluster_meta m2 WHERE m2.clusterId = f1.clusterId)
          )
        GROUP BY f1.clusterId
        ORDER BY faceCount DESC, f1.clusterId ASC
    """)
    fun getHiddenClusterSummariesFlow(): Flow<List<FaceClusterSummary>>

    /** 查询单张照片中检测到的所有人物（用于查看器信息面板显示人物头像与姓名）。 */
    @Query("""
        SELECT f.faceId, f.clusterId, f.thumbnailPath, f.faceKey, f.boxLeft, f.boxTop, f.boxRight, f.boxBottom,
               COALESCE(
                 (SELECT meta.personName FROM face_cluster_meta meta
                   WHERE meta.clusterId = f.clusterId AND meta.personName IS NOT NULL
                   ORDER BY meta.generation DESC LIMIT 1),
                 f.personName
               ) AS personName
        FROM faces f
        WHERE f.filePath = :filePath
        ORDER BY (f.boxRight - f.boxLeft) * (f.boxBottom - f.boxTop) DESC
    """)
    suspend fun getFacesForPhoto(filePath: String): List<PhotoFaceRow>

    @Query("SELECT DISTINCT filePath FROM faces WHERE clusterId = :clusterId")
    suspend fun getFilePathsForCluster(clusterId: String): List<String>

    @Query("SELECT personName FROM faces WHERE clusterId = :clusterId AND personName IS NOT NULL AND personName != '' LIMIT 1")
    suspend fun getPersonNameForCluster(clusterId: String): String?

    @Query("""
        SELECT clusterId FROM faces
        WHERE filePath = :filePath AND clusterId IS NOT NULL AND clusterId NOT LIKE 'pending:%'
        ORDER BY (boxRight - boxLeft) * (boxBottom - boxTop) DESC LIMIT 1
    """)
    suspend fun getRemainingClusterIdForPhoto(filePath: String): String?

    /** 单行聚合统计；faces / media_items 变更后由 Room 自动重新发射，且自动排除回收站及离线照片。 */
    @Query("""
        SELECT COUNT(*) AS totalFaces,
               COALESCE(SUM(CASE WHEN f.clusterId IS NOT NULL AND f.clusterId NOT LIKE 'pending:%'
                                 THEN 1 ELSE 0 END), 0) AS clusteredFaces,
               COUNT(DISTINCT CASE WHEN f.clusterId IS NOT NULL AND f.clusterId NOT LIKE 'pending:%'
                                   THEN f.clusterId ELSE NULL END) AS clusterCount
        FROM faces f
        INNER JOIN media_items m ON m.filePath = f.filePath AND m.isTrashed = 0 AND m.isOnline = 1
    """)
    fun getStatsFlow(): Flow<FaceStatsSummary>

    // ---- 更新 ----

    @Query("UPDATE faces SET clusterId = :clusterId WHERE faceId IN (:faceIds)")
    @Transaction
    suspend fun updateClusterIds(faceIds: List<Long>, clusterId: String)

    /** 增量人脸归类：按本批文件路径写入同一聚类 ID，避免回读所有人脸 ID。 */
    @Query("UPDATE faces SET clusterId = :clusterId WHERE filePath IN (:filePaths)")
    @Transaction
    suspend fun updateClusterIdsByFilePaths(filePaths: List<String>, clusterId: String)

    @Query("UPDATE faces SET clusterId = :clusterId WHERE faceId = :faceId")
    suspend fun updateClusterId(faceId: Long, clusterId: String)

    @Query("UPDATE faces SET clusterId = :targetClusterId WHERE clusterId = :sourceClusterId")
    suspend fun reassignCluster(sourceClusterId: String, targetClusterId: String)

    @Query("UPDATE faces SET clusterId = NULL, personName = NULL WHERE clusterId = :clusterId AND filePath = :filePath")
    suspend fun removePhotoFromCluster(clusterId: String, filePath: String)

    @Query("UPDATE faces SET clusterId = NULL")
    suspend fun clearAllClusterIds()

    @Query("UPDATE faces SET personName = :name WHERE clusterId = :clusterId")
    suspend fun setPersonName(clusterId: String, name: String?)

    // ---- 统计 ----

    @Query("SELECT COUNT(*) FROM faces")
    suspend fun getCount(): Int

    @Query("""
        SELECT COUNT(*) FROM faces f
        INNER JOIN media_items m ON m.filePath = f.filePath AND m.isTrashed = 0 AND m.isOnline = 1
        WHERE f.clusterId IS NOT NULL AND f.clusterId NOT LIKE 'pending:%'
    """)
    suspend fun getClusteredCount(): Int

    @Query("""
        SELECT COUNT(DISTINCT f.clusterId) FROM faces f
        INNER JOIN media_items m ON m.filePath = f.filePath AND m.isTrashed = 0 AND m.isOnline = 1
        WHERE f.clusterId IS NOT NULL AND f.clusterId NOT LIKE 'pending:%'
    """)
    suspend fun getClusterCount(): Int

    @Query("""
        SELECT f.faceId AS faceId, f.thumbnailPath AS thumbnailPath
        FROM faces f
        CROSS JOIN media_items m ON m.filePath = f.filePath
        WHERE f.faceId > :afterFaceId
          AND f.thumbnailPath IS NOT NULL
          AND f.thumbnailPath != ''
          AND m.libraryId = :libraryId
          AND m.isTrashed = 0
          AND m.isOnline = 1
        ORDER BY f.faceId ASC
        LIMIT :limit
    """)
    suspend fun getExternalFaceThumbRowsAfter(
        libraryId: String,
        afterFaceId: Long,
        limit: Int,
    ): List<ExternalFaceThumbRow>
}

/** 后台预热外置库人脸头像所需的 keyset 游标投影（强制走 faces 主键有序扫描）。 */
data class ExternalFaceThumbRow(
    val faceId: Long,
    val thumbnailPath: String,
)

/** 人脸聚类摘要，用于人脸相册分组展示。 */
data class FaceClusterSummary(
    val clusterId: String,
    val faceCount: Int,
    val representativeThumb: String?,
    val representativeFilePath: String?,
    val personName: String? = null,
    val clusterUuid: String? = null,
    val representativeFaceKey: String? = null,
)

/** 人物页统计聚合 DTO。 */
data class FaceStatsSummary(
    val totalFaces: Int,
    val clusteredFaces: Int,
    val clusterCount: Int,
)

/** 单张照片内检测到的人物展示行（供查看器信息面板展示）。 */
data class PhotoFaceRow(
    val faceId: Long,
    val clusterId: String?,
    val thumbnailPath: String?,
    val boxLeft: Float,
    val boxTop: Float,
    val boxRight: Float,
    val boxBottom: Float,
    val personName: String?,
    val faceKey: String? = null,
)
