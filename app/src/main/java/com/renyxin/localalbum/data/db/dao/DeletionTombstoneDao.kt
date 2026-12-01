package com.renyxin.localalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity

@Dao
abstract class DeletionTombstoneDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsert(item: DeletionTombstoneEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertAll(items: List<DeletionTombstoneEntity>)

    @Query("SELECT * FROM deletion_tombstones WHERE filePath IN (:paths)")
    protected abstract suspend fun getByPathsChunk(paths: List<String>): List<DeletionTombstoneEntity>

    open suspend fun getByPaths(paths: List<String>): List<DeletionTombstoneEntity> {
        val distinct = paths.distinct()
        if (distinct.isEmpty()) return emptyList()
        if (distinct.size <= SQL_CHUNK_SIZE) return getByPathsChunk(distinct)
        return distinct.chunked(SQL_CHUNK_SIZE).flatMap { chunk -> getByPathsChunk(chunk) }
    }

    @Query("SELECT * FROM deletion_tombstones WHERE pathKey = :pathKey LIMIT 1")
    abstract suspend fun getByKey(pathKey: String): DeletionTombstoneEntity?

    @Query("DELETE FROM deletion_tombstones WHERE pathKey IN (:pathKeys)")
    protected abstract suspend fun deleteByKeys(pathKeys: List<String>): Int

    /** Moves a durable physical-deletion intent with a stable MediaStore rename/move. */
    @Transaction
    open suspend fun moveToPath(
        oldPath: String,
        newPath: String,
        newPathKey: String,
        sourceVersion: String,
        now: Long,
    ): Boolean {
        if (oldPath == newPath) return false
        val byPath = getByPaths(listOf(oldPath, newPath)).associateBy { it.filePath }
        val source = byPath[oldPath] ?: return false
        val target = byPath[newPath]
        deleteByKeys(listOfNotNull(source.pathKey, target?.pathKey).distinct())
        val retained = target ?: source
        upsert(
            retained.copy(
                pathKey = newPathKey,
                filePath = newPath,
                state = DeletionTombstoneEntity.STATE_PENDING,
                attemptCount = 0,
                nextRetryAt = 0L,
                leaseUntil = 0L,
                leaseToken = null,
                lastErrorType = null,
                lastErrorCode = null,
                lastErrorMessage = null,
                sourceVersion = sourceVersion,
                deletedAtMs = maxOf(source.deletedAtMs, target?.deletedAtMs ?: 0L),
                firstAttemptAt = 0L,
                lastAttemptAt = 0L,
                createdAt = minOf(source.createdAt, target?.createdAt ?: source.createdAt),
                updatedAt = now,
            ),
        )
        return true
    }

    @Query("DELETE FROM deletion_tombstones WHERE filePath IN (:paths)")
    protected abstract suspend fun clearForRestoreChunk(paths: List<String>): Int

    @Transaction
    open suspend fun clearForRestore(paths: List<String>): Int {
        val distinct = paths.distinct()
        if (distinct.isEmpty()) return 0
        return distinct.chunked(SQL_CHUNK_SIZE).sumOf { chunk -> clearForRestoreChunk(chunk) }
    }

    @Query(
        """UPDATE deletion_tombstones SET state = 'COMPLETED', attemptCount = attemptCount + 1,
           nextRetryAt = 0, leaseUntil = 0, leaseToken = NULL, lastErrorType = NULL,
           lastErrorCode = NULL, lastErrorMessage = NULL,
           firstAttemptAt = CASE WHEN firstAttemptAt = 0 THEN :now ELSE firstAttemptAt END,
           lastAttemptAt = :now, updatedAt = :now
           WHERE pathKey = :pathKey""",
    )
    abstract suspend fun markCompleted(pathKey: String, now: Long): Int

    @Query(
        """UPDATE deletion_tombstones SET state = :state, attemptCount = attemptCount + 1,
           nextRetryAt = :nextRetryAt, leaseUntil = 0, leaseToken = NULL,
           lastErrorType = :errorType, lastErrorCode = :errorCode, lastErrorMessage = :errorMessage,
           firstAttemptAt = CASE WHEN firstAttemptAt = 0 THEN :now ELSE firstAttemptAt END,
           lastAttemptAt = :now, updatedAt = :now
           WHERE pathKey = :pathKey""",
    )
    abstract suspend fun markFailed(
        pathKey: String,
        state: String,
        nextRetryAt: Long,
        errorType: String,
        errorCode: String?,
        errorMessage: String,
        now: Long,
    ): Int

    @Query(
        """UPDATE deletion_tombstones SET state = 'PENDING', leaseUntil = 0, leaseToken = NULL,
           updatedAt = :now WHERE state = 'LEASED' AND leaseUntil <= :now""",
    )
    abstract suspend fun releaseExpiredLeases(now: Long): Int

    @Query(
        """SELECT pathKey FROM deletion_tombstones
           WHERE state = 'PENDING' AND nextRetryAt <= :now AND leaseUntil <= :now
           ORDER BY nextRetryAt ASC, pathKey ASC LIMIT :limit""",
    )
    protected abstract suspend fun dueKeys(now: Long, limit: Int): List<String>

    @Query(
        """UPDATE deletion_tombstones SET state = 'LEASED', leaseUntil = :leaseUntil,
           leaseToken = :leaseToken, updatedAt = :now
           WHERE pathKey IN (:keys) AND state = 'PENDING' AND nextRetryAt <= :now AND leaseUntil <= :now""",
    )
    protected abstract suspend fun leaseKeys(
        keys: List<String>,
        now: Long,
        leaseUntil: Long,
        leaseToken: String,
    ): Int

    @Query("SELECT * FROM deletion_tombstones WHERE leaseToken = :leaseToken AND state = 'LEASED' ORDER BY nextRetryAt, pathKey")
    protected abstract suspend fun leasedByToken(leaseToken: String): List<DeletionTombstoneEntity>

    /** 单事务领取，唯一 token 与租约共同阻止多个 Worker 重复执行。 */
    @Transaction
    open suspend fun claimDue(now: Long, limit: Int, leaseMs: Long, leaseToken: String): List<DeletionTombstoneEntity> {
        releaseExpiredLeases(now)
        val keys = dueKeys(now, limit)
        if (keys.isEmpty()) return emptyList()
        keys.chunked(SQL_CHUNK_SIZE).forEach { chunk ->
            leaseKeys(chunk, now, now + leaseMs, leaseToken)
        }
        return leasedByToken(leaseToken)
    }

    companion object {
        internal const val SQL_CHUNK_SIZE = 500
    }
}
