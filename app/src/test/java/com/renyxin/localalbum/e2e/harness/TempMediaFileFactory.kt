package com.renyxin.localalbum.e2e.harness

import android.graphics.Bitmap
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Isolated per-test temporary media file factory for simulated-user E2E tests.
 *
 * Generates authentic, decodable PNG (with optional CRC32-valid `tEXt`/`iTXt`/`zTXt` AIGC chunks),
 * real JPEG with [ExifInterface] EXIF + GPS + UserComment metadata, minimal lossless WebP
 * thumbnails, ISO BMFF MP4 video stubs, corrupted files, duplicate byte pairs, and `.nomedia`
 * markers — supporting arbitrary nested paths, special characters (`#`, `?`, `%`, spaces), emojis,
 * and CJK filenames.
 */
class TempMediaFileFactory(
    existingRoot: File? = null,
    ownsTempRoot: Boolean = existingRoot == null,
) : Closeable {

    @Volatile
    var ownsTempRoot: Boolean = ownsTempRoot
        private set

    val tempRoot: File = existingRoot ?: Files.createTempDirectory("local_album_e2e_").toFile()

    /**
     * Releases deletion responsibility for [tempRoot] (used when transferring ownership to a
     * companion harness in backup/recovery flows so closing the old harness preserves shared files).
     */
    fun releaseTempRootOwnership() {
        ownsTempRoot = false
    }

    data class ExifSpec(
        val make: String? = null,
        val model: String? = null,
        val fNumber: String? = null,
        val focalLength: String? = null,
        val iso: String? = null,
        val exposureTime: String? = null,
        val dateTimeOriginal: String? = null,
        val gpsLatitude: String? = null,
        val gpsLatitudeRef: String? = null,
        val gpsLongitude: String? = null,
        val gpsLongitudeRef: String? = null,
        val gpsAltitude: String? = null,
        val gpsAltitudeRef: String? = null,
        val software: String? = null,
        val orientation: Int? = null,
        val userComment: String? = null,
        val imageDescription: String? = null,
    )

    sealed class PngTextChunk {
        abstract val key: String

        data class Text(override val key: String, val value: String) : PngTextChunk()
        data class IText(
            override val key: String,
            val value: String,
            val compressed: Boolean = false,
            val languageTag: String = "",
            val translatedKey: String = "",
        ) : PngTextChunk()

        data class ZText(override val key: String, val value: String) : PngTextChunk()
    }

    fun resolve(relativePath: String): File {
        val normalized = relativePath.trimStart('/')
        return File(tempRoot, normalized)
    }

    /**
     * Writes a genuine, decodable PNG file and inserts valid CRC32-checked text chunks strictly
     * after `IHDR` and before `IDAT`, so both Android `BitmapFactory`/Coil and
     * `AigcMetadataExtractor.extract()` parse it genuinely.
     */
    fun createPng(
        relativePath: String,
        width: Int = 16,
        height: Int = 16,
        color: Int = Color.rgb(64, 128, 224),
        textChunks: List<PngTextChunk> = emptyList(),
        lastModifiedMs: Long? = null,
    ): File {
        require(width > 0 && height > 0) { "PNG dimensions must be positive: ${width}x$height" }
        val file = prepareFile(relativePath)
        val bytes = encodePngBytes(width, height, color, textChunks)
        file.writeBytes(bytes)
        if (lastModifiedMs != null) {
            file.setLastModified(lastModifiedMs)
        }
        return file
    }

    /**
     * Writes a genuine, decodable JPEG file and optionally persists EXIF / GPS / UserComment tags
     * via [ExifInterface.saveAttributes], so both `ExifExtractor.extract()` and
     * `AigcMetadataExtractor.extract()` parse it genuinely.
     */
    fun createJpeg(
        relativePath: String,
        width: Int = 16,
        height: Int = 16,
        color: Int = Color.rgb(48, 168, 96),
        exif: ExifSpec? = null,
        userComment: String? = null,
        lastModifiedMs: Long? = null,
    ): File {
        require(width > 0 && height > 0) { "JPEG dimensions must be positive: ${width}x$height" }
        val file = prepareFile(relativePath)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            FileOutputStream(file).use { out ->
                val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
                check(ok) { "Failed to encode JPEG to ${file.absolutePath}" }
            }
        } finally {
            bitmap.recycle()
        }

        val effectiveUserComment = userComment ?: exif?.userComment
        if (exif != null || effectiveUserComment != null) {
            val exifInterface = ExifInterface(file.absolutePath)
            exif?.make?.let { exifInterface.setAttribute(ExifInterface.TAG_MAKE, it) }
            exif?.model?.let { exifInterface.setAttribute(ExifInterface.TAG_MODEL, it) }
            exif?.fNumber?.let {
                exifInterface.setAttribute(ExifInterface.TAG_F_NUMBER, normalizeExifDecimalOrRational(it))
            }
            exif?.focalLength?.let {
                exifInterface.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, normalizeExifRational(it))
            }
            exif?.iso?.let {
                exifInterface.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it)
            }
            exif?.exposureTime?.let {
                exifInterface.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, normalizeExifDecimalOrRational(it))
            }
            exif?.dateTimeOriginal?.let {
                exifInterface.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, it)
            }
            exif?.gpsLatitude?.let {
                exifInterface.setAttribute(ExifInterface.TAG_GPS_LATITUDE, it)
            }
            exif?.gpsLatitudeRef?.let {
                exifInterface.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, it)
            }
            exif?.gpsLongitude?.let {
                exifInterface.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, it)
            }
            exif?.gpsLongitudeRef?.let {
                exifInterface.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, it)
            }
            exif?.gpsAltitude?.let {
                exifInterface.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, normalizeExifRational(it))
            }
            exif?.gpsAltitudeRef?.let {
                exifInterface.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, it)
            }
            exif?.software?.let {
                exifInterface.setAttribute(ExifInterface.TAG_SOFTWARE, it)
            }
            exif?.orientation?.let {
                exifInterface.setAttribute(ExifInterface.TAG_ORIENTATION, it.toString())
            }
            exif?.imageDescription?.let {
                exifInterface.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, it)
            }
            effectiveUserComment?.let {
                exifInterface.setAttribute(ExifInterface.TAG_USER_COMMENT, it)
            }
            exifInterface.saveAttributes()
        }

        if (lastModifiedMs != null) {
            file.setLastModified(lastModifiedMs)
        }
        return file
    }

    /**
     * Creates a minimal valid WebP file (usable for `_grid_v5.webp` thumbnail cache entries).
     */
    fun createWebp(
        relativePath: String,
        width: Int = 16,
        height: Int = 16,
        color: Int = Color.rgb(96, 96, 128),
    ): File {
        val file = prepareFile(relativePath)
        val encoded = runCatching {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(color)
                val out = ByteArrayOutputStream()
                @Suppress("DEPRECATION")
                val ok = bitmap.compress(Bitmap.CompressFormat.WEBP, 80, out)
                if (ok && out.size() >= 12) out.toByteArray() else null
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
        file.writeBytes(encoded ?: MINIMAL_VALID_1X1_WEBP)
        return file
    }

    /**
     * Writes pre-encoded minimal valid WebP bytes without allocating/compressing a new `Bitmap`
     * per file — ideal for fast >1,000-row thumbnail cache seeding.
     */
    fun createFastWebp(relativePath: String): File {
        val file = prepareFile(relativePath)
        file.writeBytes(cachedThumbWebpBytes)
        return file
    }

    /**
     * Writes a minimal ISO BMFF MP4 container stub with a valid `ftypisom` header box.
     */
    fun createVideoStub(
        relativePath: String,
        sizeBytes: Int = 2048,
        lastModifiedMs: Long? = null,
    ): File {
        val file = prepareFile(relativePath)
        val header = byteArrayOf(
            // ftyp box: size = 24
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0x00, 0x00, 0x02, 0x00,
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '1'.code.toByte(),
            // free box header
            0x00, 0x00, 0x00, 0x08,
            'f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte(),
        )
        val finalSize = maxOf(sizeBytes, header.size)
        val payload = ByteArray(finalSize)
        header.copyInto(payload)
        file.writeBytes(payload)
        if (lastModifiedMs != null) {
            file.setLastModified(lastModifiedMs)
        }
        return file
    }

    /**
     * Writes arbitrary non-image bytes that fail `BitmapFactory.decodeFile()` and trigger Coil
     * `ErrorResult` in `FailedTasksScreen`.
     */
    fun createCorruptedFile(
        relativePath: String,
        bytes: ByteArray = byteArrayOf(0x00, 0x01, 0x02, 0xFF.toByte(), 0xFE.toByte(), 0x13, 0x37),
        lastModifiedMs: Long? = null,
    ): File {
        val file = prepareFile(relativePath)
        file.writeBytes(bytes)
        if (lastModifiedMs != null) {
            file.setLastModified(lastModifiedMs)
        }
        return file
    }

    /**
     * Creates a directory containing a `.nomedia` marker file.
     */
    fun createNomediaDir(relativeDir: String): File {
        val dir = resolve(relativeDir)
        dir.mkdirs()
        File(dir, ".nomedia").writeBytes(ByteArray(0))
        return dir
    }

    /**
     * Creates two byte-identical PNG files at [relPath1] and [relPath2] with identical SHA-256.
     */
    fun createDuplicatePair(
        relPath1: String,
        relPath2: String,
        width: Int = 16,
        height: Int = 16,
        color: Int = Color.rgb(210, 90, 140),
    ): Pair<File, File> {
        val bytes = encodePngBytes(width, height, color, emptyList())
        val first = prepareFile(relPath1).apply { writeBytes(bytes) }
        val second = prepareFile(relPath2).apply { writeBytes(bytes) }
        return first to second
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        return digest.joinToString("") { "%02x".format(it) }
    }

    override fun close() {
        if (ownsTempRoot) {
            tempRoot.deleteRecursively()
        }
    }

    private fun prepareFile(relativePath: String): File {
        val file = resolve(relativePath)
        file.parentFile?.mkdirs()
        return file
    }

    companion object {
        private val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )

        /** Minimal valid 1x1 lossless WebP image bytes (RIFF + WEBP + VP8L). */
        internal val MINIMAL_VALID_1X1_WEBP = byteArrayOf(
            0x52, 0x49, 0x46, 0x46, // RIFF
            0x1A, 0x00, 0x00, 0x00, // file size - 8
            0x57, 0x45, 0x42, 0x50, // WEBP
            0x56, 0x50, 0x38, 0x4C, // VP8L
            0x0D, 0x00, 0x00, 0x00, // chunk size
            0x2F, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        )

        /** Cached valid 16x16 WebP bytes encoded once per JVM process for fast bulk thumb seeding. */
        private val cachedThumbWebpBytes: ByteArray by lazy {
            runCatching {
                val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.rgb(96, 96, 128))
                    val out = ByteArrayOutputStream()
                    @Suppress("DEPRECATION")
                    val ok = bitmap.compress(Bitmap.CompressFormat.WEBP, 80, out)
                    if (ok && out.size() >= 12) out.toByteArray() else MINIMAL_VALID_1X1_WEBP
                } finally {
                    bitmap.recycle()
                }
            }.getOrDefault(MINIMAL_VALID_1X1_WEBP)
        }

        /**
         * Builds a raw ComfyUI `prompt` JSON string parseable by `AigcMetadataExtractor`
         * (usable in PNG `tEXt` chunks or JPEG EXIF `UserComment`).
         */
        fun comfyUiPromptJson(
            prompt: String,
            model: String = "sd_xl_base_1.0.safetensors",
            lora: String? = null,
            negativePrompt: String = "blurry, low quality",
        ): String {
            val escapedPrompt = escapeJson(prompt)
            val escapedNegative = escapeJson(negativePrompt)
            val escapedModel = escapeJson(model)
            val loraNode = if (!lora.isNullOrBlank()) {
                ""","5":{"class_type":"LoraLoader","inputs":{"lora_name":"${escapeJson(lora)}","strength_model":0.8}}"""
            } else {
                ""
            }
            return """
                {
                  "1":{"class_type":"CheckpointLoaderSimple","inputs":{"ckpt_name":"$escapedModel"}},
                  "2":{"class_type":"CLIPTextEncode","inputs":{"text":"$escapedPrompt","clip":["1",1]}},
                  "3":{"class_type":"CLIPTextEncode","inputs":{"text":"$escapedNegative","clip":["1",1]}},
                  "4":{"class_type":"KSampler","inputs":{"positive":["2",0],"negative":["3",0],"model":["1",0],"steps":28}}$loraNode
                }
            """.trimIndent()
        }

        /** Builds ComfyUI `prompt` JSON PNG chunk parseable by `AigcMetadataExtractor`. */
        fun comfyUiChunks(
            prompt: String,
            model: String = "sd_xl_base_1.0.safetensors",
            lora: String? = null,
            negativePrompt: String = "blurry, low quality",
        ): List<PngTextChunk> = listOf(
            PngTextChunk.Text(
                "prompt",
                comfyUiPromptJson(
                    prompt = prompt,
                    model = model,
                    lora = lora,
                    negativePrompt = negativePrompt,
                ),
            ),
        )

        /**
         * Builds raw Stable Diffusion WebUI / Forge `parameters` text parseable by
         * `AigcMetadataExtractor` (usable in PNG `tEXt` chunks or JPEG EXIF `UserComment`).
         */
        fun sdWebUiParametersText(
            prompt: String,
            negativePrompt: String = "lowres, bad hands",
            model: String = "ponyDiffusionV6XL",
            steps: Int = 28,
            lora: String? = null,
        ): String {
            val promptWithLora = if (!lora.isNullOrBlank()) "$prompt, <lora:$lora:0.8>" else prompt
            return buildString {
                appendLine(promptWithLora)
                appendLine("Negative prompt: $negativePrompt")
                append("Steps: $steps, Sampler: Euler a, CFG scale: 7, Seed: 42, Size: 1024x1024, Model: $model")
            }
        }

        /** Builds Stable Diffusion WebUI / Forge `parameters` PNG chunk. */
        fun sdWebUiChunks(
            prompt: String,
            negativePrompt: String = "lowres, bad hands",
            model: String = "ponyDiffusionV6XL",
            steps: Int = 28,
            lora: String? = null,
        ): List<PngTextChunk> = listOf(
            PngTextChunk.Text(
                "parameters",
                sdWebUiParametersText(
                    prompt = prompt,
                    negativePrompt = negativePrompt,
                    model = model,
                    steps = steps,
                    lora = lora,
                ),
            ),
        )

        /** Builds NovelAI PNG chunks (`Software`, `Description`, `Comment`, `Source`). */
        fun novelAiChunks(
            prompt: String,
            negativePrompt: String = "lowres, bad anatomy",
            source: String = "NovelAI Diffusion V3",
        ): List<PngTextChunk> {
            val commentJson = """{"prompt":"${escapeJson(prompt)}","uc":"${escapeJson(negativePrompt)}","steps":28}"""
            return listOf(
                PngTextChunk.Text("Software", "NovelAI"),
                PngTextChunk.Text("Source", source),
                PngTextChunk.Text("Description", prompt),
                PngTextChunk.Text("Comment", commentJson),
            )
        }

        private fun escapeJson(value: String): String = buildString(value.length) {
            for (c in value) {
                when (c) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(c)
                }
            }
        }

        /**
         * Encodes a valid 8-bit RGB PNG with exact CRC32 checksums and inserts [textChunks] right
         * after `IHDR` before `IDAT`.
         */
        fun encodePngBytes(
            width: Int,
            height: Int,
            color: Int,
            textChunks: List<PngTextChunk> = emptyList(),
        ): ByteArray {
            val out = ByteArrayOutputStream()
            val dos = DataOutputStream(out)
            dos.write(PNG_SIGNATURE)

            // 1. IHDR
            val ihdr = ByteArrayOutputStream().also { baos ->
                DataOutputStream(baos).apply {
                    writeInt(width)
                    writeInt(height)
                    writeByte(8) // bit depth
                    writeByte(2) // color type: Truecolor RGB
                    writeByte(0) // compression
                    writeByte(0) // filter
                    writeByte(0) // interlace
                }
            }.toByteArray()
            writeChunk(dos, "IHDR", ihdr)

            // 2. Optional text metadata chunks strictly before IDAT
            for (chunk in textChunks) {
                when (chunk) {
                    is PngTextChunk.Text -> {
                        val keyBytes = chunk.key.toByteArray(StandardCharsets.ISO_8859_1)
                        val valBytes = chunk.value.toByteArray(StandardCharsets.UTF_8)
                        val data = ByteArray(keyBytes.size + 1 + valBytes.size)
                        keyBytes.copyInto(data, 0)
                        data[keyBytes.size] = 0
                        valBytes.copyInto(data, keyBytes.size + 1)
                        writeChunk(dos, "tEXt", data)
                    }
                    is PngTextChunk.ZText -> {
                        val keyBytes = chunk.key.toByteArray(StandardCharsets.ISO_8859_1)
                        val compressed = deflateBytes(chunk.value.toByteArray(StandardCharsets.UTF_8))
                        val data = ByteArray(keyBytes.size + 2 + compressed.size)
                        keyBytes.copyInto(data, 0)
                        data[keyBytes.size] = 0 // null separator
                        data[keyBytes.size + 1] = 0 // deflate method
                        compressed.copyInto(data, keyBytes.size + 2)
                        writeChunk(dos, "zTXt", data)
                    }
                    is PngTextChunk.IText -> {
                        val payload = ByteArrayOutputStream()
                        payload.write(chunk.key.toByteArray(StandardCharsets.ISO_8859_1))
                        payload.write(0)
                        payload.write(if (chunk.compressed) 1 else 0)
                        payload.write(0) // compression method
                        payload.write(chunk.languageTag.toByteArray(StandardCharsets.ISO_8859_1))
                        payload.write(0)
                        payload.write(chunk.translatedKey.toByteArray(StandardCharsets.UTF_8))
                        payload.write(0)
                        val rawVal = chunk.value.toByteArray(StandardCharsets.UTF_8)
                        payload.write(if (chunk.compressed) deflateBytes(rawVal) else rawVal)
                        writeChunk(dos, "iTXt", payload.toByteArray())
                    }
                }
            }

            // 3. IDAT (unfiltered RGB scanlines)
            val r = Color.red(color).toByte()
            val g = Color.green(color).toByte()
            val b = Color.blue(color).toByte()
            val rowSize = 1 + width * 3
            val rawPixels = ByteArray(rowSize * height)
            for (y in 0 until height) {
                val rowStart = y * rowSize
                rawPixels[rowStart] = 0 // filter type None
                for (x in 0 until width) {
                    val idx = rowStart + 1 + x * 3
                    rawPixels[idx] = r
                    rawPixels[idx + 1] = g
                    rawPixels[idx + 2] = b
                }
            }
            writeChunk(dos, "IDAT", deflateBytes(rawPixels))

            // 4. IEND
            writeChunk(dos, "IEND", ByteArray(0))
            dos.flush()
            return out.toByteArray()
        }

        private fun writeChunk(dos: DataOutputStream, type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(StandardCharsets.ISO_8859_1)
            require(typeBytes.size == 4) { "PNG chunk type must be 4 bytes: $type" }
            dos.writeInt(data.size)
            dos.write(typeBytes)
            dos.write(data)
            val crc = CRC32().apply {
                update(typeBytes)
                update(data)
            }.value.toInt()
            dos.writeInt(crc)
        }

        private fun deflateBytes(input: ByteArray): ByteArray {
            val deflater = Deflater()
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                if (count > 0) out.write(buffer, 0, count)
            }
            deflater.end()
            return out.toByteArray()
        }

        /**
         * AndroidX ExifInterface expects decimal strings for IFD_FORMAT_DOUBLE fields like
         * TAG_F_NUMBER and TAG_EXPOSURE_TIME when saving attributes.
         */
        private fun normalizeExifDecimalOrRational(raw: String): String {
            val trimmed = raw.trim()
            val slash = trimmed.indexOf('/')
            if (slash <= 0) return trimmed
            val num = trimmed.substring(0, slash).trim().toDoubleOrNull() ?: return trimmed
            val den = trimmed.substring(slash + 1).trim().toDoubleOrNull() ?: return trimmed
            if (den == 0.0) return trimmed
            return (num / den).toString()
        }

        /**
         * AndroidX ExifInterface expects rational `"num/den"` strings for TAG_FOCAL_LENGTH and
         * TAG_GPS_ALTITUDE.
         */
        private fun normalizeExifRational(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.contains('/')) return trimmed
            val d = trimmed.toDoubleOrNull() ?: return trimmed
            val scaled = Math.round(d * 100.0)
            return "$scaled/100"
        }
    }
}
