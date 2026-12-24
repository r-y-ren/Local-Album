package com.renyxin.localalbum.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "remote_cache_entries",
    indices = [
        Index(
            value = ["way", "state", "queueTier", "lastAccessAtMs"],
            name = "index_remote_cache_way_state_tier_access",
        ),
        Index(value = ["libraryId"], name = "index_remote_cache_libraryId"),
        Index(value = ["extPath"], name = "index_remote_cache_extPath"),
    ],
)
data class RemoteCacheEntryEntity(
    @PrimaryKey val cacheKey: String,
    val extPath: String,
    val libraryId: String,
    val way: String,
    val sizeClass: String,
    val relFilePath: String,
    val byteSize: Long,
    val remoteSize: Long = -1L,
    val remoteModifiedAtMs: Long = -1L,
    val queueTier: Int = TIER_PROBATION,
    val hitCount: Int = 0,
    val createdAtMs: Long,
    val lastAccessAtMs: Long,
    val lastValidatedAtMs: Long,
    val state: String = STATE_READY,
) {
    companion object {
        const val WAY_THUMBS = "THUMBS"
        const val WAY_ORIGINALS = "ORIGINALS"

        const val TIER_PROBATION = 0
        const val TIER_PROTECTED = 1

        const val STATE_READY = "READY"
        const val STATE_EVICTING = "EVICTING"
        const val STATE_DELETE_RETRY = "DELETE_RETRY"
    }
}
