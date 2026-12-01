package com.renyxin.localalbum.core.pipeline.stages

import android.util.Log
import com.renyxin.localalbum.core.plugin.capability.QualityProvider
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.EnhancedProgressCallback
import com.renyxin.localalbum.core.pipeline.FileProcessingStatus
import com.renyxin.localalbum.core.pipeline.ParallelFileProcessor
import com.renyxin.localalbum.core.pipeline.StageResult
import com.renyxin.localalbum.core.pipeline.StageType
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.QualityScoreUpdate
import java.io.File

/**
 * 质量评分阶段（Phase 2 重构）。
 *
 * 通过注入 [QualityProvider] 替代硬编码的 [com.renyxin.localalbum.core.analysis.QualityAnalyzer]，
 * 使该阶段可切换不同的质量评估模型（启发式 / NIMA 等）。
 * 结果写入 [MediaDao]。
 */
class QualityStage(
    private val qualityProviderSupplier: () -> QualityProvider,
    private val mediaDao: MediaDao,
) : AnalysisStage {

    constructor(
        qualityProvider: QualityProvider,
        mediaDao: MediaDao,
    ) : this({ qualityProvider }, mediaDao)

    private val activeProvider: QualityProvider
        get() = qualityProviderSupplier()

    override val stageId = "core:quality"
    override val stageType = StageType.BUILTIN
    override val displayName = "质量评分"
    override val dependencies = emptyList<String>()
    override val fileConcurrency = 4
    override val reportsCommittedBatches: Boolean = true

    companion object {
        internal val QUALITY_WRITE_BATCH_SIZE = minOf(32, MediaDao.ENHANCEMENT_WRITE_BATCH_SIZE)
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
        val failedPaths = linkedSetOf<String>()
        var success = 0
        var failed = 0
        var databaseTransactions = 0
        var completedBeforeBatch = 0

        // 启发式阶段分小批（32 条，不超 MediaDao.ENHANCEMENT_WRITE_BATCH_SIZE）并发推理并批量提交，
        // 避免逐图 autocommit 且保证温控暂停后断点精准。
        for (pathsInBatch in filePaths.chunked(QUALITY_WRITE_BATCH_SIZE)) {
            val batchOffset = completedBeforeBatch
            val results = ParallelFileProcessor.mapParallel(
                pathsInBatch,
                { processed, _, path, status ->
                    enhancedCallback(batchOffset + processed, total, path, status)
                },
                concurrency = com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
                    .effectiveStageConcurrency(stageId, fileConcurrency),
                metricOperation = "pipeline:file:$stageId",
            ) { path ->
                provider.assess(File(path)).overall
            }
            val updates = results.mapNotNull { result ->
                result.value?.takeIf { result.success }?.let { score ->
                    QualityScoreUpdate(result.path, score)
                }
            }
            updates.chunked(MediaDao.ENHANCEMENT_WRITE_BATCH_SIZE).forEach { batch ->
                mediaDao.setQualityScores(batch)
                databaseTransactions++
                onBatchCommitted(batch.map { it.filePath })
            }
            for (r in results) {
                if (r.success && r.value != null) {
                    success++
                } else {
                    failed++
                    failedPaths.add(r.path)
                    Log.w("QualityStage", "质量分析失败: ${r.path}", r.error)
                }
            }
            completedBeforeBatch += pathsInBatch.size
        }

        return StageResult(
            successCount = success,
            failedCount = failed,
            extra = mapOf(
                "providerId" to provider.providerId,
                "databaseTransactions" to databaseTransactions.toString(),
                // Provider API currently owns decoding; no shared decoded-media input exists yet.
                "bitmapDecodeReused" to "false",
            ),
            failedPaths = failedPaths,
        )
    }
}
