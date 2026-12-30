package com.renyxin.localalbum.core.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * Shared thumbnail decoding/encoding helpers for remote storage backends:
 * - Fast EXIF embedded-thumbnail extraction for JPEGs (reads only the leading `128 KiB`
 *   instead of pulling 4–15 MB originals over SMB).
 * - Consistent center-crop/fit scaling and lossy WebP encoding.
 */
object RemoteThumbExtractor {
    private const val EXIF_HEAD_BYTES = 128 * 1024
    private const val MIN_EXIF_THUMB_DIM_PX = 240
    private const val WEBP_QUALITY = 80
    private val JPEG_EXTS = setOf("jpg", "jpeg", "jpe")

    fun isJpegPath(pathOrName: String): Boolean {
        val ext = pathOrName
            .substringAfterLast('/', pathOrName)
            .substringAfterLast('.', "")
            .lowercase(Locale.ROOT)
        return ext in JPEG_EXTS
    }

    /**
     * Reads at most `128 KiB` from the start of a remote JPEG and extracts its embedded
     * EXIF thumbnail as WebP. Returns `null` when unavailable, too small, or un-decodable
     * so callers can cleanly fall back to full decoding.
     */
    suspend fun tryExtractExifThumbWebp(
        backend: StorageBackend,
        relPath: String,
        targetPx: Int,
        cropSquare: Boolean,
    ): ByteArray? {
        if (!isJpegPath(relPath)) return null
        return try {
            val headBytes = backend.openRandomAccess(relPath).use { reader ->
                val size = reader.length
                if (size <= 0L) return null
                val toRead = minOf(EXIF_HEAD_BYTES.toLong(), size).toInt()
                val buf = ByteArray(toRead)
                var offset = 0
                while (offset < toRead) {
                    val read = reader.readAt(offset.toLong(), buf, offset, toRead - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset <= 0) return null
                if (offset == buf.size) buf else buf.copyOf(offset)
            }
            val exif = ExifInterface(ByteArrayInputStream(headBytes))
            val thumbBytes = exif.thumbnailBytes ?: return null
            if (thumbBytes.isEmpty()) return null
            val decoded = BitmapFactory.decodeByteArray(thumbBytes, 0, thumbBytes.size) ?: return null
            if (minOf(decoded.width, decoded.height) < MIN_EXIF_THUMB_DIM_PX) {
                decoded.recycle()
                return null
            }
            val oriented = applyExifOrientation(decoded, exif)
            val scaled = scaleBitmapToTarget(oriented, targetPx, cropSquare = cropSquare)
            try {
                encodeWebpBytes(scaled).takeIf { it.isNotEmpty() }
            } finally {
                if (scaled !== oriented) scaled.recycle()
                if (oriented !== decoded) oriented.recycle()
                decoded.recycle()
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (SmbConnectionPool.isTransportOrSessionError(t)) {
                throw t
            }
            null
        }
    }

    fun scaleBitmapToTarget(src: Bitmap, targetPx: Int, cropSquare: Boolean): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        if (cropSquare) {
            val side = minOf(w, h)
            val x = (w - side) / 2
            val y = (h - side) / 2
            val cropped = Bitmap.createBitmap(src, x, y, side, side)
            if (side <= targetPx) return cropped
            return Bitmap.createScaledBitmap(cropped, targetPx, targetPx, true).also {
                if (it !== cropped) cropped.recycle()
            }
        }
        val maxDim = maxOf(w, h)
        if (maxDim <= targetPx) return src
        val scale = targetPx.toFloat() / maxDim.toFloat()
        val dstW = maxOf(1, (w * scale).toInt())
        val dstH = maxOf(1, (h * scale).toInt())
        return Bitmap.createScaledBitmap(src, dstW, dstH, true)
    }

    @Suppress("DEPRECATION")
    fun encodeWebpBytes(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, WEBP_QUALITY, out)
        return out.toByteArray()
    }

    private fun applyExifOrientation(bitmap: Bitmap, exif: ExifInterface): Bitmap {
        val orientation = exif.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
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
}
