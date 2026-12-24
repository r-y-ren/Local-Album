package com.renyxin.localalbum.core.plugin.tokenizer

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale

/**
 * 纯 Kotlin SentencePiece（Unigram Viterbi DP + BPE）分词器。
 *
 * 支持两种模型资产来源（零 JNI / 原生依赖）：
 * 1. 二进制 Protobuf `.model`（解析 `ModelProto.pieces` 与 `TrainerSpec`）
 * 2. HuggingFace `tokenizer.json`（支持 `Unigram` piece-score 列表与 `BPE` vocab+merges）
 */
class SentencePieceTokenizer private constructor(
    private val mode: Mode,
    private val vocabPieces: Map<String, PieceInfo>,
    private val bpeMerges: Map<Pair<String, String>, Int>,
    private val byteFallbackIds: Map<Int, Int>,
    private val unkId: Int,
    private val bosId: Int,
    private val eosId: Int,
    private val padId: Int,
    private val lowercase: Boolean,
    private val nfkcNormalize: Boolean,
    private val addDummyPrefix: Boolean = true,
) : TextTokenizer {

    enum class Mode { UNIGRAM, BPE }

    data class PieceInfo(
        val id: Int,
        val piece: String,
        val score: Float,
        val isSpecial: Boolean,
    )

    companion object {
        private const val SPACE_MARKER = '\u2581'
        private const val UNK_PENALTY = -1000.0f
        private const val BYTE_PENALTY = -100.0f

        fun fromModelProto(
            modelFile: File,
            lowercase: Boolean = true,
            nfkcNormalize: Boolean = true,
            addBosOverride: Boolean? = null,
            padIdOverride: Int? = null,
        ): SentencePieceTokenizer {
            val bytes = modelFile.readBytes()
            if (bytes.isEmpty()) {
                throw IllegalArgumentException("Empty SentencePiece .model file: ${modelFile.name}")
            }
            val pieces = ArrayList<PieceInfo>()
            var modelType = 1 // 1=UNIGRAM, 2=BPE
            var unkId = 0
            var bosId = 1
            var eosId = 2
            var padId = -1
            var unkPiece = "<unk>"
            var bosPiece = "<s>"
            var eosPiece = "</s>"
            var padPiece = "<pad>"

            var pos = 0
            val end = bytes.size
            while (pos < end) {
                val (tag, nextPos) = readVarint(bytes, pos, end)
                pos = nextPos
                val fieldNum = tag ushr 3
                val wireType = (tag and 0x7L).toInt()
                if (fieldNum <= 0L) {
                    throw IllegalArgumentException("Invalid field number $fieldNum in ModelProto")
                }
                if (fieldNum == 1L && wireType != 2) {
                    throw IllegalArgumentException("Invalid wireType=$wireType for ModelProto.pieces")
                }
                if (fieldNum == 2L && wireType != 2) {
                    throw IllegalArgumentException("Invalid wireType=$wireType for ModelProto.trainer_spec")
                }
                when (wireType) {
                    0 -> pos = readVarint(bytes, pos, end).second
                    1 -> {
                        if (pos + 8 > end) throw IllegalArgumentException("Truncated 64-bit field $fieldNum in ModelProto")
                        pos += 8
                    }
                    5 -> {
                        if (pos + 4 > end) throw IllegalArgumentException("Truncated 32-bit field $fieldNum in ModelProto")
                        pos += 4
                    }
                    2 -> {
                        val (lenLong, bodyStart) = readVarint(bytes, pos, end)
                        if (lenLong < 0L || lenLong > (end - bodyStart).toLong()) {
                            throw IllegalArgumentException("Out-of-bounds length $lenLong for field $fieldNum in ModelProto")
                        }
                        val len = lenLong.toInt()
                        if (fieldNum == 1L) {
                            if (len <= 0) {
                                throw IllegalArgumentException("Empty SentencePiece entry in ModelProto")
                            }
                            pieces.add(parseSentencePiece(bytes, bodyStart, bodyStart + len, pieces.size))
                        } else if (fieldNum == 2L) {
                            var tPos = bodyStart
                            val tEnd = bodyStart + len
                            while (tPos < tEnd) {
                                val (tTag, tNext) = readVarint(bytes, tPos, tEnd)
                                tPos = tNext
                                val tField = tTag ushr 3
                                val tWire = (tTag and 0x7L).toInt()
                                if (tField <= 0L) {
                                    throw IllegalArgumentException("Invalid field number $tField in TrainerSpec")
                                }
                                when (tWire) {
                                    0 -> {
                                        val (v, p) = readVarint(bytes, tPos, tEnd)
                                        tPos = p
                                        when (tField) {
                                            3L -> modelType = v.toInt()
                                            40L -> unkId = v.toInt()
                                            41L -> bosId = v.toInt()
                                            42L -> eosId = v.toInt()
                                            43L -> padId = v.toInt()
                                        }
                                    }
                                    1 -> {
                                        if (tPos + 8 > tEnd) throw IllegalArgumentException("Truncated 64-bit field $tField in TrainerSpec")
                                        tPos += 8
                                    }
                                    5 -> {
                                        if (tPos + 4 > tEnd) throw IllegalArgumentException("Truncated 32-bit field $tField in TrainerSpec")
                                        tPos += 4
                                    }
                                    2 -> {
                                        val (sLenLong, sStart) = readVarint(bytes, tPos, tEnd)
                                        if (sLenLong < 0L || sLenLong > (tEnd - sStart).toLong()) {
                                            throw IllegalArgumentException("Out-of-bounds length $sLenLong for field $tField in TrainerSpec")
                                        }
                                        val sLen = sLenLong.toInt()
                                        val str = String(bytes, sStart, sLen, StandardCharsets.UTF_8)
                                        when (tField) {
                                            45L -> unkPiece = str
                                            46L -> bosPiece = str
                                            47L -> eosPiece = str
                                            48L -> padPiece = str
                                        }
                                        tPos = sStart + sLen
                                    }
                                    else -> throw IllegalArgumentException("Unsupported wireType=$tWire in TrainerSpec")
                                }
                            }
                        }
                        pos = bodyStart + len
                    }
                    else -> throw IllegalArgumentException("Unsupported wireType=$wireType in ModelProto")
                }
            }
            if (pieces.isEmpty()) {
                throw IllegalArgumentException("SentencePiece ModelProto contains no pieces")
            }

            val pieceMap = LinkedHashMap<String, PieceInfo>(pieces.size)
            val byteFallback = HashMap<Int, Int>()
            for (p in pieces) {
                if (p.id == unkId || p.id == bosId || p.id == eosId || (padId >= 0 && p.id == padId)) {
                    pieceMap[p.piece] = p.copy(isSpecial = true)
                } else {
                    pieceMap[p.piece] = p
                }
                parseBytePiece(p.piece)?.let { bVal ->
                    byteFallback[bVal] = p.id
                }
            }
            if (unkId !in pieces.indices) {
                unkId = pieceMap[unkPiece]?.id ?: 0
            }
            if (bosId >= 0 && bosId !in pieces.indices) {
                bosId = pieceMap[bosPiece]?.id ?: -1
            }
            if (eosId >= 0 && eosId !in pieces.indices) {
                eosId = pieceMap[eosPiece]?.id ?: -1
            }
            if (padId >= 0 && padId !in pieces.indices) {
                padId = pieceMap[padPiece]?.id ?: -1
            }

            val effectiveBosId = when (addBosOverride) {
                false -> -1
                true -> bosId
                null -> bosId
            }
            val effectivePadId = if (padIdOverride != null && padIdOverride >= 0) padIdOverride else padId
            return SentencePieceTokenizer(
                mode = if (modelType == 2) Mode.BPE else Mode.UNIGRAM,
                vocabPieces = pieceMap,
                bpeMerges = emptyMap(),
                byteFallbackIds = byteFallback,
                unkId = unkId,
                bosId = effectiveBosId,
                eosId = eosId,
                padId = effectivePadId,
                lowercase = lowercase,
                nfkcNormalize = nfkcNormalize,
            )
        }

        fun fromTokenizerJson(
            tokenizerJsonFile: File,
            lowercase: Boolean = true,
            nfkcNormalize: Boolean = true,
            addBosOverride: Boolean? = null,
            padIdOverride: Int? = null,
        ): SentencePieceTokenizer {
            val root = JSONObject(tokenizerJsonFile.readText(StandardCharsets.UTF_8))
            val model = root.getJSONObject("model")
            val typeStr = model.optString("type", "Unigram")
            val vocabRaw = model.get("vocab")

            val pieceMap = LinkedHashMap<String, PieceInfo>()
            val byteFallback = HashMap<Int, Int>()
            val mergesMap = HashMap<Pair<String, String>, Int>()

            val specialTokensByContent = HashMap<String, Int>()
            val added = root.optJSONArray("added_tokens")
            if (added != null) {
                for (i in 0 until added.length()) {
                    val item = added.optJSONObject(i) ?: continue
                    val content = item.optString("content", "")
                    val id = item.optInt("id", -1)
                    if (content.isNotEmpty() && id >= 0) {
                        specialTokensByContent[content] = id
                    }
                }
            }

            val mode: Mode
            var unkId = model.optInt("unk_id", -1)
            when (vocabRaw) {
                is JSONArray -> {
                    mode = Mode.UNIGRAM
                    for (i in 0 until vocabRaw.length()) {
                        val pair = vocabRaw.getJSONArray(i)
                        val piece = pair.getString(0)
                        val score = pair.getDouble(1).toFloat()
                        val isSpecial = piece in specialTokensByContent ||
                            piece == "<unk>" || piece == "<s>" || piece == "</s>" ||
                            piece == "<pad>" || piece == "<bos>" || piece == "<eos>"
                        pieceMap[piece] = PieceInfo(i, piece, score, isSpecial)
                        parseBytePiece(piece)?.let { bVal -> byteFallback[bVal] = i }
                    }
                }
                is JSONObject -> {
                    mode = if (typeStr.equals("Unigram", ignoreCase = true)) Mode.UNIGRAM else Mode.BPE
                    val keys = vocabRaw.keys()
                    while (keys.hasNext()) {
                        val piece = keys.next()
                        val id = vocabRaw.getInt(piece)
                        val isSpecial = piece in specialTokensByContent ||
                            piece == "<unk>" || piece == "<s>" || piece == "</s>" ||
                            piece == "<pad>" || piece == "<bos>" || piece == "<eos>"
                        pieceMap[piece] = PieceInfo(id, piece, -id.toFloat(), isSpecial)
                        parseBytePiece(piece)?.let { bVal -> byteFallback[bVal] = id }
                    }
                    val merges = model.optJSONArray("merges")
                    if (merges != null) {
                        for (i in 0 until merges.length()) {
                            val entry = merges.opt(i)
                            val pair = when (entry) {
                                is String -> {
                                    val idx = entry.indexOf(' ')
                                    if (idx > 0 && idx < entry.length - 1) {
                                        entry.substring(0, idx) to entry.substring(idx + 1)
                                    } else {
                                        null
                                    }
                                }
                                is JSONArray -> if (entry.length() >= 2) {
                                    entry.getString(0) to entry.getString(1)
                                } else {
                                    null
                                }
                                else -> null
                            }
                            if (pair != null && pair !in mergesMap) {
                                mergesMap[pair] = i
                            }
                        }
                    }
                }
                else -> throw IllegalArgumentException("Unsupported model.vocab type in tokenizer.json")
            }

            for ((content, id) in specialTokensByContent) {
                if (content !in pieceMap) {
                    pieceMap[content] = PieceInfo(id, content, 0f, isSpecial = true)
                }
            }

            if (unkId < 0) {
                unkId = pieceMap["<unk>"]?.id ?: specialTokensByContent["<unk>"] ?: 0
            }
            val rawBosId = pieceMap["<s>"]?.id ?: pieceMap["<bos>"]?.id ?: -1
            val bosId = when (addBosOverride) {
                false -> -1
                true -> rawBosId
                null -> rawBosId
            }
            val eosId = pieceMap["</s>"]?.id ?: pieceMap["<eos>"]?.id ?: -1
            val rawPadId = pieceMap["<pad>"]?.id ?: -1
            val padId = if (padIdOverride != null && padIdOverride >= 0) padIdOverride else rawPadId
            val effectiveNfkc = nfkcNormalize || hasNfkcNormalizer(root.optJSONObject("normalizer"))

            return SentencePieceTokenizer(
                mode = mode,
                vocabPieces = pieceMap,
                bpeMerges = mergesMap,
                byteFallbackIds = byteFallback,
                unkId = unkId,
                bosId = bosId,
                eosId = eosId,
                padId = padId,
                lowercase = lowercase,
                nfkcNormalize = effectiveNfkc,
            )
        }

        private fun hasNfkcNormalizer(normalizer: JSONObject?): Boolean {
            if (normalizer == null) return false
            val type = normalizer.optString("type", "").trim().lowercase(Locale.ROOT)
            if (type == "nfkc" || type == "precompiled") return true
            if (type == "sequence") {
                val arr = normalizer.optJSONArray("normalizers") ?: return false
                for (i in 0 until arr.length()) {
                    if (hasNfkcNormalizer(arr.optJSONObject(i))) return true
                }
            }
            return false
        }

        private fun parseSentencePiece(bytes: ByteArray, start: Int, end: Int, index: Int): PieceInfo {
            var pos = start
            var piece = ""
            var score = 0f
            var type = 1 // NORMAL
            while (pos < end) {
                val (tag, nextPos) = readVarint(bytes, pos, end)
                pos = nextPos
                val fieldNum = tag ushr 3
                val wireType = (tag and 0x7L).toInt()
                if (fieldNum <= 0L) {
                    throw IllegalArgumentException("Invalid field number $fieldNum in SentencePiece")
                }
                when (wireType) {
                    0 -> {
                        val (v, p) = readVarint(bytes, pos, end)
                        pos = p
                        if (fieldNum == 3L) type = v.toInt()
                    }
                    1 -> {
                        if (pos + 8 > end) throw IllegalArgumentException("Truncated 64-bit field $fieldNum in SentencePiece")
                        pos += 8
                    }
                    5 -> {
                        if (pos + 4 > end) throw IllegalArgumentException("Truncated 32-bit field $fieldNum in SentencePiece")
                        if (fieldNum == 2L) {
                            val bits = ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
                            score = java.lang.Float.intBitsToFloat(bits)
                        }
                        pos += 4
                    }
                    2 -> {
                        val (lenLong, bodyStart) = readVarint(bytes, pos, end)
                        if (lenLong < 0L || lenLong > (end - bodyStart).toLong()) {
                            throw IllegalArgumentException("Out-of-bounds length $lenLong for field $fieldNum in SentencePiece")
                        }
                        val len = lenLong.toInt()
                        if (fieldNum == 1L) {
                            piece = String(bytes, bodyStart, len, StandardCharsets.UTF_8)
                        }
                        pos = bodyStart + len
                    }
                    else -> throw IllegalArgumentException("Unsupported wireType=$wireType in SentencePiece")
                }
            }
            // Exclude UNKNOWN(2), CONTROL(3), UNUSED(5), BYTE(6) from normal vocabulary surface matching.
            val isSpecial = (type == 2 || type == 3 || type == 5 || type == 6)
            return PieceInfo(id = index, piece = piece, score = score, isSpecial = isSpecial)
        }

        private fun parseBytePiece(piece: String): Int? {
            if (piece.length == 6 && piece.startsWith("<0x") && piece.endsWith(">")) {
                val value = piece.substring(3, 5).toIntOrNull(16)
                return if (value != null && value in 0..255) value else null
            }
            return null
        }

        private fun readVarint(bytes: ByteArray, offset: Int, end: Int): Pair<Long, Int> {
            var pos = offset
            var value = 0L
            var shift = 0
            for (i in 0 until 10) {
                if (pos >= end) throw IllegalArgumentException("Truncated varint in SentencePiece ModelProto")
                val b = bytes[pos++].toInt() and 0xFF
                value = value or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return value to pos
                shift += 7
            }
            throw IllegalArgumentException("Overlong varint in SentencePiece ModelProto")
        }
    }

    private val maxPieceLen: Int = vocabPieces.values
        .filter { !it.isSpecial }
        .maxOfOrNull { it.piece.length }
        ?.coerceAtLeast(1) ?: 1

    private val normalPiecesByFirstChar: Map<Char, List<PieceInfo>> = vocabPieces.values
        .filter { !it.isSpecial && it.piece.isNotEmpty() }
        .groupBy { it.piece[0] }
        .mapValues { (_, list) -> list.sortedByDescending { it.piece.length } }

    override fun encode(text: String, maxSeqLen: Int): EncodedTokens {
        val safeLen = maxSeqLen.coerceAtLeast(1)
        val normalized = preprocess(text)
        val contentIds = if (normalized.isEmpty()) {
            emptyList()
        } else {
            when (mode) {
                Mode.UNIGRAM -> encodeUnigramViterbi(normalized)
                Mode.BPE -> encodeBpe(normalized)
            }
        }

        val effectivePadId = if (padId >= 0) padId else 0
        val reserve = (if (bosId >= 0) 1 else 0) + (if (eosId >= 0) 1 else 0)
        val maxContent = (safeLen - reserve).coerceAtLeast(0)
        val truncated = if (contentIds.size > maxContent) contentIds.subList(0, maxContent) else contentIds

        val inputIds = LongArray(safeLen) { effectivePadId.toLong() }
        val attentionMask = LongArray(safeLen)
        val tokenTypeIds = LongArray(safeLen)

        var cursor = 0
        if (bosId >= 0 && cursor < safeLen) {
            inputIds[cursor] = bosId.toLong()
            attentionMask[cursor] = 1L
            cursor++
        }
        val limitBeforeEos = safeLen - (if (eosId >= 0) 1 else 0)
        for (id in truncated) {
            if (cursor >= limitBeforeEos) break
            inputIds[cursor] = id.toLong()
            attentionMask[cursor] = 1L
            cursor++
        }
        if (eosId >= 0 && cursor < safeLen) {
            inputIds[cursor] = eosId.toLong()
            attentionMask[cursor] = 1L
        }

        return EncodedTokens(
            inputIds = inputIds,
            attentionMask = attentionMask,
            tokenTypeIds = tokenTypeIds,
        )
    }

    private fun preprocess(text: String): String {
        var s = if (nfkcNormalize) Normalizer.normalize(text, Normalizer.Form.NFKC) else text
        if (lowercase) s = s.lowercase(Locale.ROOT)
        val collapsed = s.trim().replace(Regex("\\s+"), " ")
        if (collapsed.isEmpty()) return ""
        val withPrefix = if (addDummyPrefix && !collapsed.startsWith(SPACE_MARKER)) {
            "$SPACE_MARKER$collapsed"
        } else {
            collapsed
        }
        return withPrefix.replace(' ', SPACE_MARKER)
    }

    private fun encodeUnigramViterbi(input: String): List<Int> {
        val n = input.length
        val bestScore = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val prevIdx = IntArray(n + 1) { -1 }
        val chosenIds = arrayOfNulls<List<Int>>(n + 1)
        bestScore[0] = 0f

        for (i in 0 until n) {
            if (bestScore[i].isInfinite() && bestScore[i] < 0f) continue
            val candidates = normalPiecesByFirstChar[input[i]].orEmpty()
            var matchedAny = false
            for (pieceInfo in candidates) {
                val len = pieceInfo.piece.length
                if (i + len <= n && input.regionMatches(i, pieceInfo.piece, 0, len)) {
                    matchedAny = true
                    val nextScore = bestScore[i] + pieceInfo.score
                    val target = i + len
                    if (nextScore > bestScore[target]) {
                        bestScore[target] = nextScore
                        prevIdx[target] = i
                        chosenIds[target] = listOf(pieceInfo.id)
                    }
                }
            }
            if (!matchedAny) {
                val cp = input.codePointAt(i)
                val step = Character.charCount(cp)
                val target = (i + step).coerceAtMost(n)
                val fallbackIds: List<Int>
                val penalty: Float
                if (byteFallbackIds.isNotEmpty()) {
                    val utf8 = String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8)
                    fallbackIds = utf8.map { b -> byteFallbackIds[b.toInt() and 0xFF] ?: unkId }
                    penalty = BYTE_PENALTY * utf8.size
                } else {
                    fallbackIds = listOf(unkId)
                    penalty = UNK_PENALTY
                }
                val nextScore = bestScore[i] + penalty
                if (nextScore > bestScore[target]) {
                    bestScore[target] = nextScore
                    prevIdx[target] = i
                    chosenIds[target] = fallbackIds
                }
            }
        }

        val segments = ArrayList<List<Int>>()
        var cur = n
        while (cur > 0) {
            val prev = prevIdx[cur]
            if (prev < 0) break
            chosenIds[cur]?.let { segments.add(it) }
            cur = prev
        }
        segments.reverse()
        val result = ArrayList<Int>(segments.sumOf { it.size })
        for (seg in segments) {
            result.addAll(seg)
        }
        return result
    }

    private fun encodeBpe(input: String): List<Int> {
        val symbols = ArrayList<String>(input.length)
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            symbols.add(input.substring(i, i + charCount))
            i += charCount
        }
        if (symbols.size >= 2) {
            if (bpeMerges.isNotEmpty()) {
                while (symbols.size >= 2) {
                    var bestRank = Int.MAX_VALUE
                    var bestIdx = -1
                    for (j in 0 until symbols.size - 1) {
                        val rank = bpeMerges[symbols[j] to symbols[j + 1]]
                        if (rank != null && rank < bestRank) {
                            bestRank = rank
                            bestIdx = j
                        }
                    }
                    if (bestIdx < 0) break
                    val merged = symbols[bestIdx] + symbols[bestIdx + 1]
                    symbols[bestIdx] = merged
                    symbols.removeAt(bestIdx + 1)
                }
            } else {
                // SentencePiece .model (model_type = 2 BPE): merge adjacent pairs whose concatenation
                // exists as a non-special piece in vocabPieces, picking highest score (tie-break earliest j).
                while (symbols.size >= 2) {
                    var bestScore = Float.NEGATIVE_INFINITY
                    var bestIdx = -1
                    for (j in 0 until symbols.size - 1) {
                        val candidate = symbols[j] + symbols[j + 1]
                        val info = vocabPieces[candidate]
                        if (info != null && !info.isSpecial && info.score > bestScore) {
                            bestScore = info.score
                            bestIdx = j
                        }
                    }
                    if (bestIdx < 0) break
                    val merged = symbols[bestIdx] + symbols[bestIdx + 1]
                    symbols[bestIdx] = merged
                    symbols.removeAt(bestIdx + 1)
                }
            }
        }
        val out = ArrayList<Int>(symbols.size)
        for (sym in symbols) {
            val info = vocabPieces[sym]
            if (info != null && !info.isSpecial) {
                out.add(info.id)
            } else if (byteFallbackIds.isNotEmpty()) {
                val utf8 = sym.toByteArray(StandardCharsets.UTF_8)
                utf8.forEach { b -> out.add(byteFallbackIds[b.toInt() and 0xFF] ?: unkId) }
            } else {
                out.add(unkId)
            }
        }
        return out
    }
}
