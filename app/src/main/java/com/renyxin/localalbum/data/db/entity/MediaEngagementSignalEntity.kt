package com.renyxin.localalbum.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 本机专属的精选推荐隐式/显式互动信号表（Room v39）。
 *
 * 严格单机存储：不联网、不随便携归档/整库备份导出或覆盖；
 * 用户可在象限偏好面板中一键清空。
 */
@Entity(
    tableName = "media_engagement_signals",
    indices = [
        Index(value = ["lastOpenedAtMs"], name = "index_media_engagement_lastOpenedAtMs"),
        Index(value = ["lastExposedAtMs"], name = "index_media_engagement_lastExposedAtMs"),
        Index(value = ["dislikedAtMs"], name = "index_media_engagement_dislikedAtMs"),
        Index(value = ["parentPath"], name = "index_media_engagement_parentPath"),
    ],
)
data class MediaEngagementSignalEntity(
    @PrimaryKey val filePath: String,
    val parentPath: String,
    val openCount: Int = 0,
    val totalDwellMs: Long = 0L,
    val maxVideoWatchRatio: Float = 0f,
    val zoomCount: Int = 0,
    val findSimilarCount: Int = 0,
    val lastOpenedAtMs: Long = 0L,
    val exposureCount: Int = 0,
    val lastExposedAtMs: Long = 0L,
    val dislikedAtMs: Long = 0L,
)
