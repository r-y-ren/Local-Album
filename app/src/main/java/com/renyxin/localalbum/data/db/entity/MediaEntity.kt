package com.renyxin.localalbum.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.renyxin.localalbum.core.model.MediaType

@Entity(
    tableName = "media_items",
    indices = [
        Index(value = ["capturedAtMs"]),
        Index(value = ["fileSize"]),
        Index(value = ["modifiedAtMs"]),
        Index(value = ["faceClusterId"]),
        // 大图库热点查询：先过滤状态，再按时间读取分页；复合索引同时覆盖单列左前缀，
        // 已移除冗余的 parentPath/isFavorite/isTrashed/mediaType/sceneType/isCorrupted 单列索引。
        Index(value = ["isTrashed", "capturedAtMs"]),
        Index(value = ["isFavorite", "isTrashed", "capturedAtMs"]),
        Index(value = ["parentPath", "isTrashed", "capturedAtMs"]),
        Index(value = ["mediaType", "isTrashed", "capturedAtMs"]),
        Index(value = ["sceneType", "isTrashed", "capturedAtMs"]),
        Index(value = ["mediaDomain", "isTrashed", "capturedAtMs"]),
        Index(value = ["scanGeneration"]),
        Index(value = ["libraryId", "isOnline", "isTrashed", "capturedAtMs"]),
        Index(value = ["isOnline", "isTrashed", "capturedAtMs"]),
        Index(value = ["mediaKey"]),
        Index(value = ["fileSize", "fingerprintHead"]),
        // v39: 精选推荐有界高画质与视频遗珠召回复合索引
        Index(value = ["mediaType", "isOnline", "isTrashed", "qualityScore"]),
        Index(value = ["isOnline", "isTrashed", "qualityScore"]),
    ],
)
data class MediaEntity(
    @PrimaryKey val filePath: String,
    val fileName: String,
    val mediaType: MediaType,
    val capturedAtMs: Long,
    val modifiedAtMs: Long,
    val indexedAtMs: Long = System.currentTimeMillis(),
    val parentPath: String,
    val fileSize: Long = 0L,
    val isFavorite: Boolean = false,
    val isTrashed: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val mimeType: String = "",
    val durationMs: Long = 0L,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val make: String? = null,
    val model: String? = null,
    val aperture: String? = null,
    val focalLength: String? = null,
    val iso: String? = null,
    val exposureTime: String? = null,
    val orientation: Int = 0,
    val sceneType: String? = null,
    val thumbnailPath: String? = null,
    // ---- v2 新增: 混合增量索引 ----
    val fingerprintHead: String? = null,   // 文件头哈希 (用于增量异常检测)
    @androidx.room.ColumnInfo(defaultValue = "0") val perceptualHash: Long = 0L, // 感知哈希
    // ---- v2 新增: OCR 文本 ----
    val ocrText: String? = null,
    // ---- v2 新增: 质量评分 ----
    @androidx.room.ColumnInfo(defaultValue = "0.0") val qualityScore: Float = 0f,
    // ---- v2 新增: 回收站时间戳 ----
    val deletedAtMs: Long = 0L,
    // ---- v3 新增: 损坏文件标记 ----
    @androidx.room.ColumnInfo(defaultValue = "0") val isCorrupted: Boolean = false,
    // ---- v4 新增: 人脸聚类 ID（代表该照片中出现的主要人物聚类） ----
    val faceClusterId: String? = null,
    // ---- v17：扫描代次，用 SQL 领取未在本轮扫描出现的孤儿记录 ----
    @androidx.room.ColumnInfo(defaultValue = "0") val scanGeneration: Long = 0L,
    // ---- v34 新增: 零样本域分类 / 多标签 / AIGC 生成参数 ----
    val mediaDomain: String? = null,
    val aiLabels: String? = null,
    val aigcPrompt: String? = null,
    val aigcModel: String? = null,
    // ---- v37 新增: 便携外置卷归属、跨端身份与在线可见状态 ----
    val libraryId: String? = null,
    val relativePath: String? = null,
    val mediaKey: String? = null,
    @androidx.room.ColumnInfo(defaultValue = "1") val isOnline: Boolean = true,
    @androidx.room.ColumnInfo(defaultValue = "'LOCAL'") val syncTier: String = "LOCAL",
    val contentFingerprint: String? = null,
)
