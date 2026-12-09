package com.renyxin.localalbum.core.pipeline.stages

import android.os.PowerManager
import android.util.Log
import com.renyxin.localalbum.core.concurrent.AutomaticWorkPreemptedException
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import com.renyxin.localalbum.core.concurrent.InferenceDispatchers
import com.renyxin.localalbum.core.concurrent.InferenceMetrics
import com.renyxin.localalbum.core.concurrent.ThermalGuard
import com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException
import com.renyxin.localalbum.core.plugin.FeatureSchema
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.plugin.PluginJsonCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.plugin.capability.PipelinedSemanticEmbedProvider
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
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private val embedProviderSupplier: () -> SemanticEmbedProvider,
    private val mediaDao: MediaDao,
    private val embeddingDao: EmbeddingDao,
    @Suppress("UNUSED_PARAMETER")
    private val featureStoreDao: FeatureStoreDao? = null, // 保留构造兼容；已停止冗余双写
    private val semanticDao: SemanticDao? = null,
    private val database: com.renyxin.localalbum.data.db.AppDatabase? = null,
) : AnalysisStage {

    constructor(
        embedProvider: SemanticEmbedProvider,
        mediaDao: MediaDao,
        embeddingDao: EmbeddingDao,
        featureStoreDao: FeatureStoreDao? = null,
        semanticDao: SemanticDao? = null,
        database: com.renyxin.localalbum.data.db.AppDatabase? = null,
    ) : this(
        embedProviderSupplier = { embedProvider },
        mediaDao = mediaDao,
        embeddingDao = embeddingDao,
        featureStoreDao = featureStoreDao,
        semanticDao = semanticDao,
        database = database,
    )

    override val stageId = "core:semantic"
    override val stageType = StageType.BUILTIN
    override val displayName = "语义索引"
    override val modelVersion: Int = MODEL_VERSION
    // scene/OCR 仅是可选增强上下文，不能让语义索引等到两个全量阶段结束，
    // 否则大相册在扫描绝大部分时间里始终没有可搜索向量。
    override val dependencies = emptyList<String>()

    companion object {
        /** 模型版本号，Provider 升级后递增触发增量重建。
         *  v2: 默认 Provider 切换为 CLIP-ViT-bigG（1280 维），与概念向量（32 维）不兼容，需全量重建。
         *  v3: 默认 Provider 切换为 EVA02-CLIP-L-14（768 维），与 bigG（1280 维）不兼容，需全量重建。 */
        const val MODEL_VERSION = 3
        /** 每批完成后立即落库，使语义搜索可在扫描尚未结束时查询已分析照片。 */
        internal const val INDEX_WRITE_BATCH_SIZE = 32
        /** 预解码流水线缓冲上限（2 槽 FloatBuffer 合计约 2.7 MB），在单飞推理期间并行隐藏 I/O 与解码耗时。 */
        internal const val PIPELINE_PREFETCH_CAPACITY = 2
    }

    private data class PreparedSemanticItem(
        val path: String,
        val file: File,
        val context: SemanticEmbedProvider.ImageContext? = null,
        val prepared: Any? = null,
        val prepareError: Throwable? = null,
        val missing: Boolean = false,
    )

    // EVA02 视觉模型固定单 session，外层并发大于 1 只会增加解码和等待开销。
    override val fileConcurrency = 1
    override val reportsCommittedBatches: Boolean = true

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
        val embedProvider = embedProviderSupplier()
        val total = filePaths.size
        val failedInferencePaths = linkedSetOf<String>()
        val space = SemanticVectorSpace.from(embedProvider)
        var success = 0
        var failed = 0
        var committedAnyBatch = false

        try {
            var completedBeforeBatch = 0
            for (pathsInBatch in filePaths.chunked(INDEX_WRITE_BATCH_SIZE)) {
                val batchOffset = completedBeforeBatch
                // 单次批查替代每图一次 SQLite 查询（32 次查询 → 1 次）；兼容未打桩 mock 返回 null
                @Suppress("USELESS_CAST")
                val entitiesByPath = (mediaDao.getByFilePathsLight(pathsInBatch) as List<MediaEntity>?)
                    .orEmpty()
                    .associateBy { it.filePath }
                val effectiveConcurrency = com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
                    .effectiveStageConcurrency(stageId, fileConcurrency)
                val results = if (
                    embedProvider is PipelinedSemanticEmbedProvider &&
                    effectiveConcurrency == 1 &&
                    pathsInBatch.size > 1
                ) {
                    executePipelinedBatch(
                        embedProvider = embedProvider,
                        space = space,
                        pathsInBatch = pathsInBatch,
                        entitiesByPath = entitiesByPath,
                        batchOffset = batchOffset,
                        total = total,
                        enhancedCallback = enhancedCallback,
                    )
                } else {
                    ParallelFileProcessor.mapParallel(
                        pathsInBatch,
                        { processed, _, path, status ->
                            // ParallelFileProcessor 的计数在每个批次内从零开始；转换为整个语义阶段的
                            // 累计进度，避免 UI 在批次切换时回退或停留在首批进度。
                            enhancedCallback(batchOffset + processed, total, path, status)
                        },
                        concurrency = effectiveConcurrency,
                        metricOperation = "pipeline:file:$stageId",
                    ) { path ->
                        val entity = entitiesByPath[path]
                        val context = SemanticEmbedProvider.ImageContext(
                            sceneType = entity?.sceneType,
                            ocrText = entity?.ocrText,
                            qualityScore = entity?.qualityScore ?: 0f,
                        )
                        val vec = embedProvider.embedImage(File(path), context)
                        buildMediaEmbedding(path, vec, embedProvider, space)
                    }
                }
                val batchEmbeddings = results.mapNotNull { result ->
                    if (!result.success) {
                        Log.w("SemanticStage", "语义嵌入失败: ${result.path}", result.error)
                        failedInferencePaths.add(result.path)
                    }
                    result.value
                }
                failed += results.count { !it.success }
                if (batchEmbeddings.isNotEmpty()) {
                    // 仅删除本批成功路径的旧向量（绝不删除本批失败路径的已有向量）；
                    // 事务内校验 media_items 存活且未进回收站，防止并发删除产生孤儿向量复活。
                    val succeededPaths = batchEmbeddings.map { it.filePath }
                    val committedPaths = if (database != null) {
                        database.withTransaction {
                            val livePaths = mediaDao.getByFilePathsLight(succeededPaths)
                                .asSequence()
                                .filter { !it.isTrashed }
                                .map { it.filePath }
                                .toHashSet()
                            embeddingDao.deleteByFilePathsInSpace(succeededPaths, space.spaceId)
                            val liveEmbeddings = batchEmbeddings.filter { it.filePath in livePaths }
                            if (liveEmbeddings.isNotEmpty()) {
                                embeddingDao.insertEmbeddings(liveEmbeddings)
                            }
                            liveEmbeddings.map { it.filePath }
                        }
                    } else {
                        embeddingDao.deleteByFilePathsInSpace(succeededPaths, space.spaceId)
                        embeddingDao.insertEmbeddings(batchEmbeddings)
                        succeededPaths
                    }
                    com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate(space.spaceId)
                    if (committedPaths.isNotEmpty()) {
                        committedAnyBatch = true
                        success += committedPaths.size
                        onBatchCommitted(committedPaths)
                    }
                }
                completedBeforeBatch += pathsInBatch.size
            }
        } catch (pause: com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException) {
            throw pause
        } catch (preempted: com.renyxin.localalbum.core.concurrent.AutomaticWorkPreemptedException) {
            throw preempted
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("SemanticStage", "语义嵌入阶段失败", e)
            return StageResult(successCount = 0, failedCount = total, failedPaths = filePaths.toSet())
        } finally {
            // 只要已有任意批次落库（即便后续因温控暂停或取消中断），都立即激活索引元数据，
            // 让已提交批次在扫描中断期间也能立刻用于语义检索。
            val dao = semanticDao
            if (committedAnyBatch && dao != null) {
                runCatching {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        val now = System.currentTimeMillis()
                        val count = embeddingDao.getCountInSpace(space.spaceId).toLong()
                        dao.upsertIndexMeta(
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
                                vectorCount = count,
                                indexedCount = count,
                                deletedCount = 0,
                                indexKind = com.renyxin.localalbum.data.db.entity.SemanticIndexMetaEntity.INDEX_EXACT,
                                builtAt = now,
                                updatedAt = now,
                            ),
                        )
                        dao.activate(space.spaceId, now)
                    }
                }.onFailure { err ->
                    Log.w("SemanticStage", "激活语义索引元数据失败: ${space.spaceId}", err)
                }
            }
        }

        return StageResult(
            successCount = success,
            failedCount = failedInferencePaths.size,
            extra = mapOf("providerId" to embedProvider.providerId),
            failedPaths = failedInferencePaths,
        )
    }

    private fun buildMediaEmbedding(
        path: String,
        vec: FloatArray?,
        embedProvider: SemanticEmbedProvider,
        space: SemanticVectorSpace,
    ): MediaEmbedding {
        require(vec != null && vec.any { it != 0f }) { "semantic_empty_vector" }
        return MediaEmbedding(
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

    private suspend fun executePipelinedBatch(
        embedProvider: PipelinedSemanticEmbedProvider,
        space: SemanticVectorSpace,
        pathsInBatch: List<String>,
        entitiesByPath: Map<String, MediaEntity>,
        batchOffset: Int,
        total: Int,
        enhancedCallback: EnhancedProgressCallback,
    ): List<ParallelFileProcessor.FileResult<MediaEmbedding>> = coroutineScope {
        EnhancementResourceGate.checkAutomaticPreemption()
        if (ThermalGuard.currentStatus() >= PowerManager.THERMAL_STATUS_SEVERE) {
            ThermalGuard.checkAndApplyBeforeWave()
        }
        val channel = Channel<PreparedSemanticItem>(capacity = PIPELINE_PREFETCH_CAPACITY)
        val producer = launch(Dispatchers.IO) {
            try {
                for (path in pathsInBatch) {
                    EnhancementResourceGate.checkAutomaticPreemption()
                    val file = File(path)
                    if (!file.exists()) {
                        channel.send(PreparedSemanticItem(path = path, file = file, missing = true))
                        continue
                    }
                    val entity = entitiesByPath[path]
                    val imgContext = SemanticEmbedProvider.ImageContext(
                        sceneType = entity?.sceneType,
                        ocrText = entity?.ocrText,
                        qualityScore = entity?.qualityScore ?: 0f,
                    )
                    val preparedResult = try {
                        Result.success(embedProvider.prepareImageInput(file, imgContext))
                    } catch (e: Throwable) {
                        if (
                            e is CancellationException ||
                            e is ThermalThrottlePauseException ||
                            e is AutomaticWorkPreemptedException
                        ) {
                            throw e
                        }
                        Result.failure(e)
                    }
                    channel.send(
                        PreparedSemanticItem(
                            path = path,
                            file = file,
                            context = imgContext,
                            prepared = preparedResult.getOrNull(),
                            prepareError = preparedResult.exceptionOrNull(),
                        ),
                    )
                }
            } finally {
                channel.close()
            }
        }
        val results = ArrayList<ParallelFileProcessor.FileResult<MediaEmbedding>>(pathsInBatch.size)
        var processed = 0
        try {
            for (item in channel) {
                EnhancementResourceGate.checkAutomaticPreemption()
                ThermalGuard.checkAndApplyBeforeWave()
                if (item.missing) {
                    processed++
                    enhancedCallback(batchOffset + processed, total, item.path, FileProcessingStatus.FAILED)
                    results.add(ParallelFileProcessor.FileResult(item.path, success = false))
                    continue
                }
                enhancedCallback(batchOffset + processed, total, item.path, FileProcessingStatus.PROCESSING)
                val result = try {
                    val embedding = withContext(InferenceDispatchers.cpuBound) {
                        InferenceMetrics.measure(
                            operation = "pipeline:file:$stageId",
                            backend = InferenceMetrics.Backend.CPU_DEFAULT,
                        ) {
                            item.prepareError?.let { throw it }
                            val prepared = item.prepared ?: throw IllegalStateException("semantic_empty_vector")
                            val vec = embedProvider.embedPreparedInput(prepared, item.file, item.context)
                            buildMediaEmbedding(item.path, vec, embedProvider, space)
                        }
                    }
                    processed++
                    enhancedCallback(batchOffset + processed, total, item.path, FileProcessingStatus.COMPLETED)
                    ParallelFileProcessor.FileResult(item.path, success = true, value = embedding)
                } catch (e: Throwable) {
                    if (
                        e is CancellationException ||
                        e is ThermalThrottlePauseException ||
                        e is AutomaticWorkPreemptedException
                    ) {
                        throw e
                    }
                    processed++
                    enhancedCallback(batchOffset + processed, total, item.path, FileProcessingStatus.FAILED)
                    ParallelFileProcessor.FileResult(item.path, success = false, error = e)
                }
                results.add(result)
            }
            producer.join()
        } finally {
            producer.cancel()
            channel.close()
        }
        results
    }
}
