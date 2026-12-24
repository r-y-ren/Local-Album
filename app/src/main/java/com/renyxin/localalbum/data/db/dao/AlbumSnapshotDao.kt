package com.renyxin.localalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotMetaEntity

@Dao
abstract class AlbumSnapshotDao {
    @Query("""
        SELECT * FROM album_snapshot_directories d
        WHERE NOT (
            d.directoryPath LIKE 'ext://%'
            AND NOT EXISTS (
                SELECT 1 FROM media_items m
                WHERE m.parentPath = d.directoryPath AND m.isTrashed = 0
                  AND (
                      m.isOnline = 1
                      OR (:includeOfflineExternal = 1 AND m.libraryId IS NOT NULL AND NOT EXISTS (
                          SELECT 1 FROM library_volumes v
                          WHERE v.libraryId = m.libraryId AND v.clearThumbsOnDisconnect = 1
                      ))
                  )
            )
        )
        ORDER BY d.latestCapturedAtMs DESC
    """)
    abstract suspend fun getDirectories(includeOfflineExternal: Boolean = false): List<AlbumSnapshotDirectoryEntity>

    @Query("SELECT * FROM album_snapshot_meta WHERE id = 1 LIMIT 1")
    abstract suspend fun getMeta(): AlbumSnapshotMetaEntity?

    @Query("DELETE FROM album_snapshot_directories WHERE directoryPath IN (:directoryPaths)")
    protected abstract suspend fun deleteDirectories(directoryPaths: List<String>)

    @Query("DELETE FROM album_snapshot_directories")
    protected abstract suspend fun clearDirectories()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertDirectories(entries: List<AlbumSnapshotDirectoryEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun putMeta(meta: AlbumSnapshotMetaEntity)

    /**
     * 整体替换并发布快照。Room 事务保证崩溃时只能看到旧版本或完整新版本，
     * 不会暴露只写入一部分目录的中间状态。
     */
    @Transaction
    open suspend fun replaceSnapshot(
        entries: List<AlbumSnapshotDirectoryEntity>,
        version: Long,
        updatedAtMs: Long,
    ) {
        clearDirectories()
        insertDirectories(entries)
        putMeta(
            AlbumSnapshotMetaEntity(
                activeVersion = version,
                updatedAtMs = updatedAtMs,
            )
        )
    }

    /** Atomically replaces only directories affected by one bounded changed-set batch. */
    @Transaction
    open suspend fun patchSnapshot(
        affectedDirectoryPaths: List<String>,
        entries: List<AlbumSnapshotDirectoryEntity>,
        version: Long,
        updatedAtMs: Long,
    ) {
        val affected = affectedDirectoryPaths.distinct()
        affected.chunked(SQL_CHUNK_SIZE).forEach { chunk ->
            deleteDirectories(chunk)
        }
        if (entries.isNotEmpty()) insertDirectories(entries)
        putMeta(
            AlbumSnapshotMetaEntity(
                activeVersion = version,
                updatedAtMs = updatedAtMs,
            ),
        )
    }

    /** Rebuilds snapshot directories from already-filtered online [DirectorySummary] rows. */
    @Transaction
    open suspend fun rebuildFromDirectorySummaries(
        summaries: List<DirectorySummary>,
        version: Long,
        updatedAtMs: Long,
    ) {
        replaceSnapshot(
            entries = summaries.map { summary ->
                AlbumSnapshotDirectoryEntity(
                    directoryPath = summary.parentPath,
                    mediaCount = summary.mediaCount,
                    latestCapturedAtMs = summary.latestCapturedAtMs,
                    coverThumbnailPath = summary.coverThumbnailPath,
                    coverFilePath = summary.coverFilePath,
                    snapshotVersion = version,
                )
            },
            version = version,
            updatedAtMs = updatedAtMs,
        )
    }

    companion object {
        internal const val SQL_CHUNK_SIZE = 500
    }
}
