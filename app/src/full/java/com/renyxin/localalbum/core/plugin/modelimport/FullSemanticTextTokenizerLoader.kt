package com.renyxin.localalbum.core.plugin.modelimport

import com.renyxin.localalbum.core.plugin.tokenizer.SentencePieceTokenizer
import com.renyxin.localalbum.core.plugin.tokenizer.TextTokenizer
import com.renyxin.localalbum.core.plugin.tokenizer.WordPieceTokenizer
import java.io.File

/**
 * Full 版语义模型分词器加载器（支持 `byte_bpe`、`wordpiece`、`sentencepiece`）。
 */
object FullSemanticTextTokenizerLoader : SemanticTextTokenizerLoader {

    override fun load(record: ImportedModelRecord): SemanticTextTokenizer {
        val contract = record.manifest.contract as? ImportedSlotContract.SemanticClipContract
            ?: throw ModelImportException("需要 SemanticClipContract 才能加载分词器")
        if (contract.tokenizerType == ModelImportSpec.TOKENIZER_BYTE_BPE) {
            return ByteBpeOnlySemanticTextTokenizerLoader.load(record)
        }
        val modelDir = File(record.storageDirPath)
        val inner: TextTokenizer = when (contract.tokenizerType) {
            ModelImportSpec.TOKENIZER_WORDPIECE -> {
                val vocabTxt = record.manifest.files["vocabTxt"]?.let { File(modelDir, it) }
                val tokenizerJson = record.manifest.files["tokenizerJson"]?.let { File(modelDir, it) }
                when {
                    vocabTxt != null && vocabTxt.isFile -> WordPieceTokenizer.fromVocabTxt(
                        vocabFile = vocabTxt,
                        lowercase = contract.lowercase,
                        nfkcNormalize = contract.nfkcNormalize,
                    )
                    tokenizerJson != null && tokenizerJson.isFile -> WordPieceTokenizer.fromTokenizerJson(
                        tokenizerJsonFile = tokenizerJson,
                        lowercase = contract.lowercase,
                        nfkcNormalize = contract.nfkcNormalize,
                    )
                    else -> throw ModelImportException("wordpiece 缺少词表文件")
                }
            }
            ModelImportSpec.TOKENIZER_SENTENCEPIECE -> {
                val spModel = record.manifest.files["spModel"]?.let { File(modelDir, it) }
                val tokenizerJson = record.manifest.files["tokenizerJson"]?.let { File(modelDir, it) }
                when {
                    tokenizerJson != null && tokenizerJson.isFile -> SentencePieceTokenizer.fromTokenizerJson(
                        tokenizerJsonFile = tokenizerJson,
                        lowercase = contract.lowercase,
                        nfkcNormalize = contract.nfkcNormalize,
                        addBosOverride = contract.addBos,
                        padIdOverride = contract.padTokenId,
                    )
                    spModel != null && spModel.isFile -> SentencePieceTokenizer.fromModelProto(
                        modelFile = spModel,
                        lowercase = contract.lowercase,
                        nfkcNormalize = contract.nfkcNormalize,
                        addBosOverride = contract.addBos,
                        padIdOverride = contract.padTokenId,
                    )
                    else -> throw ModelImportException("sentencepiece 缺少模型或 tokenizer.json 文件")
                }
            }
            else -> throw ModelImportException("不支持的分词器类型: ${contract.tokenizerType}")
        }
        return SemanticTextTokenizer { text, maxSeqLen ->
            val encoded = inner.encode(text, maxSeqLen)
            SemanticEncodedText(
                inputIds = encoded.inputIds,
                attentionMask = encoded.attentionMask,
                tokenTypeIds = encoded.tokenTypeIds,
            )
        }
    }
}
