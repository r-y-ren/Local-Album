package com.renyxin.localalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.PendingPortableDeltaEntity
import com.renyxin.localalbum.data.db.entity.SyncDeviceCursorEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LibraryVolumeDao {
    @Query("SELECT * FROM library_volumes ORDER BY alias COLLATE NOCASE ASC, libraryId ASC")
    fun observeAll(): Flow<List<LibraryVolumeEntity>>

    @Query("SELECT * FROM library_volumes ORDER BY alias COLLATE NOCASE ASC, libraryId ASC")
    suspend fun getAll(): List<LibraryVolumeEntity>

    @Query("SELECT * FROM library_volumes WHERE libraryId = :libraryId LIMIT 1")
    suspend fun getById(libraryId: String): LibraryVolumeEntity?

    @Query("SELECT * FROM library_volumes WHERE isOnline = 1 ORDER BY alias COLLATE NOCASE ASC, libraryId ASC")
    suspend fun getOnlineVolumes(): List<LibraryVolumeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(volume: LibraryVolumeEntity)

    @Query("UPDATE library_volumes SET isOnline = :online, lastMountedAtMs = CASE WHEN :online = 1 THEN :mountedAtMs ELSE lastMountedAtMs END WHERE libraryId = :libraryId")
    suspend fun setOnlineState(libraryId: String, online: Boolean, mountedAtMs: Long = System.currentTimeMillis()): Int

    @Query("""
        UPDATE library_volumes
        SET lastSnapshotVersion = :snapshotVersion,
            lastPatchesDigest = :patchesDigest,
            lastDeltasDigest = :deltasDigest,
            lastLocalFlushMs = :flushedAtMs
        WHERE libraryId = :libraryId
    """)
    suspend fun updateSyncState(
        libraryId: String,
        snapshotVersion: String?,
        patchesDigest: String?,
        deltasDigest: String?,
        flushedAtMs: Long,
    ): Int

    @Query("UPDATE library_volumes SET clearThumbsOnDisconnect = :clear WHERE libraryId = :libraryId")
    suspend fun setClearThumbsOnDisconnect(libraryId: String, clear: Boolean): Int

    @Query("DELETE FROM library_volumes WHERE libraryId = :libraryId")
    suspend fun deleteById(libraryId: String): Int
}

data class VideoSegmentSearchRow(
    val filePath: String,
    val segmentIndex: Int,
    val startMs: Long,
    val embeddingBlob: ByteArray,
)

data class VideoSegmentTierRow(
    val filePath: String,
    val syncTier: String,
)

@Dao
interface VideoSegmentEmbeddingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    @Transaction
    suspend fun insertAll(segments: List<VideoSegmentEmbeddingEntity>)

    @Query("SELECT * FROM video_segment_embeddings WHERE filePath = :filePath AND spaceId = :spaceId ORDER BY segmentIndex ASC")
    suspend fun getByFilePathInSpace(filePath: String, spaceId: String): List<VideoSegmentEmbeddingEntity>

    @Query("""
        SELECT COUNT(*) FROM video_segment_embeddings v
        INNER JOIN media_items m ON m.filePath = v.filePath
        WHERE v.spaceId = :spaceId
          AND m.isTrashed = 0 AND m.isOnline = 1
    """)
    suspend fun getCountInSpace(spaceId: String): Int

    @Query("""
        SELECT v.filePath, v.segmentIndex, v.startMs, v.embeddingBlob
        FROM video_segment_embeddings v
        INNER JOIN media_items m ON m.filePath = v.filePath
        WHERE v.spaceId = :spaceId
          AND m.isTrashed = 0 AND m.isOnline = 1
          AND (:afterPath IS NULL OR v.filePath > :afterPath OR (v.filePath = :afterPath AND v.segmentIndex > :afterSegment))
        ORDER BY v.filePath ASC, v.segmentIndex ASC
        LIMIT :limit
    """)
    suspend fun getSearchRowsPagedAfterInSpace(
        spaceId: String,
        afterPath: String?,
        afterSegment: Int,
        limit: Int,
    ): List<VideoSegmentSearchRow>

    @Query("""
        SELECT DISTINCT filePath, syncTier
        FROM video_segment_embeddings
        WHERE spaceId = :spaceId AND filePath IN (:filePaths)
    """)
    suspend fun getSyncTiersByFilePathsInSpace(
        filePaths: List<String>,
        spaceId: String,
    ): List<VideoSegmentTierRow>

    @Query("""
        SELECT v.* FROM video_segment_embeddings v
        INNER JOIN media_items m ON m.filePath = v.filePath
        WHERE v.spaceId = :spaceId
          AND m.isTrashed = 0 AND m.isOnline = 1
          AND (:afterPath IS NULL OR v.filePath > :afterPath OR (v.filePath = :afterPath AND v.segmentIndex > :afterSegment))
        ORDER BY v.filePath ASC, v.segmentIndex ASC
        LIMIT :limit
    """)
    suspend fun getPagedAfterInSpace(
        spaceId: String,
        afterPath: String?,
        afterSegment: Int,
        limit: Int,
    ): List<VideoSegmentEmbeddingEntity>

    @Query("""
        SELECT DISTINCT v.spaceId FROM video_segment_embeddings v
        INNER JOIN media_items m ON m.filePath = v.filePath
        WHERE m.isTrashed = 0 AND m.isOnline = 1 AND v.spaceId != ''
        ORDER BY v.spaceId ASC
    """)
    suspend fun getDistinctSpaces(): List<String>

    @Query("DELETE FROM video_segment_embeddings WHERE filePath = :filePath AND spaceId = :spaceId")
    suspend fun deleteByFilePathInSpace(filePath: String, spaceId: String)

    @Query("DELETE FROM video_segment_embeddings WHERE filePath IN (:filePaths)")
    @Transaction
    suspend fun deleteByFilePaths(filePaths: List<String>)
}

@Dao
interface FaceClusterTagDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(tag: FaceClusterTagEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    @Transaction
    suspend fun upsertAll(tags: List<FaceClusterTagEntity>)

    @Query("SELECT * FROM face_cluster_tags WHERE isDeleted = 0 ORDER BY tagName COLLATE NOCASE ASC")
    fun observeAllActive(): Flow<List<FaceClusterTagEntity>>

    @Query("SELECT * FROM face_cluster_tags WHERE clusterUuid = :clusterUuid AND isDeleted = 0 ORDER BY tagName COLLATE NOCASE ASC")
    fun observeActiveForCluster(clusterUuid: String): Flow<List<FaceClusterTagEntity>>

    @Query("SELECT * FROM face_cluster_tags WHERE clusterUuid = :clusterUuid AND isDeleted = 0 ORDER BY tagName COLLATE NOCASE ASC")
    suspend fun getActiveForCluster(clusterUuid: String): List<FaceClusterTagEntity>

    @Query("SELECT * FROM face_cluster_tags WHERE clusterUuid IN (:clusterUuids) AND isDeleted = 0 ORDER BY tagName COLLATE NOCASE ASC")
    suspend fun getActiveForClusters(clusterUuids: List<String>): List<FaceClusterTagEntity>

    @Query("UPDATE face_cluster_tags SET isDeleted = 1, updatedAtMs = :updatedAtMs WHERE clusterUuid = :clusterUuid AND normalizedTag = :normalizedTag AND isDeleted = 0")
    suspend fun markDeleted(clusterUuid: String, normalizedTag: String, updatedAtMs: Long = System.currentTimeMillis()): Int

    @Query("DELETE FROM face_cluster_tags WHERE clusterUuid = :clusterUuid")
    suspend fun deleteForCluster(clusterUuid: String)
}

@Dao
interface SyncDeviceCursorDao {
    @Query("SELECT * FROM sync_device_cursors WHERE libraryId = :libraryId AND deviceId = :deviceId LIMIT 1")
    suspend fun get(libraryId: String, deviceId: String): SyncDeviceCursorEntity?

    @Query("SELECT * FROM sync_device_cursors WHERE libraryId = :libraryId ORDER BY deviceId ASC")
    suspend fun getForLibrary(libraryId: String): List<SyncDeviceCursorEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(cursor: SyncDeviceCursorEntity)

    @Query("DELETE FROM sync_device_cursors WHERE libraryId = :libraryId")
    suspend fun deleteByLibrary(libraryId: String)
}

@Dao
interface LanUpgradeCheckpointDao {
    @Query("SELECT * FROM lan_upgrade_checkpoints WHERE filePath = :filePath LIMIT 1")
    suspend fun get(filePath: String): LanUpgradeCheckpointEntity?

    @Query("SELECT * FROM lan_upgrade_checkpoints WHERE status NOT IN ('COMPLETED', 'SKIPPED_MISSING') ORDER BY updatedAtMs ASC LIMIT :limit")
    suspend fun getIncomplete(limit: Int): List<LanUpgradeCheckpointEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(checkpoint: LanUpgradeCheckpointEntity)

    @Query("DELETE FROM lan_upgrade_checkpoints WHERE filePath IN (:filePaths)")
    @Transaction
    suspend fun deleteByFilePaths(filePaths: List<String>)

    @Query("DELETE FROM lan_upgrade_checkpoints")
    suspend fun clearAll()
}

@Dao
interface PendingPortableDeltaDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(delta: PendingPortableDeltaEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    @Transaction
    suspend fun insertAll(deltas: List<PendingPortableDeltaEntity>)

    @Query("SELECT * FROM pending_portable_deltas WHERE libraryId = :libraryId ORDER BY createdAtMs ASC, id ASC LIMIT :limit")
    suspend fun getPendingForLibrary(libraryId: String, limit: Int): List<PendingPortableDeltaEntity>

    @Query("SELECT COUNT(*) FROM pending_portable_deltas WHERE libraryId = :libraryId")
    suspend fun countForLibrary(libraryId: String): Int

    @Query("DELETE FROM pending_portable_deltas WHERE id IN (:ids)")
    @Transaction
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM pending_portable_deltas WHERE libraryId = :libraryId")
    suspend fun deleteByLibrary(libraryId: String)
}
