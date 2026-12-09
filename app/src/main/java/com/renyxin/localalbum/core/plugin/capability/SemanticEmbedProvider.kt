package com.renyxin.localalbum.core.plugin.capability

import java.io.File

/**
 * 语义嵌入提供者接口。
 *
 * 将图像与自然语言查询映射到同一向量空间，支持"日落时分的海滩"这类自然语言检索。
 * 每种实现（概念向量、CLIP、SigLIP 等）提供不同的语义理解精度。
 *
 * ## 使用场景
 * - 管道批处理：[SemanticStage] 逐图调用 [embedImage]
 * - 搜索：用户输入查询 → [embedText] → 余弦相似度检索
 *
 * @see com.renyxin.localalbum.core.plugin.capability.builtin.ConceptEmbedProvider 内置默认实现
 */
interface SemanticEmbedProvider {
    /** Provider 唯一标识；用于能力选择，不等同于 pipelineScope 或向量 spaceId。 */
    val providerId: String

    /** 模型稳定标识。默认与 Provider 相同，组合 Provider 可覆盖为实际模型身份。 */
    val modelId: String get() = providerId

    /** 模型/权重或预处理发生不兼容变化时必须递增。 */
    val modelVersion: Int get() = 1

    /** 人类可读显示名称 */
    val displayName: String

    /** 嵌入向量维度 */
    val embeddingDim: Int

    /** 若为 true，检索路径跳过 BilingualQueryBridge 英文翻译，直接传入原生查询词。 */
    val skipEnglishTranslation: Boolean get() = false

    /**
     * 将图片编码为语义嵌入向量。
     *
     * @param file 图片文件
     * @param context 可选的图像上下文（如已分析的场景标签/OCR 文本，用于辅助编码）
     * @return L2 归一化向量，失败返回 null
     */
    suspend fun embedImage(file: File, context: ImageContext? = null): FloatArray?

    /**
     * 将自然语言查询编码为语义嵌入向量。
     *
     * @param query 用户查询文本（中文或英文）
     * @return L2 归一化向量
     */
    suspend fun embedText(query: String): FloatArray

    /** 释放模型资源 */
    suspend fun release()

    /**
     * 图像上下文，辅助语义编码。
     *
     * @property sceneType 已分析的场景标签（可选）
     * @property ocrText 已识别的 OCR 文本（可选）
     * @property qualityScore 质量评分（可选）
     */
    data class ImageContext(
        val sceneType: String? = null,
        val ocrText: String? = null,
        val qualityScore: Float = 0f,
    )
}

/**
 * 支持「解码/预处理」与「模型推理」解耦流水线执行的 [SemanticEmbedProvider] 扩展接口。
 *
 * 单飞视觉模型（`fileConcurrency == 1`）在执行当前照片 ViT 推理的同时，可在有界小缓冲
 * （例如 2 槽，约 2~3 MB）内并行预解码并归一化下一张照片，从而在不改动模型、不增加
 * 额外模型会话内存的前提下隐藏几乎全部存储 I/O 与 JPEG/HEIF 解码耗时。
 */
interface PipelinedSemanticEmbedProvider : SemanticEmbedProvider {
    /** 仅执行图像解码与张量预处理（实现方须在本方法内及时回收中间 Bitmap），失败返回 null。 */
    suspend fun prepareImageInput(
        file: File,
        context: SemanticEmbedProvider.ImageContext? = null,
    ): Any?

    /** 对 [prepareImageInput] 产出的张量输入执行模型前向推理并返回 L2 归一化向量。 */
    suspend fun embedPreparedInput(
        preparedInput: Any,
        file: File,
        context: SemanticEmbedProvider.ImageContext? = null,
    ): FloatArray?
}
