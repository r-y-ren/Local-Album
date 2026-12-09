package com.renyxin.localalbum.core.storage

import com.renyxin.localalbum.core.thumbnail.HeadFingerprint
import java.io.InputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure-JVM `.localalbum/` virtual path and deterministic key protocol.
 *
 * Parity contract: every normalization rule and SHA-256 digest here MUST remain byte-identical
 * with `pc_scanner/src/localalbum_scanner/protocol.py` and [HeadFingerprint].
 */
object MediaLocator {
    const val EXT_SCHEME = "ext://"
    const val HEAD_FINGERPRINT_WINDOW_BYTES = HeadFingerprint.WINDOW_BYTES
    val THUMB_KINDS: Set<String> = setOf("grid", "preview", "faces")

    private val HEX_REGEX = Regex("^[0-9a-f]+$")
    private val BIG_THOUSAND = BigDecimal(1000)

    data class ExternalPathParts(
        val libraryId: String,
        val relativePath: String,
    )

    fun isExternalPath(path: String): Boolean = path.startsWith(EXT_SCHEME)

    fun validateLibraryId(libraryId: String): String {
        require(libraryId.isNotEmpty() && libraryId.isNotBlank()) {
            "libraryId must be a non-empty string"
        }
        require(
            '\u0000' !in libraryId &&
                '/' !in libraryId &&
                '\\' !in libraryId &&
                ".." !in libraryId,
        ) {
            "Invalid libraryId: $libraryId"
        }
        return libraryId
    }

    fun normalizeRelativePath(relativePath: String): String {
        require('\u0000' !in relativePath) {
            "relativePath must not contain NUL bytes"
        }
        require('\\' !in relativePath) {
            "relativePath must use POSIX '/' separators: $relativePath"
        }
        require(relativePath.isNotBlank()) {
            "relativePath must not be empty"
        }
        val segments = ArrayList<String>()
        for (segment in relativePath.split('/')) {
            if (segment.isEmpty()) continue
            require(segment != "." && segment != "..") {
                "relativePath traversal segment '$segment' is forbidden: $relativePath"
            }
            segments.add(segment)
        }
        require(segments.isNotEmpty()) {
            "relativePath must contain at least one path segment: $relativePath"
        }
        return segments.joinToString("/")
    }

    fun toExternalPath(libraryId: String, posixRelPath: String): String {
        val validLib = validateLibraryId(libraryId)
        val normRel = normalizeRelativePath(posixRelPath)
        return "$EXT_SCHEME$validLib/$normRel"
    }

    fun parseExternalPath(path: String): ExternalPathParts? {
        if (!path.startsWith(EXT_SCHEME)) return null
        val rest = path.substring(EXT_SCHEME.length)
        val slashIndex = rest.indexOf('/')
        if (slashIndex < 0) return null
        val libPart = rest.substring(0, slashIndex)
        val relPart = rest.substring(slashIndex + 1)
        return runCatching {
            ExternalPathParts(
                libraryId = validateLibraryId(libPart),
                relativePath = normalizeRelativePath(relPart),
            )
        }.getOrNull()
    }

    fun computeFingerprintHead(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val len = minOf(bytes.size, HEAD_FINGERPRINT_WINDOW_BYTES)
        if (len > 0) {
            digest.update(bytes, 0, len)
        }
        return digest.digest().toHexLower()
    }

    fun computeFingerprintHead(stream: InputStream): String = HeadFingerprint.compute(stream)

    fun computeMediaKey(
        libraryId: String,
        relativePath: String,
        fileSize: Long,
        fingerprintHead: String,
    ): String {
        val validLib = validateLibraryId(libraryId)
        val normRel = normalizeRelativePath(relativePath)
        require(fileSize >= 0L) {
            "fileSize must be non-negative, got $fileSize"
        }
        val normFp = fingerprintHead.trim().lowercase(Locale.ROOT)
        require(normFp.isNotEmpty() && HEX_REGEX.matches(normFp)) {
            "fingerprintHead must be non-empty hex, got '$fingerprintHead'"
        }
        val payload = "$validLib\u0000$normRel\u0000$fileSize\u0000$normFp"
        return sha256Hex(payload.toByteArray(Charsets.UTF_8))
    }

    fun computeFaceKey(
        mediaKey: String,
        boxLeft: Float,
        boxTop: Float,
        boxRight: Float,
        boxBottom: Float,
    ): String {
        val normMk = mediaKey.trim().lowercase(Locale.ROOT)
        require(normMk.length == 64 && HEX_REGEX.matches(normMk)) {
            "mediaKey must be a 64-char hex SHA-256 digest, got '$mediaKey'"
        }
        val ql = quantizeThousandth(boxLeft)
        val qt = quantizeThousandth(boxTop)
        val qr = quantizeThousandth(boxRight)
        val qb = quantizeThousandth(boxBottom)
        val payload = "$normMk\u0000$ql,$qt,$qr,$qb"
        return sha256Hex(payload.toByteArray(Charsets.UTF_8))
    }

    fun thumbRelPath(kind: String, key: String): String {
        require(kind in THUMB_KINDS) {
            "Invalid thumbnail kind '$kind'; expected one of ${THUMB_KINDS.sorted()}"
        }
        val normKey = key.trim().lowercase(Locale.ROOT)
        require(normKey.length >= 4 && HEX_REGEX.matches(normKey)) {
            "key must be hex with length >= 4, got '$key'"
        }
        val shardA = normKey.substring(0, 2)
        val shardB = normKey.substring(2, 4)
        return ".localalbum/thumbs/$kind/$shardA/$shardB/$normKey.webp"
    }

    private fun quantizeThousandth(value: Float): Int {
        require(value.isFinite()) {
            "bounding box coordinate must be finite, got $value"
        }
        val clamped = value.coerceIn(0f, 1f)
        if (clamped == 0f) return 0
        return BigDecimal(clamped.toString())
            .multiply(BIG_THOUSAND)
            .setScale(0, RoundingMode.HALF_UP)
            .toInt()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

    private fun ByteArray.toHexLower(): String {
        val out = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            out.append(HEX_CHARS[v ushr 4])
            out.append(HEX_CHARS[v and 0x0F])
        }
        return out.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
