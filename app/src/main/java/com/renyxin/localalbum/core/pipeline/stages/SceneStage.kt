package com.renyxin.localalbum.core.pipeline.stages

import android.util.Log
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import com.renyxin.localalbum.core.concurrent.InferenceMetrics
import com.renyxin.localalbum.core.concurrent.ThermalGuard
import com.renyxin.localalbum.core.plugin.capability.BatchSceneProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.EnhancedProgressCallback
import com.renyxin.localalbum.core.pipeline.FileProcessingStatus
import com.renyxin.localalbum.core.pipeline.ParallelFileProcessor
import com.renyxin.localalbum.core.pipeline.StageResult
import com.renyxin.localalbum.core.pipeline.StageType
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.SceneTypeUpdate
import java.io.File

/**
 * 场景分类阶段（Phase 2 重构）。
 *
 * 通过注入 [SceneProvider] 替代硬编码的 [com.renyxin.localalbum.core.analysis.SceneClassifier]，
 * 使该阶段可切换不同的场景分类模型（启发式 / EfficientNet / CLIP 等）。
 * 结果写入 [MediaDao]。
 */
class SceneStage(
    private val sceneProviderSupplier: () -> SceneProvider,
    private val mediaDao: MediaDao,
) : AnalysisStage {

    constructor(
        sceneProvider: SceneProvider,
        mediaDao: MediaDao,
    ) : this({ sceneProvider }, mediaDao)

    private val activeProvider: SceneProvider
        get() = sceneProviderSupplier()

    override val stageId = "core:scene"
    override val stageType = StageType.BUILTIN
    override val displayName = "场景识别"
    override val dependencies: List<String>
        get() = if (activeProvider.requiresSemanticEmbedding) listOf(AnalysisStage.STAGE_SEMANTIC) else emptyList()
    override val fileConcurrency = 2
    override val reportsCommittedBatches: Boolean = true

    companion object {
        internal val SCENE_WRITE_BATCH_SIZE = minOf(32, MediaDao.ENHANCEMENT_WRITE_BATCH_SIZE)
    }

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
        val total = filePaths.size
        val labelCounts = mutableMapOf<String, Int>()
        val failedPaths = linkedSetOf<String>()
        var success = 0
        var failed = 0
        var databaseTransactions = 0
        var completedBeforeBatch = 0

        // 分小批（32 条，不超 MediaDao.ENHANCEMENT_WRITE_BATCH_SIZE）执行推理并落库：
        // 温控暂停或取消时已完成批次持久化生效并记录断点，未提交批次绝不误标 STATUS_DONE，续跑精准重试。
        for (pathsInBatch in filePaths.chunked(SCENE_WRITE_BATCH_SIZE)) {
            val batchOffset = completedBeforeBatch
            val results = if (provider is BatchSceneProvider) {
                EnhancementResourceGate.checkAutomaticPreemption()
                ThermalGuard.checkAndApplyBeforeWave()
                val existingFiles = ArrayList<File>(pathsInBatch.size)
                val existingAbsolutePathSet = HashSet<String>(pathsInBatch.size)
                for (path in pathsInBatch) {
                    val file = File(path)
                    if (file.exists()) {
                        existingFiles += file
                        existingAbsolutePathSet += file.absolutePath
                    }
                }
                val batchResults = if (existingFiles.isNotEmpty()) {
                    InferenceMetrics.measure(
                        operation = "pipeline:file:$stageId",
                        backend = InferenceMetrics.Backend.CPU_DEFAULT,
                    ) {
                        provider.classifyBatch(existingFiles)
                    }
                } else {
                    emptyMap()
                }
                var processed = 0
                pathsInBatch.map { path ->
                    val lookupKey = File(path).absolutePath
                    if (lookupKey !in existingAbsolutePathSet) {
                        processed++
                        enhancedCallback(batchOffset + processed, total, path, FileProcessingStatus.FAILED)
                        ParallelFileProcessor.FileResult<SceneProvider.SceneResult>(path, success = false)
                    } else {
                        val itemResult = batchResults[lookupKey] ?: batchResults[path]
                        val value = itemResult?.getOrNull()
                        if (itemResult != null && itemResult.isSuccess && value != null) {
                            processed++
                            enhancedCallback(batchOffset + processed, total, path, FileProcessingStatus.COMPLETED)
                            ParallelFileProcessor.FileResult(path, success = true, value = value)
                        } else {
                            processed++
                            enhancedCallback(batchOffset + processed, total, path, FileProcessingStatus.FAILED)
                            ParallelFileProcessor.FileResult(
                                path = path,
                                success = false,
                                error = itemResult?.exceptionOrNull(),
                            )
                        }
                    }
                }
            } else {
                ParallelFileProcessor.mapParallel(
                    pathsInBatch,
                    { processed, _, path, status ->
                        enhancedCallback(batchOffset + processed, total, path, status)
                    },
                    concurrency = com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
                        .effectiveStageConcurrency(stageId, fileConcurrency),
                    metricOperation = "pipeline:file:$stageId",
                ) { path ->
                    provider.classify(File(path))
                }
            }
            val updates = results.mapNotNull { result ->
                result.value?.takeIf { result.success }?.let { classified ->
                    MediaDao.SceneClassificationUpdate(
                        filePath = result.path,
                        sceneType = classified.topLabel.lowercase(),
                        mediaDomain = classified.mediaDomain?.lowercase(),
                        aiLabels = classified.aiLabels
                            .map { it.trim().lowercase() }
                            .filter { it.isNotEmpty() }
                            .distinct()
                            .takeIf { it.isNotEmpty() }
                            ?.joinToString(","),
                    )
                }
            }
            updates.chunked(MediaDao.ENHANCEMENT_WRITE_BATCH_SIZE).forEach { batch ->
                val committedBatchPaths = batch.map { it.filePath }
                mediaDao.setSceneClassifications(batch)
                mediaDao.syncFtsRowsFromMainTable(committedBatchPaths)
                databaseTransactions++
                onBatchCommitted(committedBatchPaths)
            }
            for (r in results) {
                if (r.success && r.value != null) {
                    success++
                    val top = r.value.topLabel.lowercase()
                    labelCounts[top] = (labelCounts[top] ?: 0) + 1
                } else {
                    failed++
                    failedPaths.add(r.path)
                    Log.w("SceneStage", "场景分类失败: ${r.path}", r.error)
                }
            }
            completedBeforeBatch += pathsInBatch.size
        }

        return StageResult(
            successCount = success,
            failedCount = failed,
            extra = labelCounts.mapValues { it.value.toString() } + mapOf(
                "providerId" to provider.providerId,
                "databaseTransactions" to databaseTransactions.toString(),
            ),
            failedPaths = failedPaths,
        )
    }
}
