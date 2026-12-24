package com.renyxin.localalbum.core.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import com.renyxin.localalbum.core.storage.ExternalShareCache
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.RemoteCacheManager
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageMediaDataSource
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.ThumbnailCacheDao
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale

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

    @Volatile
    private var backendRegistry: StorageBackendRegistry? = null

    @Volatile
    private var shareCache: ExternalShareCache? = null

    @Volatile
    private var remoteCacheManager: RemoteCacheManager? = null

    fun initialize(
        mediaDao: MediaDao,
        thumbnailCacheDao: ThumbnailCacheDao,
        backendRegistry: StorageBackendRegistry? = null,
        shareCache: ExternalShareCache? = null,
        remoteCacheManager: RemoteCacheManager? = null,
    ) {
        this.mediaDao = mediaDao
        this.thumbnailCacheDao = thumbnailCacheDao
        this.backendRegistry = backendRegistry
        this.shareCache = shareCache
        this.remoteCacheManager = remoteCacheManager
    }

    /** 仅用于测试重置。 */
    internal fun resetForTest() {
        mediaDao = null
        thumbnailCacheDao = null
        backendRegistry = null
        shareCache = null
        remoteCacheManager = null
    }

    /**
     * 解析分析用源图文件：优先返回已就绪且保留完整宽高比的 1280px `preview` 缓存文件，
     * 否则返回原文件。仅当 [allowCroppedGridFallback] 为 true 且 [minAcceptableDim] <= 256 时
     * （例如本身执行中心正方形裁剪的 224px 模型），才允许复用 256×256 居中裁剪的 `grid` 缩略图。
     */
    suspend fun resolveReadableImageFile(
        originalFile: File,
        minAcceptableDim: Int = 512,
        allowVideoPoster: Boolean = false,
        allowCroppedGridFallback: Boolean = false,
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

        // 1. 优先查 1280px preview 缓存（已带 EXIF 旋转校正且保留完整宽高比，清晰度足够 Semantic / Face / Quality / Scene）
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

        // 2. SIZE_GRID 是 256×256 居中裁剪的方形图：仅在调用方显式声明允许裁剪回退且分辨率要求 ≤256px 时使用，
        //    禁止静态照片在 allowVideoPoster=true 时误退化为方形裁剪图，避免人脸/头像/质量/336语义画面截断错位。
        if (allowCroppedGridFallback && minAcceptableDim <= 256) {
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

    /** 解码分析位图：优先命中完整比例预览缓存；对视频若尚无预览缓存则抽取完整比例关键帧；否则按 [maxDim] 与 EXIF 方向解码原图。 */
    suspend fun decodeForAnalysis(
        originalFile: File,
        maxDim: Int,
        minAcceptableCacheDim: Int = maxDim,
        allowVideoPoster: Boolean = false,
        allowCroppedGridFallback: Boolean = false,
    ): Bitmap? {
        val resolved = resolveReadableImageFile(
            originalFile = originalFile,
            minAcceptableDim = minAcceptableCacheDim,
            allowVideoPoster = allowVideoPoster,
            allowCroppedGridFallback = allowCroppedGridFallback,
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

    /**
     * 路径字符串入口（支持 `ext://` 外置媒体与本地路径）。绝不将 `ext://` 经由 `File(extPath)` 损坏。
     */
    suspend fun resolveReadableImageFile(
        filePath: String,
        minAcceptableDim: Int = 512,
        allowVideoPoster: Boolean = false,
        allowCroppedGridFallback: Boolean = false,
        backendRegistryOverride: StorageBackendRegistry? = null,
        shareCacheOverride: ExternalShareCache? = null,
    ): File? {
        if (!MediaLocator.isExternalPath(filePath)) {
            return resolveReadableImageFile(
                originalFile = File(filePath),
                minAcceptableDim = minAcceptableDim,
                allowVideoPoster = allowVideoPoster,
                allowCroppedGridFallback = allowCroppedGridFallback,
            )
        }
        val mDao = mediaDao
        val cacheDao = thumbnailCacheDao
        val entity = mDao?.let { runCatching { it.getByFilePathLight(filePath) }.getOrNull() }
        val ext = filePath.substringAfterLast('/', "").substringAfterLast('.', "").lowercase(Locale.ROOT)
        val isVideo = entity?.mediaType == com.renyxin.localalbum.core.model.MediaType.VIDEO ||
            ext in VIDEO_EXTENSIONS
        if (isVideo && !allowVideoPoster) return null

        val l2 = remoteCacheManager
        if (l2 != null) {
            l2.getCachedThumb(filePath, ThumbnailIdentity.SIZE_PREVIEW)
                ?.takeIf { it.isFile && it.length() > 0L }
                ?.let { return it }
            if (allowCroppedGridFallback && minAcceptableDim <= 256) {
                l2.getCachedThumb(filePath, ThumbnailIdentity.SIZE_GRID)
                    ?.takeIf { it.isFile && it.length() > 0L }
                    ?.let { return it }
            }
            if (!isVideo) {
                l2.getCachedOriginal(filePath, interactive = false)
                    ?.takeIf { it.isFile && it.length() > 0L }
                    ?.let { return it }
            }
        }

        if (entity != null && cacheDao != null) {
            val mediaKind = if (isVideo) ThumbnailIdentity.MEDIA_VIDEO else ThumbnailIdentity.MEDIA_IMAGE
            val sourceVersion = com.renyxin.localalbum.core.thumbnail.SourceVersionCodec.encode(
                entity.modifiedAtMs,
                entity.fileSize,
                entity.fingerprintHead,
            )
            val preview = runCatching {
                cacheDao.getReady(
                    filePath = filePath,
                    sizeClass = ThumbnailIdentity.SIZE_PREVIEW,
                    sourceVersion = sourceVersion,
                    mediaType = mediaKind,
                )
            }.getOrNull()
            if (preview != null) {
                val cachedFile = File(preview.path)
                if (cachedFile.isFile && cachedFile.length() > 0L) return cachedFile
            }
            if (allowCroppedGridFallback && minAcceptableDim <= 256) {
                val grid = runCatching {
                    cacheDao.getReady(
                        filePath = filePath,
                        sizeClass = ThumbnailIdentity.SIZE_GRID,
                        sourceVersion = sourceVersion,
                        mediaType = mediaKind,
                    )
                }.getOrNull()
                if (grid != null) {
                    val cachedFile = File(grid.path)
                    if (cachedFile.isFile && cachedFile.length() > 0L) return cachedFile
                }
            }
        }

        if (isVideo) return null
        val activeShareCache = shareCacheOverride ?: shareCache
        if (activeShareCache != null) {
            return activeShareCache.getOrFetch(filePath)
        }
        // Fallback when only backendRegistry is supplied (e.g. unit test without shareCache)
        val activeRegistry = backendRegistryOverride ?: backendRegistry ?: return null
        val (backend, relPath) = activeRegistry.getForExternalPath(filePath) ?: return null
        val localCache = ExternalShareCache(
            cacheDir = java.nio.file.Files.createTempDirectory("localalbum_analysis_").toFile().apply { deleteOnExit() },
            backendRegistry = activeRegistry,
        )
        return runCatching {
            val fetched = localCache.getOrFetch(MediaLocator.toExternalPath(backend.libraryId, relPath))
            fetched?.apply { deleteOnExit() }
        }.getOrNull()
    }

    /**
     * 路径字符串解码入口（支持 `ext://` 外置媒体与本地路径）。
     */
    suspend fun decodeForAnalysis(
        filePath: String,
        maxDim: Int,
        minAcceptableCacheDim: Int = maxDim,
        allowVideoPoster: Boolean = false,
        allowCroppedGridFallback: Boolean = false,
        backendRegistryOverride: StorageBackendRegistry? = null,
        shareCacheOverride: ExternalShareCache? = null,
    ): Bitmap? {
        if (!MediaLocator.isExternalPath(filePath)) {
            return decodeForAnalysis(
                originalFile = File(filePath),
                maxDim = maxDim,
                minAcceptableCacheDim = minAcceptableCacheDim,
                allowVideoPoster = allowVideoPoster,
                allowCroppedGridFallback = allowCroppedGridFallback,
            )
        }
        val mDao = mediaDao
        val cacheDao = thumbnailCacheDao
        val entity = mDao?.let { runCatching { it.getByFilePathLight(filePath) }.getOrNull() }
        val ext = filePath.substringAfterLast('/', "").substringAfterLast('.', "").lowercase(Locale.ROOT)
        val isVideo = entity?.mediaType == com.renyxin.localalbum.core.model.MediaType.VIDEO ||
            ext in VIDEO_EXTENSIONS
        if (isVideo && !allowVideoPoster) return null

        val l2 = remoteCacheManager
        if (l2 != null) {
            l2.getCachedThumb(filePath, ThumbnailIdentity.SIZE_PREVIEW)
                ?.takeIf { it.isFile && it.length() > 0L }
                ?.let { cached ->
                    RobustImageDecode.decodeFile(cached, maxDim = maxDim)?.let { return it }
                }
            if (allowCroppedGridFallback && minAcceptableCacheDim <= 256) {
                l2.getCachedThumb(filePath, ThumbnailIdentity.SIZE_GRID)
                    ?.takeIf { it.isFile && it.length() > 0L }
                    ?.let { cached ->
                        RobustImageDecode.decodeFile(cached, maxDim = maxDim)?.let { return it }
                    }
            }
            if (!isVideo) {
                l2.getCachedOriginal(filePath, interactive = false)
                    ?.takeIf { it.isFile && it.length() > 0L }
                    ?.let { orig ->
                        RobustImageDecode.decodeFileWithExif(orig, maxDim = maxDim)?.let { return it }
                    }
            }
        }

        // 1. Local ThumbnailCacheDao check
        if (entity != null && cacheDao != null) {
            val mediaKind = if (isVideo) ThumbnailIdentity.MEDIA_VIDEO else ThumbnailIdentity.MEDIA_IMAGE
            val sourceVersion = com.renyxin.localalbum.core.thumbnail.SourceVersionCodec.encode(
                entity.modifiedAtMs,
                entity.fileSize,
                entity.fingerprintHead,
            )
            val preview = runCatching {
                cacheDao.getReady(
                    filePath = filePath,
                    sizeClass = ThumbnailIdentity.SIZE_PREVIEW,
                    sourceVersion = sourceVersion,
                    mediaType = mediaKind,
                )
            }.getOrNull()
            if (preview != null) {
                val cachedFile = File(preview.path)
                if (cachedFile.isFile && cachedFile.length() > 0L) {
                    RobustImageDecode.decodeFile(cachedFile, maxDim = maxDim)?.let { return it }
                }
            }
            if (allowCroppedGridFallback && minAcceptableCacheDim <= 256) {
                val grid = runCatching {
                    cacheDao.getReady(
                        filePath = filePath,
                        sizeClass = ThumbnailIdentity.SIZE_GRID,
                        sourceVersion = sourceVersion,
                        mediaType = mediaKind,
                    )
                }.getOrNull()
                if (grid != null) {
                    val cachedFile = File(grid.path)
                    if (cachedFile.isFile && cachedFile.length() > 0L) {
                        RobustImageDecode.decodeFile(cachedFile, maxDim = maxDim)?.let { return it }
                    }
                }
            }
        }

        val activeRegistry = backendRegistryOverride ?: backendRegistry
        val backendPair = activeRegistry?.getForExternalPath(filePath)

        // 2. Remote `.localalbum/thumbs/{preview,grid}` check
        val mediaKey = entity?.mediaKey?.takeIf { it.isNotBlank() }
        if (backendPair != null && mediaKey != null) {
            val (backend, _) = backendPair
            val previewRel = runCatching { MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_PREVIEW, mediaKey) }.getOrNull()
            if (previewRel != null) {
                decodeStreamSampled(backend, previewRel, maxDim, applyExif = false)?.let { return it }
            }
            if (allowCroppedGridFallback && minAcceptableCacheDim <= 256) {
                val gridRel = runCatching { MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, mediaKey) }.getOrNull()
                if (gridRel != null) {
                    decodeStreamSampled(backend, gridRel, maxDim, applyExif = false)?.let { return it }
                }
            }
        }

        // 3. Video keyframe via StorageMediaDataSource
        if (isVideo) {
            val (backend, relPath) = backendPair ?: return null
            val reader = runCatching { backend.openRandomAccess(relPath) }.getOrNull() ?: return null
            return StorageMediaDataSource(reader).use { ds ->
                extractVideoKeyframeFromDataSource(ds, maxDim)
            }
        }

        // 4. Image via ExternalShareCache or backend stream
        val activeShareCache = shareCacheOverride ?: shareCache
        if (activeShareCache != null) {
            val cached = activeShareCache.getOrFetch(filePath)
            if (cached != null) {
                RobustImageDecode.decodeFileWithExif(cached, maxDim = maxDim)?.let { return it }
            }
        }
        val (backend, relPath) = backendPair ?: return null
        return decodeStreamSampled(backend, relPath, maxDim, applyExif = true)
    }

    private suspend fun decodeStreamSampled(
        backend: com.renyxin.localalbum.core.storage.StorageBackend,
        relPath: String,
        maxDim: Int,
        applyExif: Boolean,
    ): Bitmap? = runCatching {
        val bytes = backend.openInputStream(relPath).use { it.readBytes() }
        if (bytes.isEmpty()) return@runCatching null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@runCatching null
        if (!applyExif) return@runCatching decoded
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        applyExifOrientation(decoded, orientation)
    }.getOrNull()

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    private fun extractVideoKeyframeFromDataSource(dataSource: MediaDataSource, maxDim: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(dataSource)
            extractFrameFromRetriever(retriever, maxDim)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractVideoKeyframe(videoFile: File, maxDim: Int): Bitmap? {
        if (!videoFile.isFile) return null
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            extractFrameFromRetriever(retriever, maxDim)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractFrameFromRetriever(retriever: MediaMetadataRetriever, maxDim: Int): Bitmap? {
        val raw = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                1_000_000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                maxDim,
                maxDim,
            ) ?: retriever.getScaledFrameAtTime(
                0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                maxDim,
                maxDim,
            )
        } else {
            retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }
        return if (raw != null && raw.config != Bitmap.Config.ARGB_8888) {
            raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() }
        } else {
            raw
        }
    }
}
