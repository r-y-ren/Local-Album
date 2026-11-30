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
    private val ocrProvider: OcrProvider,
    private val mediaDao: MediaDao,
) : AnalysisStage {

    override val stageId = "core:ocr"
    override val stageType = StageType.BUILTIN
    override val displayName = "文字识别"
    // 串行化 ONNX 阶段并依赖 SceneStage：确保 DOCUMENTS_AND_SCREENSHOTS 模式能读取到最新的场景/域标签。
    override val dependencies = listOf(AnalysisStage.STAGE_FACE, AnalysisStage.STAGE_SCENE)
    override val fileConcurrency = 1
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
    ): StageResult {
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
        val skippedCount = (filePaths.size - targetPaths.size).coerceAtLeast(0)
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
        // 文件级并行 OCR 识别（推理无 DB 写锁，识别完成后按批事务落库 + FTS 同步）
        val results = ParallelFileProcessor.mapParallel(
            targetPaths,
            { processed, _, path, status ->
                enhancedCallback(skippedCount + processed, filePaths.size, path, status)
            },
            concurrency = com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
                .effectiveStageConcurrency(stageId, fileConcurrency),
        ) { path ->
            val result = ocrProvider.recognize(File(path))
            // 文字密集图（文档/长截图/海报）64 区域 × 每行 20+ 字轻松超过 500 字，
            // 上限放大到 2000 保证 FTS 索引覆盖绝大部分画面文本
            if (result.fullText.isNotBlank()) result.fullText.take(2000) else null
        }
        val updates = results.asSequence()
            .filter { it.success }
            .map { MediaDao.OcrTextUpdate(it.path, it.value) }
            .toList()
        updates.chunked(FTS_SYNC_BATCH_SIZE).forEach { batch ->
            mediaDao.setOcrTexts(batch)
            mediaDao.syncFtsRowsFromMainTable(batch.map { it.filePath })
        }
        val success = skippedCount + results.count { it.success }
        val failed = results.count { !it.success }
        val textCount = results.count { it.success && !it.value.isNullOrBlank() }
        results.filter { !it.success }.forEach {
            Log.w("OcrStage", "OCR 识别失败: ${it.path}", it.error)
        }

        return StageResult(
            successCount = success,
            failedCount = failed,
            extra = mapOf(
                "textFound" to textCount.toString(),
                "skipped" to skippedCount.toString(),
                "providerId" to ocrProvider.providerId,
                "scope" to scope.name,
            ),
            failedPaths = results.filterNot { it.success }.mapTo(linkedSetOf()) { it.path },
        )
    }

    companion object {
        private val PATH_TEXT_HINTS = listOf(
            "screenshot", "screenshots", "screen_shot", "截屏", "截图",
            "document", "documents", "scan", "receipt", "invoice", "note", "notes",
            "comic", "manga", "漫画", "文档", "白板",
        )
        private val SCENE_TEXT_HINTS = listOf(
            "document", "screenshot", "text", "comic", "manga", "poster",
            "book", "sign", "receipt", "whiteboard", "文档", "截图", "漫画",
        )

        internal fun shouldRunSmartOcr(
            filePath: String,
            sceneType: String?,
            mediaDomain: String? = null,
            aiLabels: String? = null,
        ): Boolean {
            val domain = mediaDomain.orEmpty().lowercase()
            if (domain == "document" || domain == "screenshot" || domain == "comic") return true
            val scene = sceneType.orEmpty().lowercase()
            if (SCENE_TEXT_HINTS.any { scene.contains(it) }) return true
            val labels = aiLabels.orEmpty().lowercase()
            if (SCENE_TEXT_HINTS.any { labels.contains(it) }) return true
            val lowerPath = filePath.lowercase()
            return PATH_TEXT_HINTS.any { lowerPath.contains(it) }
        }
    }
}
