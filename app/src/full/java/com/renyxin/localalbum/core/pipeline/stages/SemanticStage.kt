package com.renyxin.localalbum.core.pipeline.stages

import android.util.Log
import com.renyxin.localalbum.core.plugin.FeatureSchema
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.plugin.PluginJsonCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.EnhancedProgressCallback
import com.renyxin.localalbum.core.pipeline.FileProcessingStatus
import com.renyxin.localalbum.core.pipeline.ParallelFileProcessor
import com.renyxin.localalbum.core.pipeline.StageResult
import com.renyxin.localalbum.core.pipeline.StageType
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.FeatureStoreDao
import androidx.room.withTransaction
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.SemanticDao
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import java.io.File

/**
 * 语义嵌入阶段。
 *
 * 将图像语义向量按 SQ8 Int8 量化写入 [EmbeddingDao]（与存量 Float32 向量共享 `spaceId` 无缝混搜）。
 *
 * 若场景/OCR 已就绪则使用其结果补充 [SemanticEmbedProvider.ImageContext]；
 * 图像向量本身不依赖这些可选字段，因此允许与它们并行执行以支持扫描中搜索。
 */
class SemanticStage(
    private val embedProvider: SemanticEmbedProvider,
    private val mediaDao: MediaDao,
    private val embeddingDao: EmbeddingDao,
    @Suppress("UNUSED_PARAMETER")
    private val featureStoreDao: FeatureStoreDao? = null, // 保留构造兼容；已停止冗余双写
    private val semanticDao: SemanticDao? = null,
    private val database: com.renyxin.localalbum.data.db.AppDatabase? = null,
) : AnalysisStage {

    override val stageId = "core:semantic"
    override val stageType = StageType.BUILTIN
    override val displayName = "语义索引"
    // scene/OCR 仅是可选增强上下文，不能让语义索引等到两个全量阶段结束，
    // 否则大相册在扫描绝大部分时间里始终没有可搜索向量。
    override val dependencies = emptyList<String>()

    companion object {
        /** 模型版本号，Provider 升级后递增触发增量重建。
         *  v2: 默认 Provider 切换为 CLIP-ViT-bigG（1280 维），与概念向量（32 维）不兼容，需全量重建。
         *  v3: 默认 Provider 切换为 EVA02-CLIP-L-14（768 维），与 bigG（1280 维）不兼容，需全量重建。 */
        const val MODEL_VERSION = 3
        /** 每批完成后立即落库，使语义搜索可在扫描尚未结束时查询已分析照片。 */
        private const val INDEX_WRITE_BATCH_SIZE = 32
    }

    // EVA02 视觉模型固定单 session，外层并发大于 1 只会增加解码和等待开销。
    override val fileConcurrency = 1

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
        val total = filePaths.size
        val embeddings = mutableListOf<MediaEmbedding>()
        val space = SemanticVectorSpace.from(embedProvider)
        var success = 0
        var failed = 0

        try {
            var completedBeforeBatch = 0
            for (pathsInBatch in filePaths.chunked(INDEX_WRITE_BATCH_SIZE)) {
                val batchOffset = completedBeforeBatch
                val results = ParallelFileProcessor.mapParallel(
                    pathsInBatch,
                    { processed, _, path, status ->
                        // ParallelFileProcessor 的计数在每个批次内从零开始；转换为整个语义阶段的
                        // 累计进度，避免 UI 在批次切换时回退或停留在首批进度。
                        enhancedCallback(batchOffset + processed, total, path, status)
                    },
                    concurrency = com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
                        .effectiveStageConcurrency(stageId, fileConcurrency),
                ) { path ->
                    val entity = mediaDao.getByFilePathLight(path)
                    val context = SemanticEmbedProvider.ImageContext(
                        sceneType = entity?.sceneType,
                        ocrText = entity?.ocrText,
                        qualityScore = entity?.qualityScore ?: 0f,
                    )
                    val vec = embedProvider.embedImage(File(path), context)
                    require(vec != null && vec.any { it != 0f }) { "semantic_empty_vector" }
                    MediaEmbedding(
                        filePath = path,
                        // 写入自描述 SQ8 Int8 量化 BLOB（512d 仅 524B，较 FP32 缩减约 4×，余弦误差 <0.002）；
                        // spaceId 保持兼容既有空间以便与存量 Float32 向量无缝混搜，行级 codecId 显式标记为 sq8-v1。
                        embedding = "",
                        embeddingBlob = EmbeddingCodec.encodeQuantized(vec),
                        modelVersion = embedProvider.modelVersion,
                        generatedAtMs = System.currentTimeMillis(),
                        source = embedProvider.providerId.split(":").firstOrNull() ?: "plugin",
                        providerId = space.providerId,
                        modelId = space.modelId,
                        dimension = space.dimension,
                        spaceId = space.spaceId,
                        generation = 1,
                        codecId = EmbeddingCodec.CODEC_ID_SQ8,
                        formatVersion = space.formatVersion,
                    )
                }
                val batchEmbeddings = results.mapNotNull { result ->
                    if (!result.success) Log.w("SemanticStage", "语义嵌入失败: ${result.path}", result.error)
                    result.value
                }
                success += batchEmbeddings.size
                failed += results.count { !it.success }
                if (batchEmbeddings.isNotEmpty()) {
                    // 批内原子替换（删旧+插新同事务），取代整窗预删：批次间中断时已完成
                    // 批次保持可搜，未处理批次保留旧向量而不是被清空（审计 F-P2-4）。
                    if (database != null) {
                        database.withTransaction {
                            embeddingDao.deleteByFilePaths(pathsInBatch)
                            embeddingDao.insertEmbeddings(batchEmbeddings)
                        }
                    } else {
                        embeddingDao.deleteByFilePaths(pathsInBatch)
                        embeddingDao.insertEmbeddings(batchEmbeddings)
                    }
                    com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate(space.spaceId)
                    embeddings.addAll(batchEmbeddings)
                }
                completedBeforeBatch += pathsInBatch.size
            }
            if (success > 0 && semanticDao != null) {
                val now = System.currentTimeMillis()
                semanticDao.upsertIndexMeta(
                    com.renyxin.localalbum.data.db.entity.SemanticIndexMetaEntity(
                        spaceId = space.spaceId,
                        providerId = space.providerId,
                        modelId = space.modelId,
                        modelVersion = space.modelVersion,
                        dimension = space.dimension,
                        codecId = space.codecId,
                        formatVersion = space.formatVersion,
                        activeGeneration = 1,
                        isActive = true,
                        status = com.renyxin.localalbum.data.db.entity.SemanticIndexMetaEntity.STATUS_READY,
                        vectorCount = embeddingDao.getCountInSpace(space.spaceId).toLong(),
                        indexedCount = embeddingDao.getCountInSpace(space.spaceId).toLong(),
                        deletedCount = 0,
                        indexKind = com.renyxin.localalbum.data.db.entity.SemanticIndexMetaEntity.INDEX_EXACT,
                        builtAt = now,
                        updatedAt = now,
                    ),
                )
                semanticDao.activate(space.spaceId, now)
            }
        } catch (pause: com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException) {
            throw pause
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("SemanticStage", "语义嵌入阶段失败", e)
            return StageResult(successCount = 0, failedCount = total, failedPaths = filePaths.toSet())
        }

        val failedPaths = filePaths.filterTo(linkedSetOf()) { path ->
            embeddings.none { it.filePath == path }
        }
        return StageResult(
            successCount = success,
            failedCount = failedPaths.size,
            extra = mapOf("providerId" to embedProvider.providerId),
            failedPaths = failedPaths,
        )
    }
}
