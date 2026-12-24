package com.renyxin.localalbum.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface CustomAlbumDao {

    data class DirectAlbumStat(
        val albumId: Long,
        val directMediaCount: Int,
        val latestCapturedAtMs: Long,
        val latestCoverPath: String?,
    )

    data class SubtreeAlbumCount(
        val albumId: Long,
        val totalMediaCount: Int,
    )

    data class AlbumMembership(
        val albumId: Long,
        val filePath: String,
    )

    @Query("""
        SELECT * FROM custom_albums a
        WHERE a.isDeleted = 0
          AND (
              NOT EXISTS (
                  SELECT 1 FROM custom_album_media cam_any
                  WHERE cam_any.albumId = a.albumId
              )
              OR EXISTS (
                  SELECT 1 FROM custom_album_media cam_on
                  INNER JOIN media_items m_on ON m_on.filePath = cam_on.filePath
                  WHERE cam_on.albumId = a.albumId
                    AND (m_on.isOnline = 1 OR (:includeOfflineExternal = 1 AND m_on.libraryId IS NOT NULL AND NOT EXISTS (
                        SELECT 1 FROM library_volumes v
                        WHERE v.libraryId = m_on.libraryId AND v.clearThumbsOnDisconnect = 1
                    )))
              )
          )
        ORDER BY a.sortOrder ASC, a.name COLLATE NOCASE ASC, a.albumId ASC
    """)
    fun observeVisibleAlbums(includeOfflineExternal: Boolean = false): Flow<List<CustomAlbumEntity>>

    @Query("""
        SELECT * FROM custom_albums a
        WHERE a.isDeleted = 0
          AND (
              NOT EXISTS (
                  SELECT 1 FROM custom_album_media cam_any
                  WHERE cam_any.albumId = a.albumId
              )
              OR EXISTS (
                  SELECT 1 FROM custom_album_media cam_on
                  INNER JOIN media_items m_on ON m_on.filePath = cam_on.filePath
                  WHERE cam_on.albumId = a.albumId AND m_on.isOnline = 1
              )
          )
        ORDER BY a.sortOrder ASC, a.name COLLATE NOCASE ASC, a.albumId ASC
    """)
    fun observeAllAlbums(): Flow<List<CustomAlbumEntity>>

    @Query("SELECT * FROM custom_albums WHERE isDeleted = 0 ORDER BY sortOrder ASC, name COLLATE NOCASE ASC, albumId ASC")
    suspend fun getAllAlbums(): List<CustomAlbumEntity>

    @Query("SELECT * FROM custom_albums ORDER BY albumId ASC")
    suspend fun getAllAlbumsIncludingDeleted(): List<CustomAlbumEntity>

    @Query("SELECT * FROM custom_albums WHERE albumId = :albumId AND isDeleted = 0 LIMIT 1")
    suspend fun getAlbumById(albumId: Long): CustomAlbumEntity?

    @Query("SELECT * FROM custom_albums WHERE albumUuid = :albumUuid LIMIT 1")
    suspend fun getAlbumByUuid(albumUuid: String): CustomAlbumEntity?

    @Query("SELECT * FROM custom_albums WHERE albumId = :albumId LIMIT 1")
    suspend fun getAlbumByIdAnyState(albumId: Long): CustomAlbumEntity?

    /** 聚合每个自定义相册的直属有效媒体数、最新拍摄时间与最新缩略图封面（自动排除回收站及离线项）。 */
    @Query("""
        SELECT cam.albumId AS albumId,
               COUNT(DISTINCT m.filePath) AS directMediaCount,
               COALESCE(MAX(m.capturedAtMs), 0) AS latestCapturedAtMs,
               (SELECT COALESCE(m2.thumbnailPath, m2.filePath)
                FROM custom_album_media cam2
                INNER JOIN media_items m2 ON m2.filePath = cam2.filePath AND m2.isTrashed = 0
                    AND (m2.isOnline = 1 OR (:includeOfflineExternal = 1 AND m2.libraryId IS NOT NULL AND NOT EXISTS (
                        SELECT 1 FROM library_volumes v2
                        WHERE v2.libraryId = m2.libraryId AND v2.clearThumbsOnDisconnect = 1
                    )))
                WHERE cam2.albumId = cam.albumId
                ORDER BY m2.capturedAtMs DESC, m2.filePath ASC
                LIMIT 1) AS latestCoverPath
        FROM custom_album_media cam
        INNER JOIN custom_albums a ON a.albumId = cam.albumId AND a.isDeleted = 0
        INNER JOIN media_items m ON m.filePath = cam.filePath AND m.isTrashed = 0
            AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM library_volumes v
                WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
            )))
        GROUP BY cam.albumId
    """)
    fun observeDirectStats(includeOfflineExternal: Boolean = false): Flow<List<DirectAlbumStat>>

    /**
     * 聚合每个自定义相册及其全部后代子分类的「去重」有效媒体总数（使用 UNION 递归 CTE 防环，
     * 返回行数 ≤ 相册数，与 [mediaPagingSourceForAlbums] 的 EXISTS 去重语义 100% 一致）。
     */
    @Query("""
        WITH RECURSIVE subtree(rootId, albumId) AS (
            SELECT albumId, albumId FROM custom_albums WHERE isDeleted = 0
            UNION
            SELECT s.rootId, c.albumId
            FROM subtree s
            INNER JOIN custom_albums c ON c.parentId = s.albumId AND c.isDeleted = 0
        )
        SELECT s.rootId AS albumId,
               COUNT(DISTINCT m.filePath) AS totalMediaCount
        FROM subtree s
        INNER JOIN custom_album_media cam ON cam.albumId = s.albumId
        INNER JOIN media_items m ON m.filePath = cam.filePath AND m.isTrashed = 0
            AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM library_volumes v
                WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
            )))
        GROUP BY s.rootId
    """)
    fun observeSubtreeCounts(includeOfflineExternal: Boolean = false): Flow<List<SubtreeAlbumCount>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAlbum(album: CustomAlbumEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAlbum(album: CustomAlbumEntity): Long

    @Query("UPDATE custom_albums SET name = :name, updatedAtMs = :updatedAtMs WHERE albumId = :albumId")
    suspend fun renameAlbum(albumId: Long, name: String, updatedAtMs: Long)

    @Query("UPDATE custom_albums SET parentId = :parentId, updatedAtMs = :updatedAtMs WHERE albumId = :albumId")
    suspend fun updateParent(albumId: Long, parentId: Long?, updatedAtMs: Long)

    @Query("UPDATE custom_albums SET coverPath = :coverPath, updatedAtMs = :updatedAtMs WHERE albumId = :albumId")
    suspend fun updateCover(albumId: Long, coverPath: String?, updatedAtMs: Long)

    @Query("UPDATE custom_albums SET albumUuid = :albumUuid, updatedAtMs = :updatedAtMs WHERE albumId = :albumId")
    suspend fun updateAlbumUuid(albumId: Long, albumUuid: String, updatedAtMs: Long)

    @Query("UPDATE custom_albums SET isDeleted = 1, parentId = NULL, updatedAtMs = :updatedAtMs WHERE albumId IN (:albumIds)")
    suspend fun softDeleteAlbumsByIds(albumIds: List<Long>, updatedAtMs: Long)

    @Query("DELETE FROM custom_albums WHERE albumId IN (:albumIds)")
    suspend fun deleteAlbumsByIds(albumIds: List<Long>)

    @Query("UPDATE custom_albums SET parentId = NULL, updatedAtMs = :updatedAtMs WHERE parentId IN (:parentIds)")
    suspend fun detachChildren(parentIds: List<Long>, updatedAtMs: Long)

    @Query("DELETE FROM custom_album_media WHERE albumId IN (:albumIds)")
    suspend fun deleteMembersByAlbumIds(albumIds: List<Long>)

    @Query("DELETE FROM custom_album_media WHERE filePath IN (:filePaths)")
    suspend fun deleteMembersByFilePaths(filePaths: List<String>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMembers(members: List<CustomAlbumMediaEntity>)

    @Query("DELETE FROM custom_album_media WHERE albumId = :albumId AND filePath IN (:filePaths)")
    suspend fun removeMembers(albumId: Long, filePaths: List<String>)

    @Query("SELECT albumId, filePath FROM custom_album_media WHERE filePath IN (:filePaths)")
    suspend fun getMembershipsForFiles(filePaths: List<String>): List<AlbumMembership>

    /** 按指定相册集合（单级或含子分类整棵子树）分页读取去重后的有效媒体，零全量加载。 */
    @Query("""
        SELECT m.* FROM media_items m
        WHERE m.isTrashed = 0
          AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM library_volumes v
              WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
          )))
          AND (:mediaType IS NULL OR m.mediaType = :mediaType)
          AND EXISTS (
              SELECT 1 FROM custom_album_media cam
              INNER JOIN custom_albums a ON a.albumId = cam.albumId
              WHERE cam.filePath = m.filePath AND cam.albumId IN (:albumIds) AND a.isDeleted = 0
          )
        ORDER BY m.capturedAtMs DESC, m.filePath ASC
    """)
    fun mediaPagingSourceForAlbums(
        albumIds: List<Long>,
        mediaType: String? = null,
        includeOfflineExternal: Boolean = false,
    ): PagingSource<Int, MediaEntity>

    /** 查看器在自定义多级相册上下文中的首屏偏移定位。 */
    @Query("""
        SELECT COUNT(*) FROM media_items m
        WHERE m.isTrashed = 0
          AND (m.isOnline = 1 OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM library_volumes v
              WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
          )))
          AND (:mediaType IS NULL OR m.mediaType = :mediaType)
          AND EXISTS (
              SELECT 1 FROM custom_album_media cam
              INNER JOIN custom_albums a ON a.albumId = cam.albumId
              WHERE cam.filePath = m.filePath AND cam.albumId IN (:albumIds) AND a.isDeleted = 0
          )
          AND (m.capturedAtMs > :capturedAtMs OR (m.capturedAtMs = :capturedAtMs AND m.filePath < :path))
    """)
    suspend fun mediaOffsetForAlbums(
        albumIds: List<Long>,
        mediaType: String? = null,
        capturedAtMs: Long,
        path: String,
        includeOfflineExternal: Boolean = false,
    ): Int
}
