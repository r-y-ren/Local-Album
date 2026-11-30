package com.renyxin.localalbum.core.plugin.capability.builtin

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * CLIP BPE 分词器（标准 open_clip 实现）。
 *
 * 从 assets 读取 `vocab.json`（token→id）与 `merges.txt`（BPE 合并优先级），
 * 将自然语言文本编码为 CLIP 文本编码器所需的 input_ids（长度固定为 [contextLength]）。
 *
 * 算法与 HuggingFace `CLIPTokenizer` / open_clip `SimpleTokenizer` 一致：
 * 1. 空白规范化 + 小写化 + CLIP 正则切词
 * 2. 每个词做 byte-level 字节→Unicode 映射，并按 CLIP 词表规范向词尾符号追加 `</w>`
 * 3. 按 merges 优先级同步合并同词内全部最高优先级相邻对，得到子词序列
 * 4. 查 vocab.json 得 token id
 * 5. 前后加 `<|startoftext|>` / `<|endoftext|>`，截断/补零到 [contextLength]
 *
 * @param context Android 上下文，用于访问 assets
 * @param assetDir CLIP 模型所在 assets 子目录（如 "models/eva02_clip"）
 * @param contextLength 文本最大 token 长度（CLIP 默认 77）
 */
class ClipBpeTokenizer private constructor(
    private val vocab: Map<String, Int>,
    private val merges: Map<String, Int>,
    private val contextLength: Int,
) {
    constructor(
        context: Context,
        assetDir: String,
        contextLength: Int = 77,
    ) : this(
        vocab = loadVocab(BufferedReader(InputStreamReader(context.assets.open("$assetDir/vocab.json")))),
        merges = loadMerges(BufferedReader(InputStreamReader(context.assets.open("$assetDir/merges.txt")))),
        contextLength = contextLength,
    )

    internal constructor(
        vocabReader: BufferedReader,
        mergesReader: BufferedReader,
        contextLength: Int = 77,
    ) : this(
        vocab = loadVocab(vocabReader),
        merges = loadMerges(mergesReader),
        contextLength = contextLength,
    )

    companion object {
        private const val SOT_TOKEN = "<|startoftext|>"
        private const val EOT_TOKEN = "<|endoftext|>"
        private const val END_OF_WORD = "</w>"
        private const val MAX_BPE_CACHE_SIZE = 2048

        private val WHITESPACE_REGEX = Regex("\\s+")

        // CLIP 正则：与 open_clip/transformers 一致
        private val CLIP_PATTERN = Regex(
            """<\|startoftext\|>|<\|endoftext\|>|'s|'t|'re|'ve|'m|'ll|'d|[\p{L}]+|[\p{N}]+|[^\s\p{L}\p{N}]+""",
            RegexOption.IGNORE_CASE,
        )

        private fun loadVocab(reader: BufferedReader): Map<String, Int> {
            val text = reader.use { it.readText() }
            val obj = JSONObject(text)
            val map = HashMap<String, Int>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.getInt(k)
            }
            return map
        }

        private fun loadMerges(reader: BufferedReader): Map<String, Int> {
            val map = HashMap<String, Int>()
            reader.useLines { lines ->
                var rank = 0
                for (line in lines) {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                    map[trimmed] = rank++
                }
            }
            return map
        }

        /**
         * 字节 → Unicode 字符映射（HuggingFace byte_to_unicode）。
         * 将 0..255 中不可打印的控制字节映射到可打印 Unicode 区间，避免 vocab 中出现不可见字符。
         */
        private fun bytesToUnicode(): Map<Int, String> {
            val out = HashMap<Int, String>(256)
            val printable = ((0x21..0x7E) + (0xA1..0xAC) + (0xAE..0xFF)).toHashSet()
            var extra = 256
            for (b in 0..255) {
                out[b] = if (b in printable) String(Character.toChars(b))
                else String(Character.toChars(extra++))
            }
            return out
        }
    }

    private val byteEncoder: Map<Int, String> = bytesToUnicode()
    private val sotId: Int = vocab[SOT_TOKEN] ?: 49406
    private val eotId: Int = vocab[EOT_TOKEN] ?: 49407
    private val bpeCache = ConcurrentHashMap<String, List<String>>()

    /** 词表大小 */
    val vocabSize: Int get() = vocab.size

    /**
     * 将文本编码为固定长度的 token id 数组（Long），不足补 0，超长截断保留 SOT…EOT。
     */
    fun encode(text: String): LongArray {
        val ids = ArrayList<Int>(contextLength)
        ids.add(sotId)
        val cleaned = WHITESPACE_REGEX.replace(text.trim(), " ").lowercase(Locale.ROOT)
        if (cleaned.isNotEmpty()) {
            for (tok in bpeEncode(cleaned)) {
                val id = vocab[tok]
                if (id != null) ids.add(id)
                if (ids.size >= contextLength - 1) break
            }
        }
        ids.add(eotId)
        // 截断或补零（open_clip 文本编码器使用 argmax 定位 EOT=49407，因此尾部必须补 0）
        val out = LongArray(contextLength)
        val n = minOf(ids.size, contextLength)
        for (i in 0 until n) out[i] = ids[i].toLong()
        // 末位若被截断，强制为 EOT
        if (ids.size >= contextLength) out[contextLength - 1] = eotId.toLong()
        return out
    }

    // ---- BPE 核心 ----

    internal fun bpeEncode(cleanedLowerText: String): List<String> {
        val tokens = ArrayList<String>()
        for (raw in CLIP_PATTERN.findAll(cleanedLowerText)) {
            val word = raw.value
            if (word == SOT_TOKEN || word == EOT_TOKEN) {
                tokens.add(word)
                continue
            }
            // byte-level 映射
            val mapped = StringBuilder(word.length)
            for (b in word.toByteArray(Charsets.UTF_8)) {
                mapped.append(byteEncoder[b.toInt() and 0xFF])
            }
            val mappedStr = mapped.toString()
            if (mappedStr.isEmpty()) continue

            tokens.addAll(bpeForMappedWord(mappedStr))
        }
        return tokens
    }

    private fun bpeForMappedWord(mappedWord: String): List<String> {
        bpeCache[mappedWord]?.let { return it }

        // CLIP BPE 词表规定每个词的最后一个符号必须带 </w> 词尾标记（占 vocab.json 70% 以上词条），
        // 缺失 </w> 会导致所有完整单词错配到罕见词缀 ID。
        val symbols = ArrayList<String>(mappedWord.length)
        for (i in mappedWord.indices) {
            val ch = mappedWord[i].toString()
            symbols.add(if (i == mappedWord.lastIndex) ch + END_OF_WORD else ch)
        }
        val merged = bpeMerge(symbols)
        if (bpeCache.size < MAX_BPE_CACHE_SIZE) {
            bpeCache.putIfAbsent(mappedWord, merged)
        }
        return merged
    }

    private fun bpeMerge(initial: List<String>): List<String> {
        if (initial.size < 2) return initial
        var word = initial
        while (word.size >= 2) {
            var bestRank = Int.MAX_VALUE
            var bestFirst: String? = null
            var bestSecond: String? = null
            for (i in 0 until word.size - 1) {
                val first = word[i]
                val second = word[i + 1]
                val rank = merges["$first $second"]
                if (rank != null && rank < bestRank) {
                    bestRank = rank
                    bestFirst = first
                    bestSecond = second
                }
            }
            if (bestFirst == null || bestSecond == null) break

            // 与 open_clip SimpleTokenizer 一致：同轮合并当前词内全部出现的 (bestFirst, bestSecond)
            val next = ArrayList<String>(word.size)
            var i = 0
            while (i < word.size) {
                if (i < word.size - 1 && word[i] == bestFirst && word[i + 1] == bestSecond) {
                    next.add(bestFirst + bestSecond)
                    i += 2
                } else {
                    next.add(word[i])
                    i += 1
                }
            }
            word = next
        }
        return word
    }
}
