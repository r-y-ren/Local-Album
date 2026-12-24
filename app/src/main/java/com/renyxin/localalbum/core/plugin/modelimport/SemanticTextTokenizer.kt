package com.renyxin.localalbum.core.plugin.modelimport

import com.renyxin.localalbum.core.plugin.capability.builtin.ClipBpeTokenizer
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 跨版本语义文本编码结果（位于 `main` 源集，不引用 `full`-only 分词器类型）。
 */
data class SemanticEncodedText(
    val inputIds: LongArray,
    val attentionMask: LongArray,
    val tokenTypeIds: LongArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SemanticEncodedText) return false
        return inputIds.contentEquals(other.inputIds) &&
            attentionMask.contentEquals(other.attentionMask) &&
            tokenTypeIds.contentEquals(other.tokenTypeIds)
    }

    override fun hashCode(): Int {
        var result = inputIds.contentHashCode()
        result = 31 * result + attentionMask.contentHashCode()
        result = 31 * result + tokenTypeIds.contentHashCode()
        return result
    }
}

/**
 * 跨版本语义文本分词器抽象。
 */
fun interface SemanticTextTokenizer {
    fun encode(text: String, maxSeqLen: Int): SemanticEncodedText
}

/**
 * 按模型包契约加载分词器的工厂接口。
 *
 * - `full` 绑定 `FullSemanticTextTokenizerLoader`（支持 `byte_bpe`、`wordpiece`、`sentencepiece`）；
 * - `lite` 绑定 [ByteBpeOnlySemanticTextTokenizerLoader]（保持 `lite` DEX 零额外分词器依赖）。
 */
interface SemanticTextTokenizerLoader {
    fun load(record: ImportedModelRecord): SemanticTextTokenizer
}

object ByteBpeOnlySemanticTextTokenizerLoader : SemanticTextTokenizerLoader {
    override fun load(record: ImportedModelRecord): SemanticTextTokenizer {
        val contract = record.manifest.contract as? ImportedSlotContract.SemanticClipContract
            ?: throw ModelImportException("需要 SemanticClipContract 才能加载分词器")
        if (contract.tokenizerType != ModelImportSpec.TOKENIZER_BYTE_BPE) {
            throw UnsupportedOperationException(
                "当前版本仅支持 byte_bpe 分词器，不支持 '${contract.tokenizerType}'",
            )
        }
        val modelDir = File(record.storageDirPath)
        val vocabFile = File(modelDir, record.manifest.files.getValue("vocab"))
        val mergesFile = File(modelDir, record.manifest.files.getValue("merges"))
        val vocabObj = JSONObject(vocabFile.readText(StandardCharsets.UTF_8))
        val defaultSotId = vocabObj.optInt("<|startoftext|>", 49406)
        val hasVocabEot = vocabObj.has("<|endoftext|>")
        val defaultEotId = if (hasVocabEot) vocabObj.optInt("<|endoftext|>", 49407) else 49407
        val effectiveSeqLen = if (record.manifest.schemaVersion >= 2) contract.maxSeqLen else contract.contextLength
        val bpe = vocabFile.bufferedReader(StandardCharsets.UTF_8).use { vr ->
            mergesFile.bufferedReader(StandardCharsets.UTF_8).use { mr ->
                ClipBpeTokenizer(vr, mr, effectiveSeqLen)
            }
        }
        val sotId = contract.sotTokenId
        val eotId = contract.eotTokenId
        return SemanticTextTokenizer { text, maxSeqLen ->
            val ids = if (maxSeqLen == effectiveSeqLen) {
                bpe.encode(text)
            } else {
                vocabFile.bufferedReader(StandardCharsets.UTF_8).use { vr ->
                    mergesFile.bufferedReader(StandardCharsets.UTF_8).use { mr ->
                        ClipBpeTokenizer(vr, mr, maxSeqLen).encode(text)
                    }
                }
            }
            if (ids.isNotEmpty()) {
                if (ids.size == 1) {
                    if (eotId != defaultEotId) ids[0] = eotId.toLong()
                } else {
                    val eotIdx = if (defaultEotId == 0) {
                        val lastNonZero = ids.indexOfLast { it != 0L }
                        if (lastNonZero >= 0) (lastNonZero + 1).coerceAtMost(ids.lastIndex) else 1
                    } else {
                        ids.indexOfLast { it != 0L }
                    }
                    if (sotId != defaultSotId) ids[0] = sotId.toLong()
                    if (eotId != defaultEotId && (hasVocabEot || defaultEotId != 0) && eotIdx > 0) {
                        ids[eotIdx] = eotId.toLong()
                    }
                }
            }
            val mask = LongArray(ids.size)
            val targetEot = eotId.toLong()
            for (i in ids.indices) {
                mask[i] = 1L
                if (i > 0 && ids[i] == targetEot) break
            }
            SemanticEncodedText(
                inputIds = ids,
                attentionMask = mask,
                tokenTypeIds = LongArray(ids.size),
            )
        }
    }
}
