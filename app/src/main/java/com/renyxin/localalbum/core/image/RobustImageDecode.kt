package com.renyxin.localalbum.core.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.RandomAccessFile

/**
 * 图像解码的统一回退链：BitmapFactory 优先，返回 null 时回退 ImageDecoder。
 *
 * BitmapFactory 在部分设备/系统版本上无法解码 16-bit PNG（ComfyUI 等 AI 生成器的
 * 常见输出），返回 null；ImageDecoder 原生支持这类编码并按目标采样规整化。
 * 两条链都失败才视为文件不可解码（此时调用方可判定文件损坏）。
 *
 * 回退链保证产出 ARGB_8888 软件位图：后续像素读取（getPixels）与再缩放
 * 都要求该配置，ImageDecoder 在宽色域源上可能给出 RGBA_F16。
 */
object RobustImageDecode {

    /** 路径解码（语义分析等）：先按 maxDim 采样解码，bounds/解码失败再走 ImageDecoder。 */
    fun decodeFile(file: File, maxDim: Int): Bitmap? {
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = powerOfTwoSample(bounds.outWidth, bounds.outHeight, maxDim)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)?.let { return it }
        }
        return decodeViaImageDecoder(ImageDecoder.createSource(file), maxDim)
    }

    /**
     * 方向感知路径解码（人脸/语义等方向敏感链路）：
     * 采样解码后读取 EXIF Orientation 并将竖拍/镜像照片转正，避免 BitmapFactory
     * 忽略 EXIF 导致侧躺人脸漏检。ImageDecoder 兜底链本身已处理方向。
     */
    fun decodeFileWithExif(file: File, maxDim: Int): Bitmap? {
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = powerOfTwoSample(bounds.outWidth, bounds.outHeight, maxDim)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = BitmapFactory.decodeFile(file.absolutePath, opts)
            if (bitmap != null) {
                return applyExifOrientation(bitmap, file)
            }
        }
        // ImageDecoder 默认自动应用 EXIF 方向，无需二次旋转
        return decodeViaImageDecoder(ImageDecoder.createSource(file), maxDim)
    }

    private fun applyExifOrientation(bitmap: Bitmap, file: File): Bitmap {
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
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

    /**
     * 精确缩放解码（OCR 等分辨率敏感链路）：最长边精确缩放到 maxDim。
     *
     * [decodeFile] 的 BitmapFactory 主链只能按 2 的幂采样，结果最长边落在
     * maxDim/2 ~ maxDim 之间（1080×2400 截图在 maxDim=1280 下只得 540×1200，
     * 平白丢掉近一倍线性分辨率，小字直接变糊）。本函数首选 ImageDecoder
     * setTargetSize（单次解码内完成采样+缩放），失败回退 2 的幂采样 +
     * createScaledBitmap 两步缩放。最长边本就不超过 maxDim 的图走 [decodeFile] 原样返回。
     */
    fun decodeFileScaled(file: File, maxDim: Int): Bitmap? {
        require(maxDim > 0) { "maxDim must be positive: $maxDim" }
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0 && maxOf(bounds.outWidth, bounds.outHeight) <= maxDim) {
            return decodeFile(file, maxDim)
        }

        val viaImageDecoder = runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val srcW = info.size.width
                val srcH = info.size.height
                if (srcW > 0 && srcH > 0 && maxOf(srcW, srcH) > maxDim) {
                    val (targetW, targetH) = computeScaledTargetDimensions(srcW, srcH, maxDim)
                    decoder.setTargetSize(targetW, targetH)
                }
            }.asArgb8888()
        }.getOrNull()
        if (viaImageDecoder != null) return viaImageDecoder

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // 兜底链：2 的幂采样留 2 倍余量解码，再精确缩到目标尺寸
        val sampled = decodeFile(file, maxDim * 2) ?: return null
        val sampledMax = maxOf(sampled.width, sampled.height)
        if (sampledMax <= maxDim) return sampled
        val (targetW, targetH) = computeScaledTargetDimensions(sampled.width, sampled.height, maxDim)
        return Bitmap.createScaledBitmap(sampled, targetW, targetH, true)
    }

    /**
     * 精确缩放 + EXIF 方向校正解码（OCR / 换脸等分辨率敏感链路）：
     * ImageDecoder 主链自动处理 EXIF 方向且一步缩放，目标尺寸基于旋转后的 `info.size` 计算以防竖拍图拉伸变形；
     * 仅在回退 BitmapFactory 路径时应用 EXIF 旋转，避免重复旋转。
     */
    fun decodeFileScaledWithExif(file: File, maxDim: Int): Bitmap? {
        require(maxDim > 0) { "maxDim must be positive: $maxDim" }
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0 && maxOf(bounds.outWidth, bounds.outHeight) <= maxDim) {
            return decodeFileWithExif(file, maxDim)
        }

        val viaImageDecoder = runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val srcW = info.size.width
                val srcH = info.size.height
                if (srcW > 0 && srcH > 0 && maxOf(srcW, srcH) > maxDim) {
                    val (targetW, targetH) = computeScaledTargetDimensions(srcW, srcH, maxDim)
                    decoder.setTargetSize(targetW, targetH)
                }
            }.asArgb8888()
        }.getOrNull()
        if (viaImageDecoder != null) return viaImageDecoder

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sampled = decodeFileWithExif(file, maxDim * 2) ?: return null
        val sampledMax = maxOf(sampled.width, sampled.height)
        if (sampledMax <= maxDim) return sampled
        val (targetW, targetH) = computeScaledTargetDimensions(sampled.width, sampled.height, maxDim)
        return Bitmap.createScaledBitmap(sampled, targetW, targetH, true)
    }

    internal fun computeScaledTargetDimensions(srcW: Int, srcH: Int, maxDim: Int): Pair<Int, Int> {
        require(srcW > 0 && srcH > 0 && maxDim > 0) {
            "Dimensions must be positive: ${srcW}x${srcH}, maxDim=$maxDim"
        }
        val maxSide = maxOf(srcW, srcH)
        if (maxSide <= maxDim) return srcW to srcH
        val scale = maxDim.toFloat() / maxSide
        return (srcW * scale).toInt().coerceAtLeast(1) to (srcH * scale).toInt().coerceAtLeast(1)
    }

    /**
     * 方形封面裁剪专用的方向感知解码（缩略图生成 / 远程兜底）：
     * 按最短边 ≥ targetPx 采样（保留 pixel-budget 安全保护），避免竖图/截图/长图
     * 被过采样到远低于 targetPx 后再被居中裁剪强行放大发糊。
     */
    fun decodeFileWithExifForCover(file: File, targetPx: Int): Bitmap? {
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = powerOfTwoSampleForCover(bounds.outWidth, bounds.outHeight, targetPx)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = BitmapFactory.decodeFile(file.absolutePath, opts)
            if (bitmap != null) {
                return applyExifOrientation(bitmap, file)
            }
        }
        return decodeViaImageDecoder(ImageDecoder.createSource(file), targetPx, cropSquare = true)
    }

    /**
     * 已校验 fd 解码（缩略图生成）：BitmapFactory 主链沿用单 fd 语义（每次解码前 seek(0)），
     * 并按 EXIF Orientation 转正；ImageDecoder 没有 FileDescriptor 重载，bounds 或解码失败时
     * 兜底按 [canonicalPath] 打开并自动应用 EXIF 方向。
     * 调用方（generateThumbnailSync）在解码后仍做 before/after/path 三重签名校验，
     * 兜底期间文件被替换的情况依旧会被拒绝发布。
     */
    fun decodeFd(
        source: RandomAccessFile,
        canonicalPath: String,
        targetPx: Int,
        cropSquare: Boolean = false,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decodeFdWithDup(source, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = if (cropSquare) {
                    powerOfTwoSampleForCover(bounds.outWidth, bounds.outHeight, targetPx)
                } else {
                    powerOfTwoSample(bounds.outWidth, bounds.outHeight, targetPx)
                }
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decodeFdWithDup(source, opts)?.let { decoded ->
                return applyExifOrientation(decoded, File(canonicalPath))
            }
        }
        val decoded = runCatching {
            decodeViaImageDecoder(
                ImageDecoder.createSource(File(canonicalPath)),
                targetPx,
                cropSquare = cropSquare,
            )
        }.getOrNull()
        source.seek(0L)
        return decoded
    }

    private fun decodeFdWithDup(source: RandomAccessFile, opts: BitmapFactory.Options): Bitmap? {
        source.seek(0L)
        val dup = runCatching { ParcelFileDescriptor.dup(source.fd) }.getOrNull()
        return if (dup != null) {
            dup.use { pfd -> BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, opts) }
        } else {
            BitmapFactory.decodeFileDescriptor(source.fd, null, opts)
        }
    }

    /** 16-bit PNG / AVIF / 10-bit HEIC 等编码：BitmapFactory 拒绝，ImageDecoder 兜底。 */
    private fun decodeViaImageDecoder(
        imageSource: ImageDecoder.Source,
        maxDim: Int,
        cropSquare: Boolean = false,
    ): Bitmap? =
        runCatching {
            val decoded = ImageDecoder.decodeBitmap(imageSource) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(
                    if (cropSquare) {
                        powerOfTwoSampleForCover(info.size.width, info.size.height, maxDim)
                    } else {
                        powerOfTwoSample(info.size.width, info.size.height, maxDim)
                    },
                )
            }
            decoded.asArgb8888()
        }.getOrNull()

    private fun Bitmap.asArgb8888(): Bitmap {
        if (config == Bitmap.Config.ARGB_8888) return this
        val converted = copy(Bitmap.Config.ARGB_8888, false) ?: return this
        if (converted !== this && !isRecycled) recycle()
        return converted
    }

    internal fun powerOfTwoSampleForCover(
        width: Int,
        height: Int,
        targetPx: Int,
        maxDecodedPixels: Long = 4_000_000L,
    ): Int {
        if (width <= 0 || height <= 0 || targetPx <= 0) return 1
        val minSide = minOf(width, height)
        var sample = 1
        while (minSide / (sample * 2) >= targetPx) {
            sample *= 2
        }
        // Pixel-budget safety guard for extreme strips (e.g. 1080×80000 long screenshots)
        while ((width.toLong() / sample) * (height.toLong() / sample) > maxDecodedPixels && sample < 64) {
            sample *= 2
        }
        return sample
    }

    private fun powerOfTwoSample(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        while (width / sample > maxDim || height / sample > maxDim) sample *= 2
        return sample
    }
}
