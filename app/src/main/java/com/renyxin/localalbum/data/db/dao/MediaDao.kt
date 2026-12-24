package com.renyxin.localalbum.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.sqlite.db.SupportSQLiteQuery
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MediaDao {
    // ---- 基础查询 ----
    /**
     * 仅供 DatabaseExporter 的历史单 JSON 格式兼容导出。
     * 新备份和应用运行路径必须使用分页接口，禁止扩散此全量读取边界。
     */
    @Deprecated("Legacy single-JSON export only; use getExportPageAfter for bounded export")
    @Query("SELECT * FROM media_items WHERE isTrashed = 0 ORDER BY capturedAtMs DESC")
    suspend fun getAllForLegacyExport(): List<MediaEntity>

    // ---- 分页查询 (Paging 3 支持) ----
    @Query("SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 ORDER BY capturedAtMs DESC LIMIT :limit OFFSET :offset")
    suspend fun getPaged(limit: Int, offset: Int): List<MediaEntity>

    /** P2-A 备份稳定 keyset；包含回收站记录，避免恢复后丢失用户状态。 */
    @Query("SELECT * FROM media_items WHERE :afterPath IS NULL OR filePath > :afterPath ORDER BY filePath LIMIT :limit")
    suspend fun getExportPageAfter(afterPath: String?, limit: Int): List<MediaEntity>

    /**
     * 完全重复维护的有界 keyset 输入。
     * SQL 先按 fileSize 聚合排除不可能重复的文件，再返回有限轻量行；不读取整库路径或实体。
     */
    @Query("""
        SELECT filePath, fileSize, qualityScore, modifiedAtMs
        FROM media_items
        WHERE isTrashed = 0 AND isOnline = 1 AND libraryId IS NULL AND fileSize > 0
          AND fileSize IN (
              SELECT fileSize FROM media_items
              WHERE isTrashed = 0 AND isOnline = 1 AND libraryId IS NULL AND fileSize > 0
              GROUP BY fileSize HAVING COUNT(*) >= 2
          )
          AND (:afterPath IS NULL OR filePath > :afterPath)
        ORDER BY filePath ASC LIMIT :limit
    """)
    suspend fun getDuplicateCandidatesAfter(afterPath: String?, limit: Int): List<DuplicateCandidate>

    // ---- Paging 3 PagingSource (Room 原生分页) ----
    @Query(
        """SELECT * FROM media_items m
           WHERE m.isTrashed = 0
             AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
                 SELECT 1 FROM library_volumes v
                 WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
             )))
           ORDER BY m.capturedAtMs DESC, m.filePath ASC""",
    )
    fun pagingSource(includeOfflineExternal: Boolean = false): PagingSource<Int, MediaEntity>

    /** 目录、类型和有限排序均由类型安全查询模型映射为受观察的 SQL。 */
    @RawQuery(observedEntities = [MediaEntity::class])
    fun directoryPagingSource(query: SupportSQLiteQuery): PagingSource<Int, MediaEntity>

    /** P1-A + Phase 8 + 统一标签：关键词、自定义多标签（AND/OR）、类型、日期、机型、内容域与 AIGC 筛选全部下推 SQL。 */
    @Query("""
        SELECT m.* FROM media_items m
        WHERE m.isTrashed = 0
          AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM library_volumes v
              WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
          )))
          AND (
              m.filePath IN (SELECT filePath FROM media_items_fts WHERE media_items_fts MATCH :ftsQuery)
              OR (:tagKeyword IS NOT NULL AND :tagKeyword != '' AND EXISTS (
                  SELECT 1 FROM media_tag_refs tr
                  INNER JOIN user_tags ut ON ut.tagId = tr.tagId
                  WHERE tr.filePath = m.filePath AND ut.isDeleted = 0 AND ut.normalizedName LIKE '%' || :tagKeyword || '%' ESCAPE '\'
              ))
          )
          AND (:mediaType IS NULL OR m.mediaType = :mediaType)
          AND (:startMs IS NULL OR m.capturedAtMs >= :startMs)
          AND (:endMs IS NULL OR m.capturedAtMs <= :endMs)
          AND (:model IS NULL OR m.model = :model)
          AND (:mediaDomain IS NULL OR m.mediaDomain = :mediaDomain)
          AND (:aigcModel IS NULL OR m.aigcModel = :aigcModel)
          AND (:onlyAigc = 0 OR (m.aigcModel IS NOT NULL AND m.aigcModel != '') OR (m.aigcPrompt IS NOT NULL AND m.aigcPrompt != ''))
          AND (:onlyFavorite = 0 OR m.isFavorite = 1)
          AND (:excludeScreenshotsAndDocs = 0 OR m.mediaDomain IS NULL OR m.mediaDomain NOT IN ('screenshot', 'document'))
          AND (:sourceScope = 'ALL'
               OR (:sourceScope = 'LOCAL_ONLY' AND m.libraryId IS NULL)
               OR (:sourceScope = 'EXTERNAL_ONLY' AND m.libraryId IS NOT NULL))
          AND (:hasTags = 0 OR (
              SELECT COUNT(DISTINCT tr2.tagId) FROM media_tag_refs tr2
              INNER JOIN user_tags ut2 ON ut2.tagId = tr2.tagId
              WHERE tr2.filePath = m.filePath AND ut2.isDeleted = 0 AND tr2.tagId IN (:tagIds)
          ) >= :requiredTagCount)
        ORDER BY m.capturedAtMs DESC, m.filePath ASC
    """)
    fun searchPagingSource(
        ftsQuery: String,
        mediaType: String?,
        startMs: Long?,
        endMs: Long?,
        model: String?,
        mediaDomain: String? = null,
        aigcModel: String? = null,
        onlyAigc: Boolean = false,
        onlyFavorite: Boolean = false,
        excludeScreenshotsAndDocs: Boolean = false,
        hasTags: Boolean = false,
        tagIds: List<Long> = listOf(-1L),
        requiredTagCount: Int = 1,
        tagKeyword: String? = null,
        sourceScope: String = "ALL",
        includeOfflineExternal: Boolean = false,
    ): PagingSource<Int, MediaEntity>

    /** 无关键词纯条件筛选 / 仅命中用户标签名（符号/emoji 等无 FTS token） / 主页统一标签时间线分页。 */
    @Query("""
        SELECT m.* FROM media_items m
        WHERE m.isTrashed = 0
          AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM library_volumes v
              WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
          )))
          AND (:tagKeyword IS NULL OR :tagKeyword = '' OR EXISTS (
              SELECT 1 FROM media_tag_refs tr
              INNER JOIN user_tags ut ON ut.tagId = tr.tagId
              WHERE tr.filePath = m.filePath AND ut.isDeleted = 0 AND ut.normalizedName LIKE '%' || :tagKeyword || '%' ESCAPE '\'
          ))
          AND (:mediaType IS NULL OR m.mediaType = :mediaType)
          AND (:startMs IS NULL OR m.capturedAtMs >= :startMs)
          AND (:endMs IS NULL OR m.capturedAtMs <= :endMs)
          AND (:model IS NULL OR m.model = :model)
          AND (:mediaDomain IS NULL OR m.mediaDomain = :mediaDomain)
          AND (:aigcModel IS NULL OR m.aigcModel = :aigcModel)
          AND (:onlyAigc = 0 OR (m.aigcModel IS NOT NULL AND m.aigcModel != '') OR (m.aigcPrompt IS NOT NULL AND m.aigcPrompt != ''))
          AND (:onlyFavorite = 0 OR m.isFavorite = 1)
          AND (:excludeScreenshotsAndDocs = 0 OR m.mediaDomain IS NULL OR m.mediaDomain NOT IN ('screenshot', 'document'))
          AND (:sourceScope = 'ALL'
               OR (:sourceScope = 'LOCAL_ONLY' AND m.libraryId IS NULL)
               OR (:sourceScope = 'EXTERNAL_ONLY' AND m.libraryId IS NOT NULL))
          AND (:hasTags = 0 OR (
              SELECT COUNT(DISTINCT tr2.tagId) FROM media_tag_refs tr2
              INNER JOIN user_tags ut2 ON ut2.tagId = tr2.tagId
              WHERE tr2.filePath = m.filePath AND ut2.isDeleted = 0 AND tr2.tagId IN (:tagIds)
          ) >= :requiredTagCount)
        ORDER BY m.capturedAtMs DESC, m.filePath ASC
    """)
    fun filteredSearchPagingSource(
        mediaType: String? = null,
        startMs: Long? = null,
        endMs: Long? = null,
        model: String? = null,
        mediaDomain: String? = null,
        aigcModel: String? = null,
        onlyAigc: Boolean = false,
        onlyFavorite: Boolean = false,
        excludeScreenshotsAndDocs: Boolean = false,
        hasTags: Boolean = false,
        tagIds: List<Long> = listOf(-1L),
        requiredTagCount: Int = 1,
        tagKeyword: String? = null,
        sourceScope: String = "ALL",
        includeOfflineExternal: Boolean = false,
    ): PagingSource<Int, MediaEntity>

    /** 混合检索（RRF）使用的有界 FTS4 Top-K 路径召回（上限由调用方控制）。 */
    @Query("""
        SELECT m.filePath FROM media_items m
        INNER JOIN media_items_fts f ON m.filePath = f.filePath
        WHERE media_items_fts MATCH :ftsQuery AND m.isTrashed = 0 AND m.isOnline = 1
        ORDER BY m.capturedAtMs DESC, m.filePath ASC
        LIMIT :limit
    """)
    suspend fun searchTopPathsByFts(ftsQuery: String, limit: Int): List<String>

    /** P1-A：回收站不再常驻完整实体 Flow。 */
    @Query("SELECT * FROM media_items WHERE isTrashed = 1 AND isOnline = 1 ORDER BY deletedAtMs DESC, filePath ASC")
    fun trashPagingSource(): PagingSource<Int, MediaEntity>

    /** P1-A + 多人合照：按 faces 表 EXISTS 过滤，使合照同时出现在每位出镜人物的相册中。 */
    @Query("""
        SELECT m.* FROM media_items m
        WHERE m.isTrashed = 0
          AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM library_volumes v
              WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
          )))
          AND EXISTS (SELECT 1 FROM faces f WHERE f.filePath = m.filePath AND f.clusterId = :clusterId)
        ORDER BY m.capturedAtMs DESC, m.filePath ASC
    """)
    fun faceClusterPagingSource(
        clusterId: String,
        includeOfflineExternal: Boolean = false,
    ): PagingSource<Int, MediaEntity>

    /** 查看器以初始媒体在稳定排序中的偏移作为 Paging initialKey。 */
    @Query(
        """SELECT COUNT(*) FROM media_items m
           WHERE m.isTrashed = 0
             AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
                 SELECT 1 FROM library_volumes v
                 WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
             )))
             AND (m.capturedAtMs > :capturedAtMs OR (m.capturedAtMs = :capturedAtMs AND m.filePath < :path))""",
    )
    suspend fun timelineOffset(
        capturedAtMs: Long,
        path: String,
        includeOfflineExternal: Boolean = false,
    ): Int

    @RawQuery
    suspend fun directoryOffset(query: SupportSQLiteQuery): Int

    @Query(
        """SELECT COUNT(*) FROM media_items m
           WHERE m.isTrashed = 0 AND m.isFavorite = 1
             AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
                 SELECT 1 FROM library_volumes v
                 WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
             )))
             AND (m.capturedAtMs > :capturedAtMs OR (m.capturedAtMs = :capturedAtMs AND m.filePath < :path))""",
    )
    suspend fun favoritesOffset(
        capturedAtMs: Long,
        path: String,
        includeOfflineExternal: Boolean = false,
    ): Int

    @Query("""
        SELECT COUNT(*) FROM media_items m
        WHERE m.isTrashed = 0
          AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM library_volumes v
              WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
          )))
          AND EXISTS (SELECT 1 FROM faces f WHERE f.filePath = m.filePath AND f.clusterId = :clusterId)
          AND (m.capturedAtMs > :capturedAtMs OR (m.capturedAtMs = :capturedAtMs AND m.filePath < :path))
    """)
    suspend fun faceClusterOffset(
        clusterId: String,
        capturedAtMs: Long,
        path: String,
        includeOfflineExternal: Boolean = false,
    ): Int

    @Query("""
        SELECT COUNT(*) FROM media_items m
        WHERE m.isTrashed = 0
          AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM library_volumes v
              WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
          )))
          AND (
              m.filePath IN (SELECT filePath FROM media_items_fts WHERE media_items_fts MATCH :ftsQuery)
              OR (:tagKeyword IS NOT NULL AND :tagKeyword != '' AND EXISTS (
                  SELECT 1 FROM media_tag_refs tr
                  INNER JOIN user_tags ut ON ut.tagId = tr.tagId
                  WHERE tr.filePath = m.filePath AND ut.isDeleted = 0 AND ut.normalizedName LIKE '%' || :tagKeyword || '%' ESCAPE '\'
              ))
          )
          AND (:mediaType IS NULL OR m.mediaType = :mediaType)
          AND (:startMs IS NULL OR m.capturedAtMs >= :startMs)
          AND (:endMs IS NULL OR m.capturedAtMs <= :endMs)
          AND (:model IS NULL OR m.model = :model)
          AND (:mediaDomain IS NULL OR m.mediaDomain = :mediaDomain)
          AND (:aigcModel IS NULL OR m.aigcModel = :aigcModel)
          AND (:onlyAigc = 0 OR (m.aigcModel IS NOT NULL AND m.aigcModel != '') OR (m.aigcPrompt IS NOT NULL AND m.aigcPrompt != ''))
          AND (:onlyFavorite = 0 OR m.isFavorite = 1)
          AND (:excludeScreenshotsAndDocs = 0 OR m.mediaDomain IS NULL OR m.mediaDomain NOT IN ('screenshot', 'document'))
          AND (:sourceScope = 'ALL'
               OR (:sourceScope = 'LOCAL_ONLY' AND m.libraryId IS NULL)
               OR (:sourceScope = 'EXTERNAL_ONLY' AND m.libraryId IS NOT NULL))
          AND (:hasTags = 0 OR (
              SELECT COUNT(DISTINCT tr2.tagId) FROM media_tag_refs tr2
              INNER JOIN user_tags ut2 ON ut2.tagId = tr2.tagId
              WHERE tr2.filePath = m.filePath AND ut2.isDeleted = 0 AND tr2.tagId IN (:tagIds)
          ) >= :requiredTagCount)
          AND (m.capturedAtMs > :capturedAtMs OR (m.capturedAtMs = :capturedAtMs AND m.filePath < :path))
    """)
    suspend fun searchOffset(
        ftsQuery: String,
        mediaType: String?,
        startMs: Long?,
        endMs: Long?,
        model: String?,
        capturedAtMs: Long,
        path: String,
        mediaDomain: String? = null,
        aigcModel: String? = null,
        onlyAigc: Boolean = false,
        onlyFavorite: Boolean = false,
        excludeScreenshotsAndDocs: Boolean = false,
        hasTags: Boolean = false,
        tagIds: List<Long> = listOf(-1L),
        requiredTagCount: Int = 1,
        tagKeyword: String? = null,
        sourceScope: String = "ALL",
        includeOfflineExternal: Boolean = false,
    ): Int

    @Query("""
        SELECT COUNT(*) FROM media_items m
        WHERE m.isTrashed = 0
          AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM library_volumes v
              WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
          )))
          AND (:tagKeyword IS NULL OR :tagKeyword = '' OR EXISTS (
              SELECT 1 FROM media_tag_refs tr
              INNER JOIN user_tags ut ON ut.tagId = tr.tagId
              WHERE tr.filePath = m.filePath AND ut.isDeleted = 0 AND ut.normalizedName LIKE '%' || :tagKeyword || '%' ESCAPE '\'
          ))
          AND (:mediaType IS NULL OR m.mediaType = :mediaType)
          AND (:startMs IS NULL OR m.capturedAtMs >= :startMs)
          AND (:endMs IS NULL OR m.capturedAtMs <= :endMs)
          AND (:model IS NULL OR m.model = :model)
          AND (:mediaDomain IS NULL OR m.mediaDomain = :mediaDomain)
          AND (:aigcModel IS NULL OR m.aigcModel = :aigcModel)
          AND (:onlyAigc = 0 OR (m.aigcModel IS NOT NULL AND m.aigcModel != '') OR (m.aigcPrompt IS NOT NULL AND m.aigcPrompt != ''))
          AND (:onlyFavorite = 0 OR m.isFavorite = 1)
          AND (:excludeScreenshotsAndDocs = 0 OR m.mediaDomain IS NULL OR m.mediaDomain NOT IN ('screenshot', 'document'))
          AND (:sourceScope = 'ALL'
               OR (:sourceScope = 'LOCAL_ONLY' AND m.libraryId IS NULL)
               OR (:sourceScope = 'EXTERNAL_ONLY' AND m.libraryId IS NOT NULL))
          AND (:hasTags = 0 OR (
              SELECT COUNT(DISTINCT tr2.tagId) FROM media_tag_refs tr2
              INNER JOIN user_tags ut2 ON ut2.tagId = tr2.tagId
              WHERE tr2.filePath = m.filePath AND ut2.isDeleted = 0 AND tr2.tagId IN (:tagIds)
          ) >= :requiredTagCount)
          AND (m.capturedAtMs > :capturedAtMs OR (m.capturedAtMs = :capturedAtMs AND m.filePath < :path))
    """)
    suspend fun filteredSearchOffset(
        mediaType: String?,
        startMs: Long?,
        endMs: Long?,
        model: String?,
        capturedAtMs: Long,
        path: String,
        mediaDomain: String? = null,
        aigcModel: String? = null,
        onlyAigc: Boolean = false,
        onlyFavorite: Boolean = false,
        excludeScreenshotsAndDocs: Boolean = false,
        hasTags: Boolean = false,
        tagIds: List<Long> = listOf(-1L),
        requiredTagCount: Int = 1,
        tagKeyword: String? = null,
        sourceScope: String = "ALL",
        includeOfflineExternal: Boolean = false,
    ): Int

    /** 搜索机型选项由数据库去重，不依赖当前结果窗口。 */
    @Query("SELECT DISTINCT model FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND model IS NOT NULL AND model != '' ORDER BY model LIMIT 50")
    suspend fun getDistinctModels(): List<String>

    /** 已提取的 AIGC 模型名去重列表（有界 Top-30），供搜索筛选栏展示。 */
    @Query("SELECT DISTINCT aigcModel FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND aigcModel IS NOT NULL AND aigcModel != '' ORDER BY aigcModel LIMIT 30")
    suspend fun getDistinctAigcModels(): List<String>

    /** 内容域实时聚合计数（有界 ≤ 10 行），供首页/搜索统一标签条隐藏 0 命中智能标签。 */
    data class DomainCount(
        val mediaDomain: String,
        val cnt: Int,
    )

    @Query("""
        SELECT mediaDomain, COUNT(*) AS cnt
        FROM media_items
        WHERE isTrashed = 0 AND isOnline = 1 AND mediaDomain IS NOT NULL AND mediaDomain != ''
        GROUP BY mediaDomain
    """)
    fun observeMediaDomainCounts(): Flow<List<DomainCount>>

    @Query("""
        SELECT COUNT(*) FROM media_items
        WHERE isTrashed = 0 AND isOnline = 1
          AND ((aigcModel IS NOT NULL AND aigcModel != '') OR (aigcPrompt IS NOT NULL AND aigcPrompt != ''))
    """)
    fun observeAigcCount(): Flow<Int>

    /** 按月聚合计数（几十年也仅百余行，完全有界），供主页时间线右侧年月快滚定位滑块计算精确跳转索引。 */
    data class MonthBucket(
        val yearMonth: String,
        val cnt: Int,
    )

    @Query("""
        SELECT strftime('%Y-%m', m.capturedAtMs / 1000, 'unixepoch', 'localtime') AS yearMonth,
               COUNT(*) AS cnt
        FROM media_items m
        WHERE m.isTrashed = 0 AND m.isOnline = 1
          AND (:mediaType IS NULL OR m.mediaType = :mediaType)
          AND (:mediaDomain IS NULL OR m.mediaDomain = :mediaDomain)
          AND (:onlyAigc = 0 OR (m.aigcModel IS NOT NULL AND m.aigcModel != '') OR (m.aigcPrompt IS NOT NULL AND m.aigcPrompt != ''))
          AND (:excludeScreenshotsAndDocs = 0 OR m.mediaDomain IS NULL OR m.mediaDomain NOT IN ('screenshot', 'document'))
          AND (:sourceScope = 'ALL'
               OR (:sourceScope = 'LOCAL_ONLY' AND m.libraryId IS NULL)
               OR (:sourceScope = 'EXTERNAL_ONLY' AND m.libraryId IS NOT NULL))
          AND (:hasTags = 0 OR (
              SELECT COUNT(DISTINCT tr2.tagId) FROM media_tag_refs tr2
              INNER JOIN user_tags ut2 ON ut2.tagId = tr2.tagId
              WHERE tr2.filePath = m.filePath AND ut2.isDeleted = 0 AND tr2.tagId IN (:tagIds)
          ) >= :requiredTagCount)
        GROUP BY yearMonth
        ORDER BY yearMonth DESC
    """)
    suspend fun getMonthBuckets(
        mediaType: String? = null,
        mediaDomain: String? = null,
        onlyAigc: Boolean = false,
        excludeScreenshotsAndDocs: Boolean = false,
        hasTags: Boolean = false,
        tagIds: List<Long> = listOf(-1L),
        requiredTagCount: Int = 1,
        sourceScope: String = "ALL",
    ): List<MonthBucket>

    /** 有界双端备份探测：强制走 filePath 主键与 (fileSize, fingerprintHead) / fileSize 索引，避免 qualityScore 索引劫持全表扫描。 */
    @Query("""
        SELECT DISTINCT m_local.filePath FROM media_items m_local
        WHERE m_local.filePath IN (:paths)
          AND +m_local.isTrashed = 0 AND +m_local.isOnline = 1
          AND m_local.fileSize > 0
          AND (
              (m_local.fingerprintHead IS NOT NULL AND m_local.fingerprintHead != '' AND EXISTS (
                  SELECT 1 FROM media_items m_other
                  WHERE m_other.fileSize = m_local.fileSize
                    AND m_other.fingerprintHead = m_local.fingerprintHead
                    AND +m_other.isTrashed = 0 AND +m_other.isOnline = 1
                    AND (m_local.libraryId IS NULL) != (m_other.libraryId IS NULL)
              ))
              OR (m_local.contentFingerprint IS NOT NULL AND m_local.contentFingerprint != '' AND EXISTS (
                  SELECT 1 FROM media_items m_other
                  WHERE m_other.fileSize = m_local.fileSize
                    AND +m_other.isTrashed = 0 AND +m_other.isOnline = 1
                    AND (m_local.libraryId IS NULL) != (m_other.libraryId IS NULL)
                    AND m_other.contentFingerprint = m_local.contentFingerprint
              ))
          )
    """)
    suspend fun findDualBackedUpPaths(paths: List<String>): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM media_items WHERE libraryId IS NOT NULL AND isOnline = 1 AND isTrashed = 0)")
    fun hasOnlineExternalMediaFlow(): Flow<Boolean>

    /**
     * 目录摘要，仅含构建相册树所需的信息。通过相关子查询取最新封面，避免全量媒体实体。
     */
    @Query("""
        SELECT parentPath, COUNT(*) AS mediaCount, MAX(capturedAtMs) AS latestCapturedAtMs,
               (SELECT m2.thumbnailPath FROM media_items m2
                WHERE m2.parentPath = m1.parentPath AND m2.isTrashed = 0 AND +m2.isOnline = 1
                ORDER BY CASE WHEN m2.thumbnailPath IS NOT NULL AND m2.thumbnailPath != '' THEN 0 ELSE 1 END ASC, m2.capturedAtMs DESC, m2.filePath ASC LIMIT 1) AS coverThumbnailPath,
               (SELECT m2.filePath FROM media_items m2
                WHERE m2.parentPath = m1.parentPath AND m2.isTrashed = 0 AND +m2.isOnline = 1
                ORDER BY CASE WHEN m2.thumbnailPath IS NOT NULL AND m2.thumbnailPath != '' THEN 0 ELSE 1 END ASC, m2.capturedAtMs DESC, m2.filePath ASC LIMIT 1) AS coverFilePath
        FROM media_items m1
        WHERE isTrashed = 0 AND isOnline = 1
        GROUP BY parentPath
        ORDER BY latestCapturedAtMs DESC
    """)
    suspend fun getDirectorySummaries(): List<DirectorySummary>

    /** Incremental snapshot input; only aggregates directories touched by the claimed change set. */
    @Query("""
        SELECT parentPath, COUNT(*) AS mediaCount, MAX(capturedAtMs) AS latestCapturedAtMs,
               (SELECT m2.thumbnailPath FROM media_items m2
                WHERE m2.parentPath = m1.parentPath AND m2.isTrashed = 0 AND +m2.isOnline = 1
                ORDER BY CASE WHEN m2.thumbnailPath IS NOT NULL AND m2.thumbnailPath != '' THEN 0 ELSE 1 END ASC, m2.capturedAtMs DESC, m2.filePath ASC LIMIT 1) AS coverThumbnailPath,
               (SELECT m2.filePath FROM media_items m2
                WHERE m2.parentPath = m1.parentPath AND m2.isTrashed = 0 AND +m2.isOnline = 1
                ORDER BY CASE WHEN m2.thumbnailPath IS NOT NULL AND m2.thumbnailPath != '' THEN 0 ELSE 1 END ASC, m2.capturedAtMs DESC, m2.filePath ASC LIMIT 1) AS coverFilePath
        FROM media_items m1
        WHERE parentPath IN (:parentPaths) AND isTrashed = 0 AND +isOnline = 1
        GROUP BY parentPath
        ORDER BY latestCapturedAtMs DESC
    """)
    suspend fun getDirectorySummariesForPaths(parentPaths: List<String>): List<DirectorySummary>

    /**
     * 精选推荐池的稳定 keyset 分页输入。
     * 推荐轮换要求覆盖全部文件，因此按路径分批读取，避免 OFFSET 在大图库上的扫描放大。
     */
    @Query("SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND (:afterPath IS NULL OR filePath > :afterPath) ORDER BY filePath ASC LIMIT :limit")
    suspend fun getRecommendationPageAfter(afterPath: String?, limit: Int): List<MediaEntity>

    @Query("SELECT COUNT(*) FROM media_items WHERE isTrashed = 0 AND isOnline = 1")
    suspend fun getCount(): Int

    /**
     * 推荐快照恢复：按路径批量回查媒体行（快照只持久化路径，MediaItem 恢复时重建）。
     * 调用方需按 SQLite 宿主变量上限自行分批。
     */
    @Query("SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND filePath IN (:paths)")
    suspend fun getMediaByPaths(paths: List<String>): List<MediaEntity>

    // ---- 全文搜索 ----
    @Query(
        """SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND (
            fileName LIKE '%' || :query || '%' OR
            make LIKE '%' || :query || '%' OR
            model LIKE '%' || :query || '%' OR
            sceneType LIKE '%' || :query || '%'
        ) ORDER BY capturedAtMs DESC"""
    )
    suspend fun search(query: String): List<MediaEntity>

    @Query(
        """SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND (
            fileName LIKE '%' || :query || '%' OR
            make LIKE '%' || :query || '%' OR
            model LIKE '%' || :query || '%' OR
            sceneType LIKE '%' || :query || '%'
        ) ORDER BY capturedAtMs DESC LIMIT :limit OFFSET :offset"""
    )
    suspend fun searchPaged(query: String, limit: Int, offset: Int): List<MediaEntity>

    // ---- 按时间范围搜索 ----
    @Query("SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND capturedAtMs BETWEEN :startMs AND :endMs ORDER BY capturedAtMs DESC")
    suspend fun searchByDateRange(startMs: Long, endMs: Long): List<MediaEntity>

    // ---- 按场景类型过滤 ----
    @Query("SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND sceneType = :sceneType ORDER BY capturedAtMs DESC")
    suspend fun getBySceneType(sceneType: String): List<MediaEntity>

    // ---- 收藏管理 ----
    /** 收藏页的大图库数据源，避免为展示收藏项订阅整个 media_items 表。 */
    @Query(
        """SELECT * FROM media_items m
           WHERE m.isFavorite = 1 AND m.isTrashed = 0
             AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
                 SELECT 1 FROM library_volumes v
                 WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
             )))
           ORDER BY m.capturedAtMs DESC, m.filePath ASC""",
    )
    fun favoritesPagingSource(includeOfflineExternal: Boolean = false): PagingSource<Int, MediaEntity>

    @Query("SELECT COUNT(*) FROM media_items WHERE isFavorite = 1 AND isTrashed = 0 AND +isOnline = 1")
    suspend fun getFavoriteCount(): Int

    /** 轻量查询单条媒体的收藏状态，避免 toggleFavorite 全量加载 */
    @Query("SELECT isFavorite FROM media_items WHERE filePath = :path LIMIT 1")
    suspend fun getFavoriteByPath(path: String): Boolean?

    @Query("UPDATE media_items SET isFavorite = :favorite WHERE filePath = :path")
    suspend fun setFavorite(path: String, favorite: Boolean)

    @Query("UPDATE media_items SET isFavorite = :favorite WHERE filePath IN (:paths)")
    suspend fun batchSetFavorite(paths: List<String>, favorite: Boolean)

    // ---- 回收站 ----
    // P2-3: 使用 COUNT 查询获取回收站数量，避免加载全部行到内存
    @Query("SELECT COUNT(*) FROM media_items WHERE isTrashed = 1 AND isOnline = 1")
    suspend fun getTrashedCount(): Int

    @Query("SELECT COUNT(*) FROM media_items WHERE isTrashed = 1 AND isOnline = 1")
    fun getTrashedCountFlow(): Flow<Int>

    /**
     * 自动清理按路径 keyset 扫描过期项。游标允许跳过本轮删除失败的记录，
     * 防止无权限文件长期占据首批并饿死后续可清理项。
     * 严格排除外置库条目（`libraryId IS NULL`），绝不自动清理外置卷文件。
     */
    @Query("SELECT filePath FROM media_items WHERE isTrashed = 1 AND libraryId IS NULL AND deletedAtMs > 0 AND deletedAtMs <= :before AND filePath > :afterPath ORDER BY filePath ASC LIMIT :limit")
    suspend fun getExpiredTrashPathsAfter(before: Long, afterPath: String, limit: Int): List<String>

    /**
     * 用户清空回收站时按路径 keyset 读取有限批次。
     * afterPath 让物理删除失败项不会反复占据首批并形成死循环。
     */
    @Query("SELECT filePath FROM media_items WHERE isTrashed = 1 AND isOnline = 1 AND filePath > :afterPath ORDER BY filePath ASC LIMIT :limit")
    suspend fun getTrashedPathsAfter(afterPath: String, limit: Int): List<String>

    @Query("UPDATE media_items SET isTrashed = 1, deletedAtMs = :deletedAtMs WHERE filePath IN (:paths)")
    suspend fun moveToTrash(paths: List<String>, deletedAtMs: Long)

    @Query("UPDATE media_items SET isTrashed = 0, deletedAtMs = 0 WHERE filePath IN (:paths)")
    suspend fun restoreFromTrash(paths: List<String>)

    // ---- 批量操作 (事务性) ----
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    @Transaction
    suspend fun insertAll(items: List<MediaEntity>)

    @Query("DELETE FROM media_items WHERE filePath IN (:paths)")
    @Transaction
    suspend fun deleteByPaths(paths: List<String>)

    @Query("DELETE FROM media_items WHERE isTrashed = 1 AND libraryId IS NULL")
    @Transaction
    suspend fun clearTrash()

    @Query("DELETE FROM media_items")
    @Transaction
    suspend fun clearAll()

    @Query("UPDATE media_items SET isOnline = :online WHERE libraryId = :libraryId")
    suspend fun setMediaOnlineStateForVolume(libraryId: String, online: Boolean): Int

    @Query("UPDATE home_media_snapshot SET isOnline = :online WHERE libraryId = :libraryId")
    suspend fun setSnapshotOnlineStateForVolume(libraryId: String, online: Boolean): Int

    @Transaction
    suspend fun setVolumeOnlineState(libraryId: String, online: Boolean) {
        setMediaOnlineStateForVolume(libraryId, online)
        setSnapshotOnlineStateForVolume(libraryId, online)
    }

    @Query("SELECT filePath FROM media_items WHERE libraryId = :libraryId AND filePath > :afterPath ORDER BY filePath ASC LIMIT :limit")
    suspend fun getPathsByLibraryIdAfter(libraryId: String, afterPath: String, limit: Int): List<String>

    // ---- 增量扫描辅助 ----
    @Query("UPDATE media_items SET scanGeneration = :generation WHERE filePath IN (:paths)")
    suspend fun markScanGeneration(paths: List<String>, generation: Long)

    /** 扫描结束后只领取有限孤儿路径，避免构造全库路径集合。严格排除外置卷（`libraryId IS NULL`）。 */
    @Query("SELECT filePath FROM media_items WHERE libraryId IS NULL AND scanGeneration != :generation ORDER BY filePath ASC LIMIT :limit")
    suspend fun getPathsOutsideGeneration(generation: Long, limit: Int): List<String>

    @Query("SELECT filePath, modifiedAtMs, fingerprintHead FROM media_items")
    suspend fun getModifiedTimeMap(): List<PathModifiedTime>

    @Query("SELECT filePath, modifiedAtMs, fingerprintHead FROM media_items WHERE filePath = :path LIMIT 1")
    suspend fun getModifiedTimeForPath(path: String): PathModifiedTime?

    @Query("""
        SELECT * FROM media_items 
        WHERE isTrashed = 0 AND isOnline = 1 AND capturedAtMs BETWEEN :startMs AND :endMs 
        ORDER BY capturedAtMs DESC
    """)
    suspend fun getTimelineItemsByRange(startMs: Long, endMs: Long): List<MediaEntity>

    @Query("SELECT COUNT(*) FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND capturedAtMs BETWEEN :startMs AND :endMs")
    suspend fun getCountByDateRange(startMs: Long, endMs: Long): Int

    // ---- FTS4 全文搜索 (v3) ----
    @Query("""
        SELECT m.* FROM media_items m
        INNER JOIN media_items_fts f ON m.filePath = f.filePath
        WHERE media_items_fts MATCH :ftsQuery AND m.isTrashed = 0 AND m.isOnline = 1
        ORDER BY capturedAtMs DESC
        LIMIT :limit OFFSET :offset
    """)
    suspend fun searchFts(ftsQuery: String, limit: Int, offset: Int): List<MediaEntity>

    @Query("""
        SELECT COUNT(*) FROM media_items m
        INNER JOIN media_items_fts f ON m.filePath = f.filePath
        WHERE media_items_fts MATCH :ftsQuery AND m.isTrashed = 0 AND m.isOnline = 1
    """)
    suspend fun countFts(ftsQuery: String): Int

    // ---- FTS 索引维护 ----
    @Query("DELETE FROM media_items_fts WHERE filePath = :filePath")
    suspend fun deleteFtsEntry(filePath: String)

    @Query("DELETE FROM media_items_fts WHERE filePath IN (:filePaths)")
    suspend fun deleteFtsEntries(filePaths: List<String>)

    /** 批量按路径读取主表实体（FTS 重建共用）。 */
    @Query("SELECT * FROM media_items WHERE filePath IN (:filePaths)")
    suspend fun getEntitiesByPaths(filePaths: List<String>): List<MediaEntity>

    @Transaction
    suspend fun syncFtsRowsFromMainTable(filePaths: List<String>) {
        if (filePaths.isEmpty()) return
        filePaths.distinct().chunked(500).forEach { chunk ->
            rebuildFtsRowsFromEntities(getEntitiesByPaths(chunk))
        }
    }

    data class FilePersonName(val filePath: String, val personName: String)

    @Query("""
        SELECT f.filePath AS filePath,
               COALESCE(
                 (SELECT m.personName FROM face_cluster_meta m
                   WHERE m.clusterId = f.clusterId AND m.personName IS NOT NULL AND m.status = 'ACTIVE'
                   ORDER BY m.generation DESC LIMIT 1),
                 f.personName
               ) AS personName
        FROM faces f
        WHERE f.filePath IN (:filePaths)
          AND NOT EXISTS (
                SELECT 1 FROM face_cluster_meta hm
                WHERE hm.clusterId = f.clusterId
                  AND hm.status = 'HIDDEN'
                  AND hm.generation = (SELECT MAX(m3.generation) FROM face_cluster_meta m3 WHERE m3.clusterId = f.clusterId)
              )
          AND (f.personName IS NOT NULL OR EXISTS (
                SELECT 1 FROM face_cluster_meta m2
                WHERE m2.clusterId = f.clusterId AND m2.personName IS NOT NULL AND m2.status = 'ACTIVE'
              ))
    """)
    suspend fun getPersonNamesByFilePaths(filePaths: List<String>): List<FilePersonName>

    data class FileUserTagName(val filePath: String, val tagName: String)

    @Query("""
        SELECT r.filePath AS filePath, t.name AS tagName
        FROM media_tag_refs r
        INNER JOIN user_tags t ON t.tagId = r.tagId
        WHERE r.filePath IN (:filePaths) AND t.isDeleted = 0
    """)
    suspend fun getUserTagNamesByFilePaths(filePaths: List<String>): List<FileUserTagName>

    data class FileFaceTagName(val filePath: String, val tagName: String)

    @Query("""
        SELECT DISTINCT f.filePath AS filePath, fct.tagName AS tagName
        FROM faces f
        INNER JOIN face_cluster_tags fct
          ON fct.isDeleted = 0
         AND fct.clusterUuid = COALESCE(
              NULLIF(f.clusterUuid, ''),
              (SELECT m.clusterUuid FROM face_cluster_meta m
                WHERE m.clusterId = f.clusterId AND m.clusterUuid IS NOT NULL AND m.clusterUuid != ''
                ORDER BY m.generation DESC LIMIT 1),
              CASE WHEN f.clusterId IS NOT NULL AND f.clusterId != '' THEN 'clu-' || f.clusterId ELSE NULL END
         )
        WHERE f.filePath IN (:filePaths)
          AND NOT EXISTS (
              SELECT 1 FROM face_cluster_meta hm
              WHERE hm.clusterId = f.clusterId
                AND hm.status = 'HIDDEN'
                AND hm.generation = (SELECT MAX(m3.generation) FROM face_cluster_meta m3 WHERE m3.clusterId = f.clusterId)
          )
    """)
    suspend fun getFaceClusterTagNamesByFilePaths(filePaths: List<String>): List<FileFaceTagName>

    /** 全量回填一批：按 500 条分块规避 SQLite 变量上限，主表读取 → 人物/身份标签/用户标签/AI/AIGC/OCR 展开 → 重建 FTS 行。 */
    @Transaction
    suspend fun rebuildFtsRowsFromEntities(entities: List<MediaEntity>) {
        if (entities.isEmpty()) return
        entities.chunked(500).forEach { batch ->
            val paths = batch.map { it.filePath }
            val personNamesByPath = runCatching {
                @Suppress("USELESS_CAST")
                (getPersonNamesByFilePaths(paths) as List<FilePersonName>?).orEmpty()
                    .groupBy({ it.filePath }, { it.personName })
            }.onFailure { err ->
                android.util.Log.w("MediaDao", "FTS 人物名回填查询失败", err)
            }.getOrDefault(emptyMap())
            val faceClusterTagsByPath = runCatching {
                @Suppress("USELESS_CAST")
                (getFaceClusterTagNamesByFilePaths(paths) as List<FileFaceTagName>?).orEmpty()
                    .groupBy({ it.filePath }, { it.tagName })
            }.onFailure { err ->
                android.util.Log.w("MediaDao", "FTS 人物身份标签回填查询失败", err)
            }.getOrDefault(emptyMap())
            val userTagsByPath = runCatching {
                @Suppress("USELESS_CAST")
                (getUserTagNamesByFilePaths(paths) as List<FileUserTagName>?).orEmpty()
                    .groupBy({ it.filePath }, { it.tagName })
                    .mapValues { (_, names) -> names.distinct().joinToString(" ") }
            }.onFailure { err ->
                android.util.Log.w("MediaDao", "FTS 用户标签回填查询失败", err)
            }.getOrDefault(emptyMap())
            deleteFtsEntries(paths)
            insertFtsAll(
                batch.map { entity ->
                    val mergedPersonNames = (personNamesByPath[entity.filePath].orEmpty() +
                        faceClusterTagsByPath[entity.filePath].orEmpty())
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .joinToString(" ")
                        .ifEmpty { null }
                    com.renyxin.localalbum.data.db.entity.indexedMediaFtsOf(
                        entity = entity,
                        personNames = mergedPersonNames,
                        userTagNames = userTagsByPath[entity.filePath],
                    )
                },
            )
        }
    }

    /**
     * 查询全部 FTS 索引条目（Phase 4.2 数据库导出使用）。
     */
    @Query("SELECT filePath, fileName, parentPath, ocrText, make, model FROM media_items_fts")
    suspend fun getAllFtsEntries(): List<com.renyxin.localalbum.data.db.entity.MediaFts>

    @Query("SELECT filePath, fileName, parentPath, ocrText, make, model FROM media_items_fts LIMIT :limit OFFSET :offset")
    suspend fun getPagedFtsEntries(limit: Int, offset: Int): List<com.renyxin.localalbum.data.db.entity.MediaFts>

    @Query("SELECT filePath, fileName, parentPath, ocrText, make, model FROM media_items_fts WHERE :afterPath IS NULL OR filePath > :afterPath ORDER BY filePath LIMIT :limit")
    suspend fun getFtsEntriesAfter(afterPath: String?, limit: Int): List<com.renyxin.localalbum.data.db.entity.MediaFts>

    @Query("SELECT COUNT(*) FROM media_items_fts")
    suspend fun getFtsCount(): Int

    /**
     * 清空 FTS 索引表（Phase 4.2 数据库导入使用）。
     */
    @Query("DELETE FROM media_items_fts")
    @Transaction
    suspend fun clearAllFts()

    /**
     * 插入单条 FTS 索引条目（Phase 4.2 数据库导入使用）。
     * FTS4 虚拟表不支持 @Insert 注解，使用原生 INSERT SQL。
     */
    @Query("INSERT INTO media_items_fts (filePath, fileName, parentPath, ocrText, make, model) VALUES (:filePath, :fileName, :parentPath, :ocrText, :make, :model)")
    suspend fun insertFtsEntry(
        filePath: String,
        fileName: String,
        parentPath: String,
        ocrText: String?,
        make: String?,
        model: String?,
    )

    /** 批量插入 FTS 索引条目（配合 deleteFtsEntries 实现批量重建，避免逐条 autocommit） */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFtsAll(entries: List<com.renyxin.localalbum.data.db.entity.MediaFts>)

    // ---- 全文搜索回退 (LIKE, 含 OCR) ----
    @Query("""
        SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND (
            fileName LIKE '%' || :query || '%' OR
            make LIKE '%' || :query || '%' OR
            model LIKE '%' || :query || '%' OR
            sceneType LIKE '%' || :query || '%' OR
            ocrText LIKE '%' || :query || '%'
        ) ORDER BY capturedAtMs DESC LIMIT :limit
    """)
    suspend fun searchWithOcr(query: String, limit: Int = 200): List<MediaEntity>

    // ---- 质量评分 (v2) ----
    @Query("UPDATE media_items SET qualityScore = :score WHERE filePath = :path")
    suspend fun updateQualityScore(path: String, score: Float)

    @Query("UPDATE media_items SET qualityScore = :score WHERE filePath = :path")
    suspend fun setQualityScore(path: String, score: Float)

    /** One Room transaction for at most the Stage's 250-row persistence batch. */
    @Transaction
    suspend fun setQualityScores(updates: List<QualityScoreUpdate>) {
        require(updates.size <= ENHANCEMENT_WRITE_BATCH_SIZE) {
            "quality update batch exceeds $ENHANCEMENT_WRITE_BATCH_SIZE rows"
        }
        updates.forEach { update ->
            setQualityScore(update.filePath, update.qualityScore)
        }
    }

    @Query("UPDATE media_items SET perceptualHash = :hash WHERE filePath = :path")
    suspend fun updatePerceptualHash(path: String, hash: Long)

    @Query("SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND perceptualHash != 0")
    suspend fun getWithPerceptualHash(): List<MediaEntity>

    // ---- 场景分类 ----
    @Query("UPDATE media_items SET sceneType = :sceneType WHERE filePath = :path")
    suspend fun setSceneType(path: String, sceneType: String)

    /** One Room transaction for at most the Stage's 250-row persistence batch. */
    @Transaction
    suspend fun setSceneTypes(updates: List<SceneTypeUpdate>) {
        require(updates.size <= ENHANCEMENT_WRITE_BATCH_SIZE) {
            "scene update batch exceeds $ENHANCEMENT_WRITE_BATCH_SIZE rows"
        }
        updates.forEach { update ->
            setSceneType(update.filePath, update.sceneType)
        }
    }

    data class SceneClassificationUpdate(
        val filePath: String,
        val sceneType: String,
        val mediaDomain: String? = null,
        val aiLabels: String? = null,
    )

    @Query("""
        UPDATE media_items SET
            sceneType = :sceneType,
            mediaDomain = COALESCE(:mediaDomain, mediaDomain),
            aiLabels = COALESCE(:aiLabels, aiLabels)
        WHERE filePath = :path
    """)
    suspend fun setSceneClassification(
        path: String,
        sceneType: String,
        mediaDomain: String?,
        aiLabels: String?,
    )

    @Transaction
    suspend fun setSceneClassifications(updates: List<SceneClassificationUpdate>) {
        require(updates.size <= ENHANCEMENT_WRITE_BATCH_SIZE) {
            "scene classification batch exceeds $ENHANCEMENT_WRITE_BATCH_SIZE rows"
        }
        updates.forEach { update ->
            setSceneClassification(
                path = update.filePath,
                sceneType = update.sceneType,
                mediaDomain = update.mediaDomain,
                aiLabels = update.aiLabels,
            )
        }
    }

    data class FileDomainInfo(
        val filePath: String,
        val mediaDomain: String?,
        val sceneType: String?,
        val aiLabels: String?,
    )

    @Query("SELECT filePath, mediaDomain, sceneType, aiLabels FROM media_items WHERE filePath IN (:filePaths)")
    suspend fun getFileDomainInfos(filePaths: List<String>): List<FileDomainInfo>

    // ---- 综合分析字段更新 ----
    // 修复：qualityScore 和 sceneType 使用 COALESCE 保护，避免调用方传入零值/空串时
    // 覆盖其他并行 Stage 已写入的有效结果（如 OcrStage 调用时不应清零 SceneStage/QualityStage 的结果）。
    @Query("""
        UPDATE media_items SET
            qualityScore = CASE WHEN :score > 0 THEN :score ELSE qualityScore END,
            sceneType = COALESCE(NULLIF(:sceneType, ''), sceneType),
            ocrText = COALESCE(:ocrText, ocrText)
        WHERE filePath = :path
    """)
    suspend fun setAnalysisFields(path: String, score: Float, sceneType: String, ocrText: String?)

    /**
     * 仅更新 OCR 文本字段，不影响 qualityScore 和 sceneType。
     *
     * 供 [com.renyxin.localalbum.core.pipeline.stages.OcrStage] 使用，
     * 避免与同层并行的 SceneStage/QualityStage 产生竞态覆盖。
     * 当 [ocrText] 为 null 时保留已有值（COALESCE 语义）。
     */
    @Query("UPDATE media_items SET ocrText = COALESCE(:ocrText, ocrText) WHERE filePath = :path")
    suspend fun setOcrText(path: String, ocrText: String?)

    data class OcrTextUpdate(val filePath: String, val ocrText: String?)

    @Transaction
    suspend fun setOcrTexts(updates: List<OcrTextUpdate>) {
        updates.forEach { update ->
            setOcrText(update.filePath, update.ocrText)
        }
    }

    @Query("SELECT filePath FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND latitude IS NOT NULL AND longitude IS NOT NULL")
    suspend fun getGeoPaths(): List<String>

    // ---- 年/月/日统计 (v2 时间线) ----
    @Query("""
        SELECT 
            CAST(strftime('%Y', capturedAtMs / 1000, 'unixepoch', 'localtime') AS INTEGER) AS bucket,
            COUNT(*) AS cnt
        FROM media_items WHERE isTrashed = 0 AND isOnline = 1
        GROUP BY bucket ORDER BY bucket DESC
    """)
    suspend fun getYearBuckets(): List<TimelineBucket>

    // ---- 地理位置 ----
    @Query("SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND latitude IS NOT NULL AND longitude IS NOT NULL")
    suspend fun getWithLocation(): List<MediaEntity>

    // ---- 统计 ----
    @Query("SELECT sceneType, COUNT(*) as cnt FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND sceneType IS NOT NULL GROUP BY sceneType")
    suspend fun getSceneTypeStats(): List<SceneTypeStat>

    @Query(
        """SELECT COUNT(*) FROM media_items m
           WHERE m.isTrashed = 0
             AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL
                  AND m.libraryId NOT IN (
                      SELECT v.libraryId FROM library_volumes v WHERE v.clearThumbsOnDisconnect = 1
                  )))""",
    )
    fun getTotalCountFlow(includeOfflineExternal: Boolean = false): Flow<Int>

    @Query(
        """SELECT COUNT(*) FROM media_items m
           WHERE m.isFavorite = 1 AND m.isTrashed = 0
             AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL
                  AND m.libraryId NOT IN (
                      SELECT v.libraryId FROM library_volumes v WHERE v.clearThumbsOnDisconnect = 1
                  )))""",
    )
    fun getFavoriteCountFlow(includeOfflineExternal: Boolean = false): Flow<Int>

    // ---- 损坏文件标记 ----
    @Query("UPDATE media_items SET isCorrupted = 1 WHERE filePath = :path")
    suspend fun markCorrupted(path: String)

    /**
     * 批量标记用户裁决为"忽略"的损坏文件。isCorrupted 同时是失败任务清单的过滤条件，
     * 标记后即便后续扫描重新生成任务，这些文件也不会再出现在失败清单里。
     */
    @Transaction
    suspend fun markCorruptedBatch(paths: List<String>) {
        paths.distinct().forEach { path -> markCorrupted(path) }
    }

    /** Bounded automatic recommendation refresh for explicitly affected directories. */
    @Query(
        """SELECT * FROM media_items
           WHERE isTrashed = 0 AND isOnline = 1 AND parentPath IN (:parentPaths)
           ORDER BY capturedAtMs DESC, filePath ASC LIMIT :limit""",
    )
    suspend fun getRecommendationCandidatesForDirectories(
        parentPaths: List<String>,
        limit: Int,
    ): List<MediaEntity>

    // ---- v39: 精选发现引擎有界召回查询（全部带 LIMIT 与复合索引，绝不拉取整库） ----

    @Query(
        """SELECT * FROM media_items
           WHERE isTrashed = 0 AND isCorrupted = 0 AND isOnline = 1
             AND (:mediaType IS NULL OR mediaType = :mediaType)
           ORDER BY qualityScore DESC, capturedAtMs DESC, filePath ASC
           LIMIT :limit""",
    )
    suspend fun getTopQualityOnlineCandidates(
        mediaType: String?,
        limit: Int,
    ): List<MediaEntity>

    @Query(
        """SELECT * FROM media_items
           WHERE isTrashed = 0 AND isCorrupted = 0 AND isOnline = 1
             AND parentPath IN (:parentPaths)
             AND (:mediaType IS NULL OR mediaType = :mediaType)
           ORDER BY qualityScore DESC, filePath ASC
           LIMIT :limit OFFSET :offset""",
    )
    suspend fun getOnlineCandidatesForDirectories(
        parentPaths: List<String>,
        mediaType: String?,
        offset: Int,
        limit: Int,
    ): List<MediaEntity>

    @Query(
        """SELECT * FROM media_items
           WHERE isTrashed = 0 AND isCorrupted = 0 AND isOnline = 1
             AND faceClusterId IN (:clusterIds)
             AND (:mediaType IS NULL OR mediaType = :mediaType)
           ORDER BY qualityScore DESC, capturedAtMs DESC
           LIMIT :limit""",
    )
    suspend fun getOnlineCandidatesByFaceClusters(
        clusterIds: List<String>,
        mediaType: String?,
        limit: Int,
    ): List<MediaEntity>

    /** 离线已缓存缩略图的远端媒体召回（必须满足 WAY_THUMBS + STATE_READY 且卷未开启断开清缓存）。 */
    @Query(
        """SELECT m.* FROM media_items m
           INNER JOIN remote_cache_entries rc
             ON rc.extPath = m.filePath AND rc.way = 'THUMBS' AND rc.state = 'READY'
           LEFT JOIN library_volumes lv
             ON lv.libraryId = m.libraryId
           WHERE m.isOnline = 0 AND m.isTrashed = 0 AND m.isCorrupted = 0
             AND (m.libraryId IS NULL OR COALESCE(lv.clearThumbsOnDisconnect, 0) = 0)
             AND (:mediaType IS NULL OR m.mediaType = :mediaType)
           GROUP BY m.filePath
           ORDER BY m.qualityScore DESC, rc.lastAccessAtMs DESC, m.filePath ASC
           LIMIT :limit""",
    )
    suspend fun getOfflineCachedThumbCandidates(
        mediaType: String?,
        limit: Int,
    ): List<MediaEntity>

    @Query(
        """SELECT * FROM media_items
           WHERE isTrashed = 0 AND isCorrupted = 0 AND isOnline = 1 AND isFavorite = 1
           ORDER BY qualityScore DESC, capturedAtMs DESC
           LIMIT :limit""",
    )
    suspend fun getOnlineFavoritesForDiscovery(limit: Int): List<MediaEntity>

    @Query(
        """SELECT DISTINCT m.* FROM media_items m
           INNER JOIN custom_album_media cam ON cam.filePath = m.filePath
           INNER JOIN custom_albums a ON a.albumId = cam.albumId AND a.isDeleted = 0
           WHERE m.isTrashed = 0 AND m.isCorrupted = 0 AND m.isOnline = 1
           ORDER BY cam.addedAtMs DESC
           LIMIT :limit""",
    )
    suspend fun getOnlineCustomAlbumSeeds(limit: Int): List<MediaEntity>

    @Query(
        """SELECT DISTINCT m.* FROM media_items m
           INNER JOIN media_tag_refs r ON r.filePath = m.filePath
           INNER JOIN user_tags t ON t.tagId = r.tagId AND t.isDeleted = 0
           WHERE m.isTrashed = 0 AND m.isCorrupted = 0 AND m.isOnline = 1
           ORDER BY r.createdAtMs DESC
           LIMIT :limit""",
    )
    suspend fun getOnlineTaggedSeeds(limit: Int): List<MediaEntity>

    @Query(
        """SELECT DISTINCT m.* FROM media_items m
           INNER JOIN media_tag_refs r ON r.filePath = m.filePath
           WHERE m.isTrashed = 0 AND m.isCorrupted = 0 AND m.isOnline = 1
             AND r.tagId IN (:tagIds)
             AND (:mediaType IS NULL OR m.mediaType = :mediaType)
           ORDER BY m.qualityScore DESC, m.filePath ASC
           LIMIT :limit""",
    )
    suspend fun getOnlineCandidatesByTagIds(
        tagIds: List<Long>,
        mediaType: String?,
        limit: Int,
    ): List<MediaEntity>

    @Query(
        """SELECT m.* FROM media_items m
           LEFT JOIN media_embeddings e ON e.filePath = m.filePath AND e.spaceId = :spaceId
           WHERE m.isTrashed = 0 AND m.isCorrupted = 0 AND m.isOnline = 1
             AND e.filePath IS NULL
             AND (:mediaType IS NULL OR m.mediaType = :mediaType)
           ORDER BY m.qualityScore DESC, m.capturedAtMs DESC
           LIMIT :limit""",
    )
    suspend fun getOnlineCandidatesMissingEmbeddings(
        spaceId: String,
        mediaType: String?,
        limit: Int,
    ): List<MediaEntity>

    @Query(
        """SELECT * FROM media_items
           WHERE isTrashed = 0 AND isCorrupted = 0 AND isOnline = 1
             AND capturedAtMs >= :startMs AND capturedAtMs < :endMs
           ORDER BY qualityScore DESC, capturedAtMs DESC
           LIMIT :limit""",
    )
    suspend fun getOnlineCandidatesInTimeRange(
        startMs: Long,
        endMs: Long,
        limit: Int,
    ): List<MediaEntity>

    @Query(
        """SELECT m.filePath FROM media_items m
           INNER JOIN remote_cache_entries rc
             ON rc.extPath = m.filePath AND rc.way = 'THUMBS' AND rc.state = 'READY'
           LEFT JOIN library_volumes lv
             ON lv.libraryId = m.libraryId
           WHERE m.filePath IN (:paths) AND m.isTrashed = 0 AND m.isCorrupted = 0
             AND m.isOnline = 0
             AND (m.libraryId IS NULL OR COALESCE(lv.clearThumbsOnDisconnect, 0) = 0)""",
    )
    suspend fun filterEligibleOfflineCachedPaths(paths: List<String>): List<String>

    @Query(
        """SELECT * FROM media_items
           WHERE isTrashed = 0 AND isCorrupted = 0 AND filePath IN (:paths)""",
    )
    suspend fun getLiveEntitiesForDiscovery(paths: List<String>): List<MediaEntity>

    // ---- 缩略图补齐（仅兼容/显式维护；自动 Worker 不得调用全库 seed） ----
    @Query("SELECT * FROM media_items WHERE thumbnailPath IS NULL AND isTrashed = 0 AND isOnline = 1 AND libraryId IS NULL LIMIT :limit")
    suspend fun getMissingThumbnails(limit: Int): List<MediaEntity>

    /** 按路径 keyset 分页建立持久化任务，避免失败项阻塞后续媒体或 OFFSET 放大。 */
    @Query("SELECT * FROM media_items WHERE thumbnailPath IS NULL AND isTrashed = 0 AND isOnline = 1 AND libraryId IS NULL AND filePath > :afterPath ORDER BY filePath ASC LIMIT :limit")
    suspend fun getMissingThumbnailsAfter(afterPath: String, limit: Int): List<MediaEntity>

    /**
     * Canonical CAS used by thumbnail publication. Room's surrounding writer transaction orders
     * this UPDATE with scanner writes, so a version/type/trash change can occur wholly before it
     * (zero rows) or wholly after commit, never between validation and pointer publication.
     */
    @Query(
        """UPDATE media_items SET thumbnailPath = :thumbPath
           WHERE filePath = :filePath AND isTrashed = 0 AND mediaType = :mediaType
             AND ('sv1|m=' || modifiedAtMs || '|s=' || fileSize || '|f=' ||
                  COALESCE(LOWER(fingerprintHead),'-')) = :sourceVersion""",
    )
    suspend fun updateThumbnailIfCanonical(
        filePath: String,
        sourceVersion: String,
        mediaType: String,
        thumbPath: String,
    ): Int

    // ---- 单条轻量查询（Phase 4.1 语义嵌入使用） ----
    @Query("SELECT * FROM media_items WHERE filePath = :path LIMIT 1")
    suspend fun getByFilePathLight(path: String): MediaEntity?

    @Query("SELECT mediaKey FROM media_items WHERE filePath = :path LIMIT 1")
    suspend fun getMediaKeyByFilePath(path: String): String?

    @Query("""
        SELECT filePath, mediaKey FROM media_items
        WHERE filePath IN (:paths) AND mediaKey IS NOT NULL AND mediaKey != ''
    """)
    suspend fun getMediaKeysByFilePaths(paths: List<String>): List<FilePathMediaKey>

    // Phase 3: 批量轻量查询，替代增量更新路径的 N+1 逐条查询（调用方需 chunked 规避 999 变量上限）
    @Query("SELECT * FROM media_items WHERE filePath IN (:paths)")
    suspend fun getByFilePathsLight(paths: List<String>): List<MediaEntity>

    /** 供 MediaQueryContext.StablePaths 查看器响应式观察有界路径集合（≤ 500 条），自动排除回收站及离线项。 */
    @Query("SELECT * FROM media_items WHERE filePath IN (:paths) AND isTrashed = 0 AND isOnline = 1")
    fun observeNonTrashedByFilePaths(paths: List<String>): Flow<List<MediaEntity>>

    /** 有界 keyset 查询待升级的本机在线非回收媒体（`syncTier != 'PC_HIGH'`），排除已终态完成或缺失跳过的项。 */
    @Query("""
        SELECT * FROM media_items
        WHERE libraryId IS NULL AND isTrashed = 0 AND isOnline = 1 AND syncTier != 'PC_HIGH'
          AND NOT EXISTS (
              SELECT 1 FROM lan_upgrade_checkpoints c
              WHERE c.filePath = media_items.filePath
                AND c.status IN ('COMPLETED', 'SKIPPED_MISSING')
          )
          AND (:afterPath IS NULL OR filePath > :afterPath)
        ORDER BY filePath ASC
        LIMIT :limit
    """)
    suspend fun getLocalMediaPendingLanUpgradeAfter(afterPath: String?, limit: Int): List<MediaEntity>

    /** 统计待局域网 AI 升级的本机在线非回收媒体总数。 */
    @Query("""
        SELECT COUNT(*) FROM media_items
        WHERE libraryId IS NULL AND isTrashed = 0 AND isOnline = 1 AND syncTier != 'PC_HIGH'
          AND NOT EXISTS (
              SELECT 1 FROM lan_upgrade_checkpoints c
              WHERE c.filePath = media_items.filePath
                AND c.status IN ('COMPLETED', 'SKIPPED_MISSING')
          )
    """)
    suspend fun countLocalMediaPendingLanUpgrade(): Int

    /** 按媒体类型（IMAGE / VIDEO）统计待局域网 AI 升级的本机在线非回收媒体数量。 */
    @Query("""
        SELECT COUNT(*) FROM media_items
        WHERE libraryId IS NULL AND isTrashed = 0 AND isOnline = 1 AND syncTier != 'PC_HIGH'
          AND mediaType = :mediaType
          AND NOT EXISTS (
              SELECT 1 FROM lan_upgrade_checkpoints c
              WHERE c.filePath = media_items.filePath
                AND c.status IN ('COMPLETED', 'SKIPPED_MISSING')
          )
    """)
    suspend fun countLocalMediaPendingLanUpgradeByType(mediaType: String): Int

    // ---- 人脸聚类 (Phase 3.3) ----
    @Query("UPDATE media_items SET faceClusterId = :clusterId WHERE filePath = :path")
    suspend fun setFaceClusterId(path: String, clusterId: String)

    @Query("UPDATE media_items SET faceClusterId = :clusterId WHERE filePath IN (:paths)")
    suspend fun updateFaceClusterId(paths: List<String>, clusterId: String)

    @Query("""
        UPDATE media_items SET faceClusterId = :newClusterId
        WHERE filePath IN (:paths) AND (faceClusterId IS NULL OR faceClusterId = :oldClusterId)
    """)
    suspend fun updateFaceClusterIdWhereMatches(
        paths: List<String>,
        oldClusterId: String,
        newClusterId: String,
    )

    @Query("UPDATE media_items SET faceClusterId = NULL WHERE filePath IN (:paths)")
    suspend fun clearFaceClusterId(paths: List<String>)

    @Query("SELECT DISTINCT faceClusterId FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND faceClusterId IS NOT NULL")
    suspend fun getFaceClusterIds(): List<String>

    @Query("SELECT * FROM media_items WHERE isTrashed = 0 AND isOnline = 1 AND faceClusterId IS NOT NULL ORDER BY capturedAtMs DESC")
    suspend fun getWithFaceCluster(): List<MediaEntity>
    @Query("""
        SELECT filePath, mediaKey, mediaType, fileSize, isFavorite, qualityScore, capturedAtMs
        FROM media_items
        WHERE libraryId = :libraryId
          AND isOnline = 1
          AND isTrashed = 0
          AND capturedAtMs < :beforeCapturedAtMs
          AND (:mediaType IS NULL OR mediaType = :mediaType)
        ORDER BY capturedAtMs DESC
        LIMIT :limit
    """)
    suspend fun getExternalPrewarmCandidatesBefore(
        libraryId: String,
        mediaType: String?,
        beforeCapturedAtMs: Long,
        limit: Int,
    ): List<ExternalPrewarmMediaRow>

    @Query("""
        SELECT filePath, mediaKey, mediaType, fileSize, isFavorite, qualityScore, capturedAtMs
        FROM media_items
        WHERE libraryId = :libraryId
          AND isOnline = 1
          AND isTrashed = 0
          AND capturedAtMs = :capturedAtMs
          AND (:mediaType IS NULL OR mediaType = :mediaType)
    """)
    suspend fun getExternalPrewarmCandidatesAtTimestamp(
        libraryId: String,
        mediaType: String?,
        capturedAtMs: Long,
    ): List<ExternalPrewarmMediaRow>

    companion object {
        const val ENHANCEMENT_WRITE_BATCH_SIZE = 250
    }
}

/** Lightweight Stage result rows; unlike MediaEntity partial copies cannot overwrite other fields. */
data class SceneTypeUpdate(
    val filePath: String,
    val sceneType: String,
)

data class QualityScoreUpdate(
    val filePath: String,
    val qualityScore: Float,
)

data class DirectorySummary(
    val parentPath: String,
    val mediaCount: Int,
    val latestCapturedAtMs: Long,
    val coverThumbnailPath: String?,
    val coverFilePath: String?,
)

data class PathModifiedTime(
    val filePath: String,
    val modifiedAtMs: Long,
    val fingerprintHead: String? = null,
)

data class TimelineBucket(
    val bucket: Long,
    val cnt: Int,
)

/** 重复维护 Worker 所需的最小媒体投影。 */
data class DuplicateCandidate(
    val filePath: String,
    val fileSize: Long,
    val qualityScore: Float,
    val modifiedAtMs: Long,
)

data class SceneTypeStat(
    val sceneType: String,
    val cnt: Int
)

/** 后台预热远程缓存所需的轻量媒体投影（直走 `libraryId, isOnline, isTrashed, capturedAtMs` 复合索引 keyset 游标）。 */
data class ExternalPrewarmMediaRow(
    val filePath: String,
    val mediaKey: String?,
    val mediaType: String,
    val fileSize: Long,
    val isFavorite: Boolean,
    val qualityScore: Float?,
    val capturedAtMs: Long,
)

/** 批量预热外置媒体 `mediaKey` 内存缓存所需的最小投影。 */
data class FilePathMediaKey(
    val filePath: String,
    val mediaKey: String,
)
