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

    @Query("SELECT * FROM custom_albums ORDER BY sortOrder ASC, name COLLATE NOCASE ASC, albumId ASC")
    fun observeAllAlbums(): Flow<List<CustomAlbumEntity>>

    @Query("SELECT * FROM custom_albums ORDER BY sortOrder ASC, name COLLATE NOCASE ASC, albumId ASC")
    suspend fun getAllAlbums(): List<CustomAlbumEntity>

    @Query("SELECT * FROM custom_albums WHERE albumId = :albumId LIMIT 1")
    suspend fun getAlbumById(albumId: Long): CustomAlbumEntity?

    /** 聚合每个自定义相册的直属有效媒体数、最新拍摄时间与最新缩略图封面（自动排除回收站项）。 */
    @Query("""
        SELECT cam.albumId AS albumId,
               COUNT(DISTINCT m.filePath) AS directMediaCount,
               COALESCE(MAX(m.capturedAtMs), 0) AS latestCapturedAtMs,
               (SELECT COALESCE(m2.thumbnailPath, m2.filePath)
                FROM custom_album_media cam2
                INNER JOIN media_items m2 ON m2.filePath = cam2.filePath AND m2.isTrashed = 0
                WHERE cam2.albumId = cam.albumId
                ORDER BY m2.capturedAtMs DESC, m2.filePath ASC
                LIMIT 1) AS latestCoverPath
        FROM custom_album_media cam
        INNER JOIN media_items m ON m.filePath = cam.filePath AND m.isTrashed = 0
        GROUP BY cam.albumId
    """)
    fun observeDirectStats(): Flow<List<DirectAlbumStat>>

    /**
     * 聚合每个自定义相册及其全部后代子分类的「去重」有效媒体总数（使用 UNION 递归 CTE 防环，
     * 返回行数 ≤ 相册数，与 [mediaPagingSourceForAlbums] 的 EXISTS 去重语义 100% 一致）。
     */
    @Query("""
        WITH RECURSIVE subtree(rootId, albumId) AS (
            SELECT albumId, albumId FROM custom_albums
            UNION
            SELECT s.rootId, c.albumId
            FROM subtree s
            INNER JOIN custom_albums c ON c.parentId = s.albumId
        )
        SELECT s.rootId AS albumId,
               COUNT(DISTINCT m.filePath) AS totalMediaCount
        FROM subtree s
        INNER JOIN custom_album_media cam ON cam.albumId = s.albumId
        INNER JOIN media_items m ON m.filePath = cam.filePath AND m.isTrashed = 0
        GROUP BY s.rootId
    """)
    fun observeSubtreeCounts(): Flow<List<SubtreeAlbumCount>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAlbum(album: CustomAlbumEntity): Long

    @Query("UPDATE custom_albums SET name = :name, updatedAtMs = :updatedAtMs WHERE albumId = :albumId")
    suspend fun renameAlbum(albumId: Long, name: String, updatedAtMs: Long)

    @Query("UPDATE custom_albums SET parentId = :parentId, updatedAtMs = :updatedAtMs WHERE albumId = :albumId")
    suspend fun updateParent(albumId: Long, parentId: Long?, updatedAtMs: Long)

    @Query("UPDATE custom_albums SET coverPath = :coverPath, updatedAtMs = :updatedAtMs WHERE albumId = :albumId")
    suspend fun updateCover(albumId: Long, coverPath: String?, updatedAtMs: Long)

    @Query("DELETE FROM custom_albums WHERE albumId IN (:albumIds)")
    suspend fun deleteAlbumsByIds(albumIds: List<Long>)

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
          AND (:mediaType IS NULL OR m.mediaType = :mediaType)
          AND EXISTS (
              SELECT 1 FROM custom_album_media cam
              WHERE cam.filePath = m.filePath AND cam.albumId IN (:albumIds)
          )
        ORDER BY m.capturedAtMs DESC, m.filePath ASC
    """)
    fun mediaPagingSourceForAlbums(
        albumIds: List<Long>,
        mediaType: String? = null,
    ): PagingSource<Int, MediaEntity>

    /** 查看器在自定义多级相册上下文中的首屏偏移定位。 */
    @Query("""
        SELECT COUNT(*) FROM media_items m
        WHERE m.isTrashed = 0
          AND (:mediaType IS NULL OR m.mediaType = :mediaType)
          AND EXISTS (
              SELECT 1 FROM custom_album_media cam
              WHERE cam.filePath = m.filePath AND cam.albumId IN (:albumIds)
          )
          AND (m.capturedAtMs > :capturedAtMs OR (m.capturedAtMs = :capturedAtMs AND m.filePath < :path))
    """)
    suspend fun mediaOffsetForAlbums(
        albumIds: List<Long>,
        mediaType: String? = null,
        capturedAtMs: Long,
        path: String,
    ): Int
}
