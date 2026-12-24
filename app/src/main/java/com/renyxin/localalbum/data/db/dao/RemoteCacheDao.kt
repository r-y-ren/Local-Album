package com.renyxin.localalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.renyxin.localalbum.data.db.entity.RemoteCacheEntryEntity

@Dao
interface RemoteCacheDao {
    @Query("SELECT * FROM remote_cache_entries WHERE state = 'READY'")
    suspend fun getAllReady(): List<RemoteCacheEntryEntity>

    @Query("SELECT * FROM remote_cache_entries WHERE cacheKey = :cacheKey LIMIT 1")
    suspend fun getByKey(cacheKey: String): RemoteCacheEntryEntity?

    @Query(
        """SELECT * FROM remote_cache_entries
           WHERE way = :way AND state = 'READY'
           ORDER BY queueTier ASC, lastAccessAtMs ASC, cacheKey ASC
           LIMIT :limit""",
    )
    suspend fun getEvictionCandidates(way: String, limit: Int): List<RemoteCacheEntryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: RemoteCacheEntryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<RemoteCacheEntryEntity>)

    @Query(
        """UPDATE remote_cache_entries
           SET lastAccessAtMs = :lastAccessAtMs,
               hitCount = :hitCount,
               queueTier = :queueTier,
               lastValidatedAtMs = :lastValidatedAtMs
           WHERE cacheKey = :cacheKey""",
    )
    suspend fun updateMetadata(
        cacheKey: String,
        lastAccessAtMs: Long,
        hitCount: Int,
        queueTier: Int,
        lastValidatedAtMs: Long,
    ): Int

    @Transaction
    suspend fun updateAccessBatch(updates: List<RemoteCacheAccessUpdate>) {
        updates.forEach { u ->
            updateMetadata(
                cacheKey = u.cacheKey,
                lastAccessAtMs = u.lastAccessAtMs,
                hitCount = u.hitCount,
                queueTier = u.queueTier,
                lastValidatedAtMs = u.lastValidatedAtMs,
            )
        }
    }

    @Query("UPDATE remote_cache_entries SET state = :state WHERE cacheKey IN (:keys)")
    suspend fun markState(keys: List<String>, state: String): Int

    @Query("DELETE FROM remote_cache_entries WHERE cacheKey IN (:keys)")
    suspend fun deleteByKeys(keys: List<String>): Int

    @Query("DELETE FROM remote_cache_entries WHERE libraryId = :libraryId")
    suspend fun deleteByLibrary(libraryId: String): Int

    @Query("DELETE FROM remote_cache_entries WHERE way = :way")
    suspend fun deleteByWay(way: String): Int

    @Query("DELETE FROM remote_cache_entries WHERE extPath IN (:extPaths)")
    suspend fun deleteByExtPaths(extPaths: List<String>): Int

    @Query("DELETE FROM remote_cache_entries")
    suspend fun deleteAll(): Int
}

data class RemoteCacheAccessUpdate(
    val cacheKey: String,
    val lastAccessAtMs: Long,
    val hitCount: Int,
    val queueTier: Int,
    val lastValidatedAtMs: Long,
)
