package com.renyxin.localalbum.core.plugin.tokenizer

/**
 * 分词输出张量序列（已按 `maxSeqLen` 截断与填充）。
 */
data class EncodedTokens(
    val inputIds: LongArray,
    val attentionMask: LongArray,
    val tokenTypeIds: LongArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedTokens) return false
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
 * 纯 Kotlin 文本分词器接口（仅存在于 `full` 源集）。
 */
interface TextTokenizer {
    fun encode(text: String, maxSeqLen: Int): EncodedTokens
}
