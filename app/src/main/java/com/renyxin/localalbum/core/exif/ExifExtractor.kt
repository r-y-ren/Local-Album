package com.renyxin.localalbum.core.exif

import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import java.io.File
import java.io.InputStream
import java.util.Locale
import kotlin.math.abs

/**
 * EXIF 元数据提取器：从图片文件中读取完整 EXIF 信息。
 */
object ExifExtractor {

    data class ExifInfo(
        val fileName: String,
        val fileSize: Long,
        val imageWidth: Int? = null,
        val imageHeight: Int? = null,
        val make: String? = null,
        val model: String? = null,
        val aperture: String? = null,
        val focalLength: String? = null,
        val iso: String? = null,
        val exposureTime: String? = null,
        val dateTimeOriginal: String? = null,
        val gpsLatitude: String? = null,
        val gpsLongitude: String? = null,
        val gpsAltitude: String? = null,
        val software: String? = null,
        val orientation: String? = null,
        val whiteBalance: String? = null,
        val colorSpace: String? = null,
        val sceneCaptureType: String? = null,
    )

    fun extract(filePath: String): ExifInfo? {
        if (MediaLocator.isExternalPath(filePath)) return null
        val file = File(filePath)
        if (!file.exists()) return null

        val fileName = file.name
        val fileSize = file.length()

        return runCatching {
            val exif = ExifInterface(filePath)
            buildExifInfo(fileName = fileName, fileSize = fileSize, exif = exif)
        }.onFailure { e ->
            Log.w("ExifExtractor", "Failed to read EXIF from $filePath: ${e.message}")
        }.getOrNull()
    }

    fun extract(
        inputStream: InputStream,
        fileName: String,
        fileSize: Long,
    ): ExifInfo? = runCatching {
        val exif = ExifInterface(inputStream)
        buildExifInfo(fileName = fileName, fileSize = fileSize, exif = exif)
    }.onFailure { e ->
        Log.w("ExifExtractor", "Failed to read EXIF from stream ($fileName): ${e.message}")
    }.getOrNull()

    suspend fun extractFromPath(
        filePath: String,
        backendRegistry: StorageBackendRegistry? = null,
    ): ExifInfo? {
        if (!MediaLocator.isExternalPath(filePath)) {
            return extract(filePath)
        }
        val registry = backendRegistry ?: return null
        val (backend, relPath) = registry.getForExternalPath(filePath) ?: return null
        val stat = runCatching { backend.stat(relPath) }.getOrNull()
        val fileName = relPath.substringAfterLast('/')
        val fileSize = stat?.byteSize ?: 0L
        return runCatching {
            backend.openInputStream(relPath).buffered().use { stream ->
                extract(stream, fileName = fileName, fileSize = fileSize)
            }
        }.getOrNull()
    }

    private fun buildExifInfo(
        fileName: String,
        fileSize: Long,
        exif: ExifInterface,
    ): ExifInfo = ExifInfo(
        fileName = fileName,
        fileSize = fileSize,
        imageWidth = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, -1)
            .takeIf { it > 0 },
        imageHeight = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, -1)
            .takeIf { it > 0 },
        make = exif.getAttribute(ExifInterface.TAG_MAKE),
        model = exif.getAttribute(ExifInterface.TAG_MODEL),
        // EXIF 有理数（形如 "22/10"）在此换算为可读值，避免信息面板显示原始分数（审计 F-P2-5）。
        aperture = formatRationalField(exif.getAttribute(ExifInterface.TAG_F_NUMBER)),
        focalLength = formatRationalField(exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)),
        iso = exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY),
        exposureTime = formatExposure(exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)),
        dateTimeOriginal = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
        gpsLatitude = formatGpsCoordinate(
            raw = exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE),
            ref = exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF),
            negativeRef = "S",
        ),
        gpsLongitude = formatGpsCoordinate(
            raw = exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE),
            ref = exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF),
            negativeRef = "W",
        ),
        gpsAltitude = formatGpsAltitude(
            raw = exif.getAttribute(ExifInterface.TAG_GPS_ALTITUDE),
            ref = exif.getAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF),
        ),
        software = exif.getAttribute(ExifInterface.TAG_SOFTWARE),
        orientation = exif.getAttribute(ExifInterface.TAG_ORIENTATION),
        whiteBalance = exif.getAttribute(ExifInterface.TAG_WHITE_BALANCE),
        colorSpace = exif.getAttribute(ExifInterface.TAG_COLOR_SPACE),
        sceneCaptureType = exif.getAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE),
    )

    // ---- EXIF 有理数解析（审计 F-P2-5） ----

    /** "a/b" 或纯数字 → Double；分母为 0、非有限值或格式异常返回 null。 */
    internal fun rationalToDouble(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        return try {
            val slash = trimmed.indexOf('/')
            val result = if (slash <= 0) {
                trimmed.toDouble()
            } else {
                val numerator = trimmed.substring(0, slash).trim().toDouble()
                val denominator = trimmed.substring(slash + 1).trim().toDouble()
                if (denominator == 0.0) null else numerator / denominator
            }
            result?.takeIf { it.isFinite() }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun formatNumber(value: Double): String {
        val normalized = if (value == 0.0) 0.0 else value
        if (normalized == normalized.toLong().toDouble()) {
            return normalized.toLong().toString()
        }
        val formatted = String.format(Locale.US, "%.1f", normalized)
        return if (formatted == "-0.0") "0.0" else formatted
    }

    private fun formatRationalField(raw: String?): String? =
        rationalToDouble(raw)?.let { formatNumber(it) } ?: raw?.takeIf { it.isNotBlank() }

    private fun formatExposure(raw: String?): String? {
        val seconds = rationalToDouble(raw) ?: return raw?.takeIf { it.isNotBlank() }
        return when {
            seconds > 0 && seconds < 1 -> {
                val denom = Math.round(1.0 / seconds)
                if (denom >= 1L) "1/$denom s" else "${formatNumber(seconds)} s"
            }
            seconds >= 1 -> "${formatNumber(seconds)} s"
            else -> raw?.takeIf { it.isNotBlank() }
        }
    }

    /** 度分秒有理数（"deg/1,min/1,sec/100"）结合半球参考位（N/S/E/W）→ 带符号十进制度。 */
    internal fun formatGpsCoordinate(
        raw: String?,
        ref: String?,
        negativeRef: String,
    ): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val parts = trimmed.split(',', ' ')
            .filter { it.isNotEmpty() }
            .mapNotNull { rationalToDouble(it) }
        if (parts.size < 3) return trimmed
        val rawSign = if (java.lang.Double.doubleToRawLongBits(parts[0]) < 0L) -1.0 else 1.0
        val magnitude = abs(parts[0]) + abs(parts[1]) / 60.0 + abs(parts[2]) / 3600.0
        if (!magnitude.isFinite()) return null
        val isNegRef = ref?.trim()?.equals(negativeRef, ignoreCase = true) == true
        val signed = if (isNegRef || rawSign < 0.0) -magnitude else magnitude
        val normalized = if (abs(signed) < 0.000005) 0.0 else signed
        return String.format(Locale.US, "%.5f", normalized)
    }

    /** GPS 海拔有理数结合参考位（"1" 表示海平面以下）→ 带符号米制字符串。 */
    internal fun formatGpsAltitude(raw: String?, ref: String?): String? {
        val value = rationalToDouble(raw)
            ?: return raw?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it m" }
        val signed = if (ref?.trim() == "1" && value > 0.0) -value else value
        val normalized = if (signed == 0.0) 0.0 else signed
        return "${formatNumber(normalized)} m"
    }

    fun formatExifInfo(info: ExifInfo): List<Pair<String, String>> {        val result = mutableListOf<Pair<String, String>>()
        result += "文件名" to info.fileName
        result += "文件大小" to formatFileSize(info.fileSize)
        info.imageWidth?.let { w ->
            info.imageHeight?.let { h ->
                result += "分辨率" to "${w}x${h}"
            }
        }
        info.make?.let { result += "设备品牌" to it }
        info.model?.let { result += "设备型号" to it }
        info.aperture?.let { result += "光圈" to "f/$it" }
        info.focalLength?.let { result += "焦距" to "${it}mm" }
        info.iso?.let { result += "ISO" to it }
        info.exposureTime?.let { result += "曝光时间" to it }
        info.dateTimeOriginal?.let { result += "拍摄时间" to it }
        info.software?.let { result += "软件" to it }
        info.orientation?.let { result += "方向" to it }
        info.whiteBalance?.let { result += "白平衡" to it }
        info.colorSpace?.let { result += "色彩空间" to it }
        info.sceneCaptureType?.let { result += "场景类型" to it }
        info.gpsLatitude?.let { result += "GPS纬度" to it }
        info.gpsLongitude?.let { result += "GPS经度" to it }
        info.gpsAltitude?.let { result += "GPS海拔" to it }
        return result
    }

    private fun formatFileSize(bytes: Long): String {
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1 -> String.format(Locale.US, "%.2f MB", mb)
            kb >= 1 -> String.format(Locale.US, "%.1f KB", kb)
            else -> "$bytes B"
        }
    }
}
