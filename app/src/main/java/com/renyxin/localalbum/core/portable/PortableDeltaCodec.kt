package com.renyxin.localalbum.core.portable

import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Portable `.localalbum/deltas/<deviceId>.ndjson` codec matching `pc_scanner/protocol.py`
 * and `pc_scanner/compactor.py` 1:1 across all 18 operation types.
 */
object PortableDeltaCodec {
    const val OP_FAVORITE = "FAVORITE"
    const val OP_TRASH = "TRASH"
    const val OP_PURGE = "PURGE"
    const val OP_ALBUM_UPSERT = "ALBUM_UPSERT"
    const val OP_ALBUM_MOVE = "ALBUM_MOVE"
    const val OP_ALBUM_DELETE = "ALBUM_DELETE"
    const val OP_ALBUM_MEMBER_ADD = "ALBUM_MEMBER_ADD"
    const val OP_ALBUM_MEMBER_REMOVE = "ALBUM_MEMBER_REMOVE"
    const val OP_TAG_UPSERT = "TAG_UPSERT"
    const val OP_TAG_DELETE = "TAG_DELETE"
    const val OP_TAG_REF_ADD = "TAG_REF_ADD"
    const val OP_TAG_REF_REMOVE = "TAG_REF_REMOVE"
    const val OP_PERSON_NAME_SET = "PERSON_NAME_SET"
    const val OP_PERSON_TAG_ADD = "PERSON_TAG_ADD"
    const val OP_PERSON_TAG_REMOVE = "PERSON_TAG_REMOVE"
    const val OP_PERSON_HIDE = "PERSON_HIDE"
    const val OP_FACE_MERGE = "FACE_MERGE"
    const val OP_FACE_REMOVE_OR_REASSIGN = "FACE_REMOVE_OR_REASSIGN"

    val SUPPORTED_OP_TYPES: Set<String> = setOf(
        OP_FAVORITE,
        OP_TRASH,
        OP_PURGE,
        OP_ALBUM_UPSERT,
        OP_ALBUM_MOVE,
        OP_ALBUM_DELETE,
        OP_ALBUM_MEMBER_ADD,
        OP_ALBUM_MEMBER_REMOVE,
        OP_TAG_UPSERT,
        OP_TAG_DELETE,
        OP_TAG_REF_ADD,
        OP_TAG_REF_REMOVE,
        OP_PERSON_NAME_SET,
        OP_PERSON_TAG_ADD,
        OP_PERSON_TAG_REMOVE,
        OP_PERSON_HIDE,
        OP_FACE_MERGE,
        OP_FACE_REMOVE_OR_REASSIGN,
    )

    val DETERMINISTIC_ORDER: Comparator<DeltaOp> =
        compareBy<DeltaOp>({ it.timestampMs }, { it.deviceId }, { it.opId })

    data class DeltaOp(
        val opId: String,
        val deviceId: String,
        val timestampMs: Long,
        val opType: String,
        val payloadJson: String = "{}",
    ) {
        init {
            require(opId.isNotBlank()) { "opId must be non-empty" }
            require(deviceId.isNotBlank()) { "deviceId must be non-empty" }
            require(timestampMs >= 0L) { "timestampMs must be >= 0: $timestampMs" }
            require(opType in SUPPORTED_OP_TYPES) { "Unsupported opType: $opType" }
        }

        fun payloadObject(): JSONObject = JSONObject(payloadJson.ifBlank { "{}" })

        fun lwwClock(): Pair<Long, String> = timestampMs to deviceId
    }

    data class ParsedDeltaStream(
        val ops: List<DeltaOp>,
        val consumedBytes: Long,
        val truncatedTailIgnored: Boolean = false,
    )

    fun encodeOp(op: DeltaOp): String {
        val obj = JSONObject()
        obj.put("opId", op.opId)
        obj.put("deviceId", op.deviceId)
        obj.put("timestampMs", op.timestampMs)
        obj.put("opType", op.opType)
        obj.put("payload", op.payloadObject())
        return obj.toString()
    }

    fun parseOp(rawLine: String): DeltaOp {
        val obj = JSONObject(rawLine)
        val opId = obj.optString("opId", "").trim()
        val deviceId = obj.optString("deviceId", "").trim()
        require(obj.has("timestampMs") && !obj.isNull("timestampMs")) { "Missing timestampMs" }
        val rawTs = obj.get("timestampMs")
        require(rawTs !is Boolean) { "timestampMs must not be boolean" }
        val timestampMs = when (rawTs) {
            is Number -> rawTs.toLong()
            is String -> rawTs.trim().toLong()
            else -> throw IllegalArgumentException("Invalid timestampMs: $rawTs")
        }
        val opType = obj.optString("opType", "").trim()
        val payloadObj = if (obj.has("payload") && !obj.isNull("payload")) {
            val rawPayload = obj.get("payload")
            require(rawPayload is JSONObject) { "DeltaOp payload must be a JSON object" }
            rawPayload
        } else {
            JSONObject()
        }
        return DeltaOp(
            opId = opId,
            deviceId = deviceId,
            timestampMs = timestampMs,
            opType = opType,
            payloadJson = payloadObj.toString(),
        )
    }

    fun parseNdjson(text: String, seenOpIds: MutableSet<String> = LinkedHashSet()): List<DeltaOp> =
        parseNdjsonTail(
            bytes = text.toByteArray(StandardCharsets.UTF_8),
            startOffset = 0L,
            seenOpIds = seenOpIds,
        ).ops

    /**
     * Tail-parses NDJSON delta bytes from [startOffset], tolerating a crash-truncated trailing line
     * at EOF (stopping BEFORE the partial line so [consumedBytes] stays aligned on complete lines),
     * deduplicating [DeltaOp.opId], and resetting [startOffset] to 0 if negative or past EOF.
     */
    fun parseNdjsonTail(
        bytes: ByteArray,
        startOffset: Long = 0L,
        seenOpIds: MutableSet<String> = LinkedHashSet(),
    ): ParsedDeltaStream {
        val effectiveStart = if (startOffset < 0L || startOffset > bytes.size.toLong()) 0 else startOffset.toInt()
        if (effectiveStart >= bytes.size) {
            return ParsedDeltaStream(ops = emptyList(), consumedBytes = 0L, truncatedTailIgnored = false)
        }

        val slices = ArrayList<Pair<Int, Int>>() // (startIdx, endExclusive)
        var lineStart = effectiveStart
        for (i in effectiveStart until bytes.size) {
            if (bytes[i] == '\n'.code.toByte()) {
                slices += lineStart to (i + 1)
                lineStart = i + 1
            }
        }
        if (lineStart < bytes.size) {
            slices += lineStart to bytes.size
        }

        val ops = ArrayList<DeltaOp>()
        var consumed = 0L
        var truncatedTail = false
        val lastIdx = slices.lastIndex
        for ((idx, range) in slices.withIndex()) {
            val (s, e) = range
            val byteLen = (e - s).toLong()
            val rawLine = try {
                String(bytes, s, e - s, StandardCharsets.UTF_8)
            } catch (t: Throwable) {
                if (idx == lastIdx) {
                    truncatedTail = true
                    break
                }
                throw IllegalArgumentException("Malformed UTF-8 in delta line ${idx + 1}", t)
            }
            val cleaned = rawLine.trimEnd('\r', '\n').trim()
            if (cleaned.isEmpty()) {
                consumed += byteLen
                continue
            }
            val parsed = try {
                parseOp(cleaned)
            } catch (t: Throwable) {
                if (idx == lastIdx) {
                    truncatedTail = true
                    break
                }
                throw IllegalArgumentException("Malformed delta NDJSON at non-final line ${idx + 1}: ${t.message}", t)
            }
            consumed += byteLen
            if (seenOpIds.add(parsed.opId)) {
                ops += parsed
            }
        }
        return ParsedDeltaStream(
            ops = ops,
            consumedBytes = consumed,
            truncatedTailIgnored = truncatedTail,
        )
    }

    fun sortDeterministic(ops: Iterable<DeltaOp>): List<DeltaOp> =
        ops.sortedWith(DETERMINISTIC_ORDER)

    fun favoriteOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        filePath: String?,
        mediaKey: String?,
        isFavorite: Boolean,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_FAVORITE,
        payloadJson = JSONObject().apply {
            if (!filePath.isNullOrBlank()) put("filePath", filePath)
            if (!mediaKey.isNullOrBlank()) put("mediaKey", mediaKey)
            put("isFavorite", isFavorite)
        }.toString(),
    )

    fun trashOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        filePath: String?,
        mediaKey: String?,
        isTrashed: Boolean,
        deletedAtMs: Long? = null,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_TRASH,
        payloadJson = JSONObject().apply {
            if (!filePath.isNullOrBlank()) put("filePath", filePath)
            if (!mediaKey.isNullOrBlank()) put("mediaKey", mediaKey)
            put("isTrashed", isTrashed)
            if (isTrashed) {
                put("deletedAtMs", deletedAtMs ?: timestampMs)
            } else {
                put("deletedAtMs", JSONObject.NULL)
            }
        }.toString(),
    )

    fun purgeOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        filePath: String?,
        mediaKey: String?,
        purgedAtMs: Long = timestampMs,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_PURGE,
        payloadJson = JSONObject().apply {
            if (!filePath.isNullOrBlank()) put("filePath", filePath)
            if (!mediaKey.isNullOrBlank()) put("mediaKey", mediaKey)
            put("deletedAtMs", purgedAtMs)
            put("purgedAtMs", purgedAtMs)
        }.toString(),
    )

    fun albumUpsertOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        albumUuid: String,
        name: String,
        parentUuid: String? = null,
        sortOrder: Int = 0,
        coverPath: String? = null,
        createdAtMs: Long = timestampMs,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_ALBUM_UPSERT,
        payloadJson = JSONObject().apply {
            put("albumUuid", albumUuid)
            put("name", name)
            put("parentUuid", parentUuid?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            put("sortOrder", sortOrder)
            if (!coverPath.isNullOrBlank()) put("coverPath", coverPath)
            put("createdAtMs", createdAtMs)
        }.toString(),
    )

    fun albumMoveOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        albumUuid: String,
        parentUuid: String?,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_ALBUM_MOVE,
        payloadJson = JSONObject().apply {
            put("albumUuid", albumUuid)
            put("parentUuid", parentUuid?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        }.toString(),
    )

    fun albumDeleteOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        albumUuid: String,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_ALBUM_DELETE,
        payloadJson = JSONObject().apply {
            put("albumUuid", albumUuid)
        }.toString(),
    )

    fun albumMemberAddOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        albumUuid: String,
        filePath: String?,
        mediaKey: String?,
        addedAtMs: Long = timestampMs,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_ALBUM_MEMBER_ADD,
        payloadJson = JSONObject().apply {
            put("albumUuid", albumUuid)
            if (!filePath.isNullOrBlank()) put("filePath", filePath)
            if (!mediaKey.isNullOrBlank()) put("mediaKey", mediaKey)
            put("addedAtMs", addedAtMs)
        }.toString(),
    )

    fun albumMemberRemoveOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        albumUuid: String,
        filePath: String?,
        mediaKey: String?,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_ALBUM_MEMBER_REMOVE,
        payloadJson = JSONObject().apply {
            put("albumUuid", albumUuid)
            if (!filePath.isNullOrBlank()) put("filePath", filePath)
            if (!mediaKey.isNullOrBlank()) put("mediaKey", mediaKey)
        }.toString(),
    )

    fun tagUpsertOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        tagUuid: String,
        name: String,
        normalizedName: String? = null,
        colorHex: String? = null,
        pinned: Boolean = false,
        createdAtMs: Long = timestampMs,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_TAG_UPSERT,
        payloadJson = JSONObject().apply {
            put("tagUuid", tagUuid)
            put("name", name)
            if (!normalizedName.isNullOrBlank()) put("normalizedName", normalizedName)
            put("colorHex", colorHex ?: JSONObject.NULL)
            put("pinned", pinned)
            put("createdAtMs", createdAtMs)
        }.toString(),
    )

    fun tagDeleteOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        tagUuid: String,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_TAG_DELETE,
        payloadJson = JSONObject().apply {
            put("tagUuid", tagUuid)
        }.toString(),
    )

    fun tagRefAddOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        tagUuid: String,
        filePath: String?,
        mediaKey: String?,
        createdAtMs: Long = timestampMs,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_TAG_REF_ADD,
        payloadJson = JSONObject().apply {
            put("tagUuid", tagUuid)
            if (!filePath.isNullOrBlank()) put("filePath", filePath)
            if (!mediaKey.isNullOrBlank()) put("mediaKey", mediaKey)
            put("createdAtMs", createdAtMs)
        }.toString(),
    )

    fun tagRefRemoveOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        tagUuid: String,
        filePath: String?,
        mediaKey: String?,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_TAG_REF_REMOVE,
        payloadJson = JSONObject().apply {
            put("tagUuid", tagUuid)
            if (!filePath.isNullOrBlank()) put("filePath", filePath)
            if (!mediaKey.isNullOrBlank()) put("mediaKey", mediaKey)
        }.toString(),
    )

    fun personNameSetOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        clusterUuid: String,
        personName: String?,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_PERSON_NAME_SET,
        payloadJson = JSONObject().apply {
            put("clusterUuid", clusterUuid)
            put("personName", personName?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        }.toString(),
    )

    fun personTagAddOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        clusterUuid: String,
        tagName: String,
        normalizedTag: String? = null,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_PERSON_TAG_ADD,
        payloadJson = JSONObject().apply {
            put("clusterUuid", clusterUuid)
            put("tagName", tagName)
            if (!normalizedTag.isNullOrBlank()) put("normalizedTag", normalizedTag)
        }.toString(),
    )

    fun personTagRemoveOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        clusterUuid: String,
        tagName: String,
        normalizedTag: String? = null,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_PERSON_TAG_REMOVE,
        payloadJson = JSONObject().apply {
            put("clusterUuid", clusterUuid)
            put("tagName", tagName)
            if (!normalizedTag.isNullOrBlank()) put("normalizedTag", normalizedTag)
        }.toString(),
    )

    fun personHideOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        clusterUuid: String,
        hidden: Boolean,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_PERSON_HIDE,
        payloadJson = JSONObject().apply {
            put("clusterUuid", clusterUuid)
            put("hidden", hidden)
        }.toString(),
    )

    fun faceMergeOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        sourceClusterUuid: String,
        targetClusterUuid: String,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_FACE_MERGE,
        payloadJson = JSONObject().apply {
            put("sourceClusterUuid", sourceClusterUuid)
            put("targetClusterUuid", targetClusterUuid)
        }.toString(),
    )

    fun faceRemoveOrReassignOp(
        opId: String,
        deviceId: String,
        timestampMs: Long,
        faceKey: String,
        action: String,
        targetClusterUuid: String? = null,
        filePath: String? = null,
        mediaKey: String? = null,
    ): DeltaOp = DeltaOp(
        opId = opId,
        deviceId = deviceId,
        timestampMs = timestampMs,
        opType = OP_FACE_REMOVE_OR_REASSIGN,
        payloadJson = JSONObject().apply {
            put("faceKey", faceKey)
            put("action", action)
            if (!targetClusterUuid.isNullOrBlank()) put("targetClusterUuid", targetClusterUuid)
            if (!filePath.isNullOrBlank()) put("filePath", filePath)
            if (!mediaKey.isNullOrBlank()) put("mediaKey", mediaKey)
        }.toString(),
    )
}
