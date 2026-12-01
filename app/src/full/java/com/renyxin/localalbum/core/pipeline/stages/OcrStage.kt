package com.renyxin.localalbum.core.pipeline.stages

import android.util.Log
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.EnhancedProgressCallback
import com.renyxin.localalbum.core.pipeline.FileProcessingStatus
import com.renyxin.localalbum.core.pipeline.ParallelFileProcessor
import com.renyxin.localalbum.core.pipeline.StageResult
import com.renyxin.localalbum.core.pipeline.StageType
import com.renyxin.localalbum.data.db.dao.MediaDao
import java.io.File

private const val FTS_SYNC_BATCH_SIZE = 500

/**
 * OCR 文字识别阶段（Phase 2 重构）。
 *
 * 通过注入 [OcrProvider] 替代硬编码的旧版 OcrProvider，
 * 使该阶段可切换不同的 OCR 引擎（MLKit / PaddleOCR / Tesseract 等）。
 * 结果写入 [MediaDao]。
 */
class OcrStage(
    private val ocrProviderSupplier: () -> OcrProvider,
    private val mediaDao: MediaDao,
) : AnalysisStage {

    constructor(
        ocrProvider: OcrProvider,
        mediaDao: MediaDao,
    ) : this({ ocrProvider }, mediaDao)

    private val activeProvider: OcrProvider
        get() = ocrProviderSupplier()

    override val stageId = "core:ocr"
    override val stageType = StageType.BUILTIN
    override val displayName = "文字识别"
    // 串行化 ONNX 阶段并依赖 SceneStage：确保 DOCUMENTS_AND_SCREENSHOTS 模式能读取到最新的场景/域标签。
    override val dependencies = listOf(AnalysisStage.STAGE_FACE, AnalysisStage.STAGE_SCENE)
    override val fileConcurrency = 1
    override val reportsCommittedBatches: Boolean = true
    // 字典从 ppocr_keys_v1.txt (6623) 升级到 ppocrv5_dict.txt (18383)，bump 版本号强制重跑
    // v3: 检测/识别预处理重构（等比缩放+填充替代硬拉伸），错字率显著变化，强制全量重跑
    // v4: OCR 召回修复——检测输入 960 动态尺寸、后处理重写为旋转框管线（连通域+行分裂
    //     +minAreaRect+unclip+均分过滤，见 DbBoxGeometry）、源图精确缩放解码 2048、
    //     识别窗动态宽度、区域上限 32→64、落库文本上限 500→2000
    override val modelVersion: Int = 4

    override suspend fun execute(
        filePaths: List<String>,
        progressCallback: suspend (Int, Int) -> Unit,
    ): StageResult {
        return executeEnhanced(filePaths) { processed, total, _, _ ->
            progressCallback(processed, total)
        }
    }

    override suspend fun executeEnhanced(
        filePaths: List<String>,
        enhancedCallback: EnhancedProgressCallback,
    ): StageResult = executeWithCommitTracking(filePaths, enhancedCallback)

    override suspend fun executeWithCommitTracking(
        filePaths: List<String>,
        enhancedCallback: EnhancedProgressCallback,
        onBatchCommitted: suspend (committedPaths: Collection<String>) -> Unit,
    ): StageResult {
        val provider = activeProvider
        val scope = com.renyxin.localalbum.core.analysis.AiAnalysisPreferencesRuntime.current.ocrAnalysisScope
        val targetPaths = when (scope) {
            com.renyxin.localalbum.core.analysis.OcrAnalysisScope.ALL_MEDIA -> filePaths
            com.renyxin.localalbum.core.analysis.OcrAnalysisScope.DISABLED -> emptyList()
            com.renyxin.localalbum.core.analysis.OcrAnalysisScope.DOCUMENTS_AND_SCREENSHOTS -> {
                val infoByPath = LinkedHashMap<String, MediaDao.FileDomainInfo>(filePaths.size)
                filePaths.chunked(FTS_SYNC_BATCH_SIZE).forEach { chunk ->
                    mediaDao.getFileDomainInfos(chunk).forEach { info ->
                        infoByPath[info.filePath] = info
                    }
                }
                filePaths.filter { path ->
                    val info = infoByPath[path]
                    shouldRunSmartOcr(
                        filePath = path,
                        sceneType = info?.sceneType,
                        mediaDomain = info?.mediaDomain,
                        aiLabels = info?.aiLabels,
                    )
                }
            }
        }
        val targetPathSet = targetPaths.toHashSet()
        val skippedPaths = filePaths.filter { it !in targetPathSet }
        val skippedCount = skippedPaths.size
        if (skippedPaths.isNotEmpty()) {
            onBatchCommitted(skippedPaths)
        }
        if (targetPaths.isEmpty()) {
            enhancedCallback(filePaths.size, filePaths.size, null, null)
            return StageResult(
                successCount = filePaths.size,
                failedCount = 0,
                extra = mapOf("textFound" to "0", "skipped" to skippedCount.toString(), "scope" to scope.name),
            )
        }
        if (skippedCount > 0) {
            enhancedCallback(skippedCount, filePaths.size, null, null)
        }

        // 分小批（24 条）并发识别并提交数据库 + FTS 同步，确保温控暂停时仅已提交批次记为 DONE
        var succeededCount = 0
        var failedCount = 0
        var textCount = 0
        val failedPaths = linkedSetOf<String>()
        var completedBeforeBatch = 0

        for (pathsInBatch in targetPaths.chunked(OCR_WRITE_BATCH_SIZE)) {
            val batchOffset = completedBeforeBatch
            val results = ParallelFileProcessor.mapParallel(
                pathsInBatch,
                { processed, _, path, status ->
                    enhancedCallback(skippedCount + batchOffset + processed, filePaths.size, path, status)
                },
                concurrency = com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
                    .effectiveStageConcurrency(stageId, fileConcurrency),
            ) { path ->
                val result = provider.recognize(File(path))
                sanitizeRecognizedText(result)?.take(2000)
            }

            val updates = results.asSequence()
                .filter { it.success }
                .map { MediaDao.OcrTextUpdate(it.path, it.value) }
                .toList()
            if (updates.isNotEmpty()) {
                val committedPaths = updates.map { it.filePath }
                mediaDao.setOcrTexts(updates)
                mediaDao.syncFtsRowsFromMainTable(committedPaths)
                onBatchCommitted(committedPaths)
            }
            for (r in results) {
                if (r.success) {
                    succeededCount++
                    if (!r.value.isNullOrBlank()) textCount++
                } else {
                    failedCount++
                    failedPaths.add(r.path)
                    Log.w("OcrStage", "OCR 识别失败: ${r.path}", r.error)
                }
            }
            completedBeforeBatch += pathsInBatch.size
        }

        return StageResult(
            successCount = skippedCount + succeededCount,
            failedCount = failedCount,
            extra = mapOf(
                "textFound" to textCount.toString(),
                "skipped" to skippedCount.toString(),
                "providerId" to provider.providerId,
                "scope" to scope.name,
            ),
            failedPaths = failedPaths,
        )
    }

    companion object {
        internal const val OCR_WRITE_BATCH_SIZE = 24
        private val ERROR_SENTINEL_PREFIXES = listOf(
            "OCR检测模型未就绪",
            "OCR识别模型未就绪",
            "模型未就绪",
            "OCR失败",
            "OCR识别失败",
        )

        /**
         * 纵深防御：拦截任何旧版或第三方 Provider 返回在 fullText 中的错误哨兵字符串，
         * 转为异常使该文件记为可重试失败而非污染 ocrText 与 FTS。
         */
        internal fun sanitizeRecognizedText(result: OcrProvider.OcrResult): String? {
            val trimmed = result.fullText.trim()
            if (trimmed.isEmpty()) return null
            if (result.blocks.isEmpty() && result.averageConfidence <= 0f &&
                ERROR_SENTINEL_PREFIXES.any { trimmed.startsWith(it) }
            ) {
                throw IllegalStateException("OCR Provider 返回错误哨兵文本: $trimmed")
            }
            return trimmed
        }

        private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9]+")
        private val PATH_SEGMENT_SPLIT_REGEX = Regex("[/\\\\.\\-\\s]+")
        private val TRAILING_DIGITS_REGEX = Regex("\\d+$")

        /** 允许紧跟数字序号的明确文本类英文词（如 `screenshot2026`、`scan001`、`receipt12`）。 */
        private val PATH_ASCII_PREFIX_TOKENS = setOf(
            "screenshot", "screenshots", "screen_shot",
            "document", "documents",
            "scan", "scans", "scanner", "camscanner",
            "receipt", "receipts", "invoice", "invoices",
            "comic", "comics", "manga", "whiteboard",
        )
        /** 仅按整词匹配（不剥离尾部数字），避免误伤 `Note20`、`RedmiNote12`、`denoted` 等普通路径。 */
        private val PATH_ASCII_EXACT_TOKENS = setOf("note", "notes")
        private val PATH_CJK_HINTS = listOf("截屏", "截图", "漫画", "文档", "白板", "扫描", "发票", "票据", "笔记")

        private val SCENE_ASCII_TOKENS = setOf(
            "document", "documents", "screenshot", "screenshots", "text",
            "comic", "comics", "manga", "poster", "posters",
            "book", "books", "sign", "signs", "receipt", "receipts",
            "whiteboard", "whiteboards", "invoice", "invoices",
        )
        private val SCENE_CJK_HINTS = listOf("文档", "截图", "截屏", "漫画", "白板", "发票", "票据")

        internal fun shouldRunSmartOcr(
            filePath: String,
            sceneType: String?,
            mediaDomain: String? = null,
            aiLabels: String? = null,
        ): Boolean {
            val domain = mediaDomain.orEmpty().lowercase()
            if (domain == "document" || domain == "screenshot" || domain == "comic") return true
            if (matchesSceneOrLabelHints(sceneType)) return true
            if (matchesSceneOrLabelHints(aiLabels)) return true
            return matchesPathHints(filePath)
        }

        private fun matchesSceneOrLabelHints(raw: String?): Boolean {
            if (raw.isNullOrBlank()) return false
            val lower = raw.lowercase()
            if (SCENE_CJK_HINTS.any { lower.contains(it) }) return true
            return lower.split(TOKEN_SPLIT_REGEX).any { it in SCENE_ASCII_TOKENS }
        }

        private fun matchesPathHints(filePath: String): Boolean {
            if (filePath.isBlank()) return false
            val lower = filePath.lowercase()
            if (PATH_CJK_HINTS.any { lower.contains(it) }) return true
            // 保留下划线整段检查（如 `screen_shot`）
            if (lower.split(PATH_SEGMENT_SPLIT_REGEX).any { it == "screen_shot" || it == "screen_shots" }) {
                return true
            }
            for (token in lower.split(TOKEN_SPLIT_REGEX)) {
                if (token.isEmpty()) continue
                if (token in PATH_ASCII_EXACT_TOKENS || token in PATH_ASCII_PREFIX_TOKENS) return true
                val alphaOnly = token.replace(TRAILING_DIGITS_REGEX, "")
                if (alphaOnly.isNotEmpty() && alphaOnly != token && alphaOnly in PATH_ASCII_PREFIX_TOKENS) {
                    return true
                }
            }
            return false
        }
    }
}
