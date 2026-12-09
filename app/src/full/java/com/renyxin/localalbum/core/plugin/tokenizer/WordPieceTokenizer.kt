package com.renyxin.localalbum.core.plugin.tokenizer

import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale

/**
 * 纯 Kotlin BERT / WordPiece 分词器（零 JNI / Python / HuggingFace 原生依赖）。
 *
 * 支持 `vocab.txt` 与 HuggingFace `tokenizer.json`（`model.vocab` + `added_tokens`），
 * 完整实现：
 * - 可选 NFKC 归一化与小写化
 * - BERT 基础切分：空白切分、控制字符清洗、CJK 表意字符逐字切分、ASCII/Unicode 标点隔离
 * - 贪心最长匹配 `##` 子词切分（越界或未知词回退 `[UNK]`）
 * - `[CLS]` / `[SEP]` / `[PAD]` 包装及 `attentionMask`、`tokenTypeIds` 生成
 */
class WordPieceTokenizer(
    private val vocab: Map<String, Int>,
    private val lowercase: Boolean = true,
    private val nfkcNormalize: Boolean = false,
    private val maxInputCharsPerWord: Int = DEFAULT_MAX_INPUT_CHARS_PER_WORD,
    private val clsToken: String = DEFAULT_CLS_TOKEN,
    private val sepToken: String = DEFAULT_SEP_TOKEN,
    private val unkToken: String = DEFAULT_UNK_TOKEN,
    private val padToken: String = DEFAULT_PAD_TOKEN,
) : TextTokenizer {

    companion object {
        const val DEFAULT_MAX_INPUT_CHARS_PER_WORD = 200
        const val DEFAULT_CLS_TOKEN = "[CLS]"
        const val DEFAULT_SEP_TOKEN = "[SEP]"
        const val DEFAULT_UNK_TOKEN = "[UNK]"
        const val DEFAULT_PAD_TOKEN = "[PAD]"

        fun fromVocabTxt(
            vocabFile: File,
            lowercase: Boolean = true,
            nfkcNormalize: Boolean = false,
        ): WordPieceTokenizer {
            val raw = vocabFile.readText(StandardCharsets.UTF_8)
                .replace("\r\n", "\n")
                .replace("\r", "\n")
            val lines = raw.split('\n').toMutableList()
            while (lines.isNotEmpty() && lines.last().isEmpty()) {
                lines.removeAt(lines.lastIndex)
            }
            val map = LinkedHashMap<String, Int>(lines.size)
            lines.forEachIndexed { idx, token ->
                if (token.isNotEmpty() && token !in map) {
                    map[token] = idx
                }
            }
            return WordPieceTokenizer(
                vocab = map,
                lowercase = lowercase,
                nfkcNormalize = nfkcNormalize,
            )
        }

        fun fromTokenizerJson(
            tokenizerJsonFile: File,
            lowercase: Boolean = true,
            nfkcNormalize: Boolean = false,
        ): WordPieceTokenizer {
            val root = JSONObject(tokenizerJsonFile.readText(StandardCharsets.UTF_8))
            val model = root.getJSONObject("model")
            val vocabObj = model.getJSONObject("vocab")
            val map = LinkedHashMap<String, Int>(vocabObj.length())
            val keys = vocabObj.keys()
            while (keys.hasNext()) {
                val tok = keys.next()
                map[tok] = vocabObj.getInt(tok)
            }
            val added = root.optJSONArray("added_tokens")
            if (added != null) {
                for (i in 0 until added.length()) {
                    val item = added.optJSONObject(i) ?: continue
                    val content = item.optString("content", "")
                    val id = item.optInt("id", -1)
                    if (content.isNotEmpty() && id >= 0) {
                        map[content] = id
                    }
                }
            }
            val normObj = root.optJSONObject("normalizer")
            val effectiveLower = if (normObj != null && normObj.has("lowercase")) {
                normObj.optBoolean("lowercase", lowercase)
            } else {
                lowercase
            }
            return WordPieceTokenizer(
                vocab = map,
                lowercase = effectiveLower,
                nfkcNormalize = nfkcNormalize,
            )
        }

        internal fun isChineseChar(cp: Int): Boolean =
            (cp in 0x4E00..0x9FFF) ||
                (cp in 0x3400..0x4DBF) ||
                (cp in 0x20000..0x2A6DF) ||
                (cp in 0x2A700..0x2B73F) ||
                (cp in 0x2B740..0x2B81F) ||
                (cp in 0x2B820..0x2CEAF) ||
                (cp in 0xF900..0xFAFF) ||
                (cp in 0x2F800..0x2FA1F)

        internal fun isPunctuation(cp: Int): Boolean {
            if ((cp in 33..47) || (cp in 58..64) || (cp in 91..96) || (cp in 123..126)) {
                return true
            }
            val type = Character.getType(cp)
            return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                type == Character.DASH_PUNCTUATION.toInt() ||
                type == Character.START_PUNCTUATION.toInt() ||
                type == Character.END_PUNCTUATION.toInt() ||
                type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.OTHER_PUNCTUATION.toInt()
        }

        private fun isControl(cp: Int): Boolean {
            if (cp == '\t'.code || cp == '\n'.code || cp == '\r'.code) return false
            val type = Character.getType(cp)
            return type == Character.CONTROL.toInt() ||
                type == Character.FORMAT.toInt() ||
                type == Character.PRIVATE_USE.toInt() ||
                type == Character.SURROGATE.toInt() ||
                type == Character.UNASSIGNED.toInt()
        }

        private fun isWhitespace(cp: Int): Boolean =
            cp == ' '.code || cp == '\t'.code || cp == '\n'.code || cp == '\r'.code ||
                Character.isWhitespace(cp) || Character.getType(cp) == Character.SPACE_SEPARATOR.toInt()
    }

    private val padId: Int = vocab[padToken] ?: 0
    private val unkId: Int = vocab[unkToken] ?: vocab["<unk>"] ?: 0
    private val clsId: Int = vocab[clsToken] ?: -1
    private val sepId: Int = vocab[sepToken] ?: -1

    override fun encode(text: String, maxSeqLen: Int): EncodedTokens {
        val safeLen = maxSeqLen.coerceAtLeast(1)
        val cleaned = preprocessText(text)
        val basicTokens = basicTokenize(cleaned)

        val pieceIds = ArrayList<Int>(basicTokens.size * 2)
        for (word in basicTokens) {
            tokenizeWordPiece(word, pieceIds)
        }

        val reserved = (if (clsId >= 0) 1 else 0) + (if (sepId >= 0) 1 else 0)
        val maxContent = (safeLen - reserved).coerceAtLeast(0)
        val truncated = if (pieceIds.size > maxContent) pieceIds.subList(0, maxContent) else pieceIds

        val inputIds = LongArray(safeLen) { padId.toLong() }
        val attentionMask = LongArray(safeLen)
        val tokenTypeIds = LongArray(safeLen)

        var cursor = 0
        if (clsId >= 0 && cursor < safeLen) {
            inputIds[cursor] = clsId.toLong()
            attentionMask[cursor] = 1L
            cursor++
        }
        for (id in truncated) {
            if (cursor >= safeLen - (if (sepId >= 0) 1 else 0)) break
            inputIds[cursor] = id.toLong()
            attentionMask[cursor] = 1L
            cursor++
        }
        if (sepId >= 0 && cursor < safeLen) {
            inputIds[cursor] = sepId.toLong()
            attentionMask[cursor] = 1L
        }

        return EncodedTokens(
            inputIds = inputIds,
            attentionMask = attentionMask,
            tokenTypeIds = tokenTypeIds,
        )
    }

    private fun preprocessText(text: String): String {
        val normalized = if (nfkcNormalize) {
            Normalizer.normalize(text, Normalizer.Form.NFKC)
        } else {
            text
        }
        val sb = StringBuilder(normalized.length)
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            val charCount = Character.charCount(cp)
            when {
                cp == 0 || cp == 0xFFFD || isControl(cp) -> Unit
                isWhitespace(cp) -> sb.append(' ')
                isChineseChar(cp) -> {
                    sb.append(' ')
                    sb.appendCodePoint(cp)
                    sb.append(' ')
                }
                else -> sb.appendCodePoint(cp)
            }
            i += charCount
        }
        val intermediate = sb.toString()
        return if (lowercase) intermediate.lowercase(Locale.ROOT) else intermediate
    }

    private fun basicTokenize(text: String): List<String> {
        val tokens = ArrayList<String>()
        for (wsPart in text.split(' ')) {
            if (wsPart.isEmpty()) continue
            splitOnPunctuation(wsPart, tokens)
        }
        return tokens
    }

    private fun splitOnPunctuation(token: String, out: MutableList<String>) {
        val current = StringBuilder()
        var i = 0
        while (i < token.length) {
            val cp = token.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (isPunctuation(cp)) {
                if (current.isNotEmpty()) {
                    out.add(current.toString())
                    current.setLength(0)
                }
                out.add(String(Character.toChars(cp)))
            } else {
                current.appendCodePoint(cp)
            }
            i += charCount
        }
        if (current.isNotEmpty()) {
            out.add(current.toString())
        }
    }

    private fun tokenizeWordPiece(word: String, out: MutableList<Int>) {
        if (word.length > maxInputCharsPerWord) {
            out.add(unkId)
            return
        }
        val subIds = ArrayList<Int>()
        var start = 0
        var isBad = false
        while (start < word.length) {
            var end = word.length
            var curId: Int? = null
            while (start < end) {
                val substr = if (start > 0) {
                    "##" + word.substring(start, end)
                } else {
                    word.substring(start, end)
                }
                val found = vocab[substr]
                if (found != null) {
                    curId = found
                    break
                }
                end--
            }
            if (curId == null) {
                isBad = true
                break
            }
            subIds.add(curId)
            start = end
        }
        if (isBad) {
            out.add(unkId)
        } else {
            out.addAll(subIds)
        }
    }
}
