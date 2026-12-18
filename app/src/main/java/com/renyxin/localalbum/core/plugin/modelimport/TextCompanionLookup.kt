package com.renyxin.localalbum.core.plugin.modelimport

/**
 * 文本伴侣模型（`mode = "text_only_companion"`）的向量空间元数据。
 *
 * 保存在 `main` 源集，不引用任何 `full`-only 分词器或原生运行时类型。
 */
data class TextCompanionSpaceInfo(
    val spaceId: String,
    val providerId: String,
    val modelId: String,
    val modelVersion: Int,
    val displayName: String,
    val embeddingDim: Int,
    val skipEnglishTranslation: Boolean,
    val tokenizerType: String,
    val storageBytes: Long = 0L,
)

/**
 * 跨版本抽象：为共享检索路径提供伴侣文本空间查询与内存裁剪入口。
 *
 * - `full` 绑定 `TextCompanionRegistry`（`LruCache(3)` + 纯 Kotlin 分词 + ORT）；
 * - `lite` 绑定 [NoOpTextCompanionLookup]。
 */
interface TextCompanionLookup {
    fun activeCompanionSpaces(): List<TextCompanionSpaceInfo>
    suspend fun embedQuery(spaceId: String, query: String): FloatArray?
    fun trimMemory(level: Int)

    suspend fun importCompanionZip(zipFile: java.io.File): Result<TextCompanionSpaceInfo> =
        Result.failure(UnsupportedOperationException("当前版本不支持文本伴侣导入"))

    fun removeCompanionSpace(spaceId: String): Boolean = false
}

object NoOpTextCompanionLookup : TextCompanionLookup {
    override fun activeCompanionSpaces(): List<TextCompanionSpaceInfo> = emptyList()
    override suspend fun embedQuery(spaceId: String, query: String): FloatArray? = null
    override fun trimMemory(level: Int) = Unit
}
