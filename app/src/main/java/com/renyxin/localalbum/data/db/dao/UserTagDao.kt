package com.renyxin.localalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface UserTagDao {

    data class TagWithCount(
        val tagId: Long,
        val name: String,
        val colorHex: String?,
        val pinned: Boolean,
        val mediaCount: Int,
        val latestCoverPath: String? = null,
    )

    data class FileTagPair(
        val filePath: String,
        val tagId: Long,
    )

    data class FileTagName(
        val filePath: String,
        val tagName: String,
    )

    /** 实时观察全部用户标签及其未回收媒体数量与最新封面缩略图（置顶优先 → 频次降序 → 名称升序）。 */
    @Query("""
        SELECT t.tagId AS tagId,
               t.name AS name,
               t.colorHex AS colorHex,
               t.pinned AS pinned,
               COUNT(DISTINCT m.filePath) AS mediaCount,
               (SELECT COALESCE(m2.thumbnailPath, m2.filePath)
                FROM media_tag_refs r2
                INNER JOIN media_items m2 ON m2.filePath = r2.filePath AND m2.isTrashed = 0
                WHERE r2.tagId = t.tagId
                ORDER BY m2.capturedAtMs DESC, m2.filePath ASC
                LIMIT 1) AS latestCoverPath
        FROM user_tags t
        LEFT JOIN media_tag_refs r ON r.tagId = t.tagId
        LEFT JOIN media_items m ON m.filePath = r.filePath AND m.isTrashed = 0
        GROUP BY t.tagId
        ORDER BY t.pinned DESC, mediaCount DESC, t.name COLLATE NOCASE ASC, t.tagId ASC
    """)
    fun observeTagsWithCounts(): Flow<List<TagWithCount>>

    @Query("""
        SELECT t.tagId AS tagId,
               t.name AS name,
               t.colorHex AS colorHex,
               t.pinned AS pinned,
               COUNT(DISTINCT m.filePath) AS mediaCount,
               (SELECT COALESCE(m2.thumbnailPath, m2.filePath)
                FROM media_tag_refs r2
                INNER JOIN media_items m2 ON m2.filePath = r2.filePath AND m2.isTrashed = 0
                WHERE r2.tagId = t.tagId
                ORDER BY m2.capturedAtMs DESC, m2.filePath ASC
                LIMIT 1) AS latestCoverPath
        FROM user_tags t
        LEFT JOIN media_tag_refs r ON r.tagId = t.tagId
        LEFT JOIN media_items m ON m.filePath = r.filePath AND m.isTrashed = 0
        GROUP BY t.tagId
        ORDER BY t.pinned DESC, mediaCount DESC, t.name COLLATE NOCASE ASC, t.tagId ASC
    """)
    suspend fun getTagsWithCounts(): List<TagWithCount>

    @Query("SELECT * FROM user_tags WHERE normalizedName = :normalizedName LIMIT 1")
    suspend fun getByNormalizedName(normalizedName: String): UserTagEntity?

    @Query("SELECT * FROM user_tags WHERE tagId = :tagId LIMIT 1")
    suspend fun getById(tagId: Long): UserTagEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTag(tag: UserTagEntity): Long

    @Query("""
        UPDATE user_tags
        SET name = :name, normalizedName = :normalizedName, colorHex = :colorHex, pinned = :pinned, updatedAtMs = :updatedAtMs
        WHERE tagId = :tagId
    """)
    suspend fun updateTag(
        tagId: Long,
        name: String,
        normalizedName: String,
        colorHex: String?,
        pinned: Boolean,
        updatedAtMs: Long,
    )

    @Query("UPDATE user_tags SET pinned = :pinned, updatedAtMs = :updatedAtMs WHERE tagId = :tagId")
    suspend fun setPinned(tagId: Long, pinned: Boolean, updatedAtMs: Long)

    @Query("DELETE FROM user_tags WHERE tagId = :tagId")
    suspend fun deleteTagById(tagId: Long)

    @Query("DELETE FROM media_tag_refs WHERE tagId = :tagId")
    suspend fun deleteRefsByTagId(tagId: Long)

    @Query("DELETE FROM media_tag_refs WHERE filePath IN (:filePaths)")
    suspend fun deleteRefsByFilePaths(filePaths: List<String>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRefs(refs: List<MediaTagRefEntity>)

    @Query("DELETE FROM media_tag_refs WHERE tagId = :tagId AND filePath IN (:filePaths)")
    suspend fun deleteRefsForTagAndFiles(tagId: Long, filePaths: List<String>)

    @Query("SELECT filePath, tagId FROM media_tag_refs WHERE filePath IN (:filePaths)")
    suspend fun getTagPairsForFiles(filePaths: List<String>): List<FileTagPair>

    @Query("""
        SELECT t.* FROM user_tags t
        INNER JOIN media_tag_refs r ON r.tagId = t.tagId
        WHERE r.filePath = :filePath
        ORDER BY t.pinned DESC, t.name COLLATE NOCASE ASC
    """)
    fun observeTagsForFile(filePath: String): Flow<List<UserTagEntity>>

    /** 有界 keyset 分页：重命名/删除标签时用于分批同步受影响媒体的 FTS 行。 */
    @Query("""
        SELECT filePath FROM media_tag_refs
        WHERE tagId = :tagId AND (:afterPath IS NULL OR filePath > :afterPath)
        ORDER BY filePath ASC
        LIMIT :limit
    """)
    suspend fun getFilePathsByTagIdAfter(tagId: Long, afterPath: String?, limit: Int): List<String>

    @Query("""
        SELECT r.filePath AS filePath, t.name AS tagName
        FROM media_tag_refs r
        INNER JOIN user_tags t ON t.tagId = r.tagId
        WHERE r.filePath IN (:filePaths)
    """)
    suspend fun getTagNamesByFilePaths(filePaths: List<String>): List<FileTagName>
}
