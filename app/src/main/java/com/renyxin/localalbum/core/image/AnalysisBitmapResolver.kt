package com.renyxin.localalbum.core.image

import android.graphics.Bitmap
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.ThumbnailCacheDao
import java.io.File

/**
 * 分析阶段图像解码复用解析器。
 *
 * 同一张 12MP~50MP 照片在缩略图、语义、人脸、质量、场景阶段若各自反复从原图解码，
 * 会造成大量无谓的存储 I/O 与 JPEG/HEIF CPU 解码发热。
 * 本解析器优先复用 [ThumbnailCacheDao] 中已落盘的有效 `preview`（1280px）缓存
 * 或在低分辨率需求（≤ 256px）下复用有效 `grid` 缩略图，未命中或失效时透明回退原图采样解码。
 */
object AnalysisBitmapResolver {
    @Volatile
    private var mediaDao: MediaDao? = null

    @Volatile
    private var thumbnailCacheDao: ThumbnailCacheDao? = null

    fun initialize(mediaDao: MediaDao, thumbnailCacheDao: ThumbnailCacheDao) {
        this.mediaDao = mediaDao
        this.thumbnailCacheDao = thumbnailCacheDao
    }

    /** 仅用于测试重置。 */
    internal fun resetForTest() {
        mediaDao = null
        thumbnailCacheDao = null
    }

    /**
     * 解析分析用源图文件：优先返回已就绪且分辨率满足 [minAcceptableDim] 的缓存预览文件，
     * 否则返回原文件。对视频文件，若存在已抽取的缩略图帧也可直接返回该静态帧。
     */
    suspend fun resolveReadableImageFile(
        originalFile: File,
        minAcceptableDim: Int = 512,
        allowVideoPoster: Boolean = false,
    ): File {
        val mDao = mediaDao ?: return originalFile
        val cacheDao = thumbnailCacheDao ?: return originalFile
        val entity = runCatching { mDao.getByFilePathLight(originalFile.absolutePath) }.getOrNull()
            ?: return originalFile
        val mediaKind = if (entity.mediaType == com.renyxin.localalbum.core.model.MediaType.VIDEO) {
            if (!allowVideoPoster) return originalFile
            ThumbnailIdentity.MEDIA_VIDEO
        } else {
            ThumbnailIdentity.MEDIA_IMAGE
        }
        val sourceVersion = com.renyxin.localalbum.core.thumbnail.SourceVersionCodec.encode(
            entity.modifiedAtMs,
            entity.fileSize,
            entity.fingerprintHead,
        )

        // 1. 优先查 1280px preview 缓存（已带 EXIF 旋转校正，清晰度足够 Semantic / Face / Quality / Scene）
        val preview = runCatching {
            cacheDao.getReady(
                filePath = originalFile.absolutePath,
                sizeClass = ThumbnailIdentity.SIZE_PREVIEW,
                sourceVersion = sourceVersion,
                mediaType = mediaKind,
            )
        }.getOrNull()
        if (preview != null) {
            val cachedFile = File(preview.path)
            if (cachedFile.isFile && cachedFile.length() > 0L) {
                return cachedFile
            }
        }

        // 2. 低分辨率需求（如 224px Scene/CLIP 或视频关键帧兜底）允许复用 256px grid 缩略图
        if (minAcceptableDim <= 256 || allowVideoPoster) {
            val grid = runCatching {
                cacheDao.getReady(
                    filePath = originalFile.absolutePath,
                    sizeClass = ThumbnailIdentity.SIZE_GRID,
                    sourceVersion = sourceVersion,
                    mediaType = mediaKind,
                )
            }.getOrNull()
            if (grid != null) {
                val cachedFile = File(grid.path)
                if (cachedFile.isFile && cachedFile.length() > 0L) {
                    return cachedFile
                }
            }
            val legacyThumb = entity.thumbnailPath?.let(::File)
            if (legacyThumb != null && legacyThumb.isFile && legacyThumb.length() > 0L) {
                return legacyThumb
            }
        }
        return originalFile
    }

    private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v", "ts", "flv", "wmv")

    /** 解码分析位图：优先命中预览缓存；对视频若尚无封面缓存则安全抽取关键帧；否则按 [maxDim] 与 EXIF 方向解码原图。 */
    suspend fun decodeForAnalysis(
        originalFile: File,
        maxDim: Int,
        minAcceptableCacheDim: Int = maxDim,
        allowVideoPoster: Boolean = false,
    ): Bitmap? {
        val resolved = resolveReadableImageFile(
            originalFile = originalFile,
            minAcceptableDim = minAcceptableCacheDim,
            allowVideoPoster = allowVideoPoster,
        )
        // 缓存缩略图已由 ThumbnailWorker 校正方向；原图需校正 EXIF 旋转
        if (resolved.absolutePath != originalFile.absolutePath) {
            val cached = RobustImageDecode.decodeFile(resolved, maxDim = maxDim)
            if (cached != null) return cached
        }
        if (allowVideoPoster && originalFile.extension.lowercase() in VIDEO_EXTENSIONS) {
            return extractVideoKeyframe(originalFile, maxDim)
        }
        return RobustImageDecode.decodeFileWithExif(originalFile, maxDim = maxDim)
    }

    private fun extractVideoKeyframe(videoFile: File, maxDim: Int): Bitmap? {
        if (!videoFile.isFile) return null
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            val raw = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    1_000_000L,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxDim,
                    maxDim,
                ) ?: retriever.getScaledFrameAtTime(
                    0L,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxDim,
                    maxDim,
                )
            } else {
                retriever.getFrameAtTime(1_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            if (raw != null && raw.config != Bitmap.Config.ARGB_8888) {
                raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() }
            } else {
                raw
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
