package com.renyxin.localalbum.data.worker

import android.content.Context
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.renyxin.localalbum.LocalAlbumApplication
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.analysis.FacePrototypePolicy
import com.renyxin.localalbum.core.analysis.IncrementalFaceClusterAssigner
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterPrototypeEntity
import com.renyxin.localalbum.data.db.entity.MaintenanceRunEntity
import com.renyxin.localalbum.edition.EditionConfiguration

/**
 * 唯一、可恢复的人物原型维护任务。
 *
 * 本任务不是精确全局 DBSCAN：它按 faceId keyset 分批读取已有非 pending clusterId，并在各稳定
 * clusterId 内用最多三个在线代表压缩样本。内存上界为一个 128-face 批次和单簇三个原型；优点是
 * 可恢复且不会常驻全库向量，差别是它不会利用跨批密度可达性合并/拆分人物，也不会改写现有
 * faces.clusterId 或 media_items.faceClusterId。后续如需重聚类，应另行实现有界候选归并，不得复用
 * 常规“强制重分析”入口。
 */
class FaceClusterMaintenanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? LocalAlbumApplication ?: return Result.failure()
        if (!EditionConfiguration.features.allowFaceClusterMaintenance) return Result.success()
        val db = app.container.database
        val workStartedAtNs = System.nanoTime()
        var batches = 0
        var unclusteredCursor = inputData.getLong(KEY_UNCLUSTERED_CURSOR, 0L)
        var unclusteredDone = false

        while (batches < MAX_BATCHES_PER_WORK &&
            !isStopped &&
            (batches == 0 || (System.nanoTime() - workStartedAtNs) < MAX_WORK_WALL_NS)
        ) {
            if (
                app.container.albumRepository.isCoreScanActive() ||
                EnhancementResourceGate.isAutomaticWorkBlocked ||
                app.container.remoteCachePrewarmer.state.value.isPrewarming
            ) {
                scheduleDeferred(applicationContext, PREEMPTION_DEFER_SECONDS, unclusteredCursor)
                return Result.success()
            }
            if (!unclusteredDone) {
                val assignOutcome = EnhancementResourceGate.tryWithAutomaticEnhancement {
                    assignUnclusteredBatch(app, db, unclusteredCursor)
                }
                if (assignOutcome == null) {
                    scheduleDeferred(applicationContext, PREEMPTION_DEFER_SECONDS, unclusteredCursor)
                    return Result.success()
                }
                if (assignOutcome.hasMore) {
                    unclusteredCursor = assignOutcome.nextCursor
                    batches++
                    kotlinx.coroutines.delay(BATCH_YIELD_MS)
                    continue
                }
                unclusteredDone = true
            }
            val outcome = EnhancementResourceGate.tryWithAutomaticEnhancement {
                runBatch(app, db)
            }
            if (outcome == null) {
                scheduleDeferred(applicationContext, PREEMPTION_DEFER_SECONDS, unclusteredCursor)
                return Result.success()
            }
            when (outcome) {
                BatchResult.DONE -> return Result.success()
                BatchResult.CONTINUE -> {
                    batches++
                    kotlinx.coroutines.delay(BATCH_YIELD_MS)
                }
                BatchResult.RETRY -> return Result.retry()
            }
        }
        if (!isStopped) {
            appendSuccessor(applicationContext, unclusteredCursor)
        }
        return Result.success()
    }

    private data class UnclusteredBatchOutcome(
        val nextCursor: Long,
        val hasMore: Boolean,
    )

    private suspend fun assignUnclusteredBatch(
        app: LocalAlbumApplication,
        db: AppDatabase,
        afterFaceId: Long,
    ): UnclusteredBatchOutcome {
        val faceDao = db.faceDao()
        var cursor = afterFaceId
        var hasMore = false
        val collected = ArrayList<com.renyxin.localalbum.data.db.entity.FaceEntity>(BATCH_SIZE * UNCLUSTERED_PAGES_PER_SCAN)
        for (pageIdx in 0 until UNCLUSTERED_PAGES_PER_SCAN) {
            val page = faceDao.getUnclusteredOnlineAfter(cursor, BATCH_SIZE)
            if (page.isEmpty()) {
                hasMore = false
                break
            }
            collected.addAll(page)
            cursor = page.last().faceId
            if (page.size < BATCH_SIZE) {
                hasMore = false
                break
            }
            hasMore = true
        }
        if (collected.isEmpty()) {
            return UnclusteredBatchOutcome(nextCursor = afterFaceId, hasMore = false)
        }
        val groupedByScope = LinkedHashMap<Pair<String, String>, MutableList<com.renyxin.localalbum.data.db.entity.FaceEntity>>()
        for (face in collected) {
            val vector = runCatching { codec.parseEmbedding(face.embedding) }.getOrNull()
            if (vector == null || !FacePrototypePolicy.isValidEmbedding(vector)) continue
            val scope = resolveScopeForFace(app, face.filePath, vector.size)
            groupedByScope.getOrPut(scope) { mutableListOf() }.add(face)
        }
        groupedByScope.forEach { (scope, scopedFaces) ->
            IncrementalFaceClusterAssigner(
                mediaDao = db.mediaDao(),
                faceDao = faceDao,
                faceClusterDao = db.faceClusterDao(),
                providerScope = scope.first,
                modelScope = scope.second,
                faceClusterer = codec,
                database = db,
            ).assignFaces(scopedFaces)
        }
        return UnclusteredBatchOutcome(
            nextCursor = cursor,
            hasMore = hasMore,
        )
    }

    private suspend fun runBatch(
        app: LocalAlbumApplication,
        db: AppDatabase,
    ): BatchResult {
        val dao = db.faceClusterDao()
        val faceDao = db.faceDao()
        val run = runCatching { dao.resumableRun() ?: createRun(db) }
            .getOrElse { return BatchResult.RETRY }
        val generation = run.generation
        return try {
            if (run.status == MaintenanceRunEntity.STATUS_FINALIZING) {
                return if (dao.publish(generation)) BatchResult.DONE else BatchResult.RETRY
            }
            val cursor = run.cursorPath?.toLongOrNull() ?: 0L
            val faces = faceDao.getClusteredAfter(cursor, BATCH_SIZE)
            if (faces.isEmpty()) {
                dao.markFinalizing(generation, System.currentTimeMillis())
                return if (dao.publish(generation)) BatchResult.DONE else BatchResult.RETRY
            }
            var eligible = 0
            var failed = 0
            db.withTransaction {
                faces.forEach { face ->
                    val clusterId = face.clusterId
                    val sample = runCatching { codec.parseEmbedding(face.embedding) }.getOrNull()
                    if (clusterId == null || sample == null || !FacePrototypePolicy.isValidEmbedding(sample)) {
                        failed++
                        return@forEach
                    }
                    val scope = resolveScopeForFace(app, face.filePath, sample.size)
                    val entities = dao.prototypesForCluster(
                        generation,
                        clusterId,
                        FacePrototypePolicy.MAX_PROTOTYPES_PER_CLUSTER,
                    )
                    val current = entities.mapNotNull { entity ->
                        runCatching {
                            FacePrototypePolicy.Prototype(
                                entity.prototypeIndex,
                                codec.parseEmbedding(entity.embedding),
                                entity.sampleCount,
                            )
                        }.getOrNull()
                    }
                    val update = FacePrototypePolicy.update(sample, current)
                    update.updatedIndex?.let { changed ->
                        val prototype = requireNotNull(
                            update.prototypes.firstOrNull { it.index == changed },
                        )
                        dao.upsertPrototype(
                            FaceClusterPrototypeEntity(
                                generation = generation,
                                clusterId = clusterId,
                                prototypeIndex = prototype.index,
                                embedding = codec.serializeEmbedding(prototype.embedding),
                                sampleCount = prototype.sampleCount,
                                providerScope = scope.first,
                                modelScope = scope.second,
                            ),
                        )
                    }
                    val oldMeta = dao.getMeta(generation, clusterId)
                    if (oldMeta == null) {
                        dao.upsertMeta(
                            FaceClusterMetaEntity(
                                generation = generation,
                                clusterId = clusterId,
                                personName = dao.latestPersonName(clusterId) ?: face.personName,
                                status = dao.latestStatus(clusterId) ?: FaceClusterMetaEntity.STATUS_ACTIVE,
                                providerScope = scope.first,
                                modelScope = scope.second,
                            ),
                        )
                    }
                    eligible++
                }
                val next = faces.last().faceId
                check(
                    dao.advanceCursor(
                        generation = generation,
                        cursorFaceId = next.toString(),
                        scanned = faces.size,
                        eligible = eligible,
                        failed = failed,
                        now = System.currentTimeMillis(),
                    ) == 1,
                ) { "人物原型维护状态已改变" }
            }
            BatchResult.CONTINUE
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            dao.markFailed(
                generation,
                error.message?.take(240) ?: error.javaClass.simpleName,
                System.currentTimeMillis(),
            )
            BatchResult.RETRY
        }
    }

    private enum class BatchResult {
        DONE,
        CONTINUE,
        RETRY,
    }

    private suspend fun createRun(db: AppDatabase): MaintenanceRunEntity = db.withTransaction {
        val dao = db.faceClusterDao()
        dao.resumableRun() ?: MaintenanceRunEntity(
            taskType = MaintenanceRunEntity.TASK_FACE_PROTOTYPES,
            generation = dao.maxGeneration(MaintenanceRunEntity.TASK_FACE_PROTOTYPES) + 1,
        ).also { dao.insertRun(it) }
    }

    private fun resolveScopeForFace(
        app: LocalAlbumApplication,
        filePath: String,
        embeddingDim: Int,
    ): Pair<String, String> {
        if (MediaLocator.isExternalPath(filePath)) {
            return PORTABLE_PROVIDER_SCOPE to "dim:$embeddingDim"
        }
        val provider = app.container.capabilityRegistry.getActiveProvider<FaceProvider>("face")
        return if (provider == null) {
            BUILTIN_PROVIDER_SCOPE to BUILTIN_MODEL_SCOPE
        } else {
            provider.providerId to "dim:$embeddingDim"
        }
    }

    companion object {
        /** 无插件 Provider 生效时，内置人脸检测器使用的 providerScope 标识。 */
        internal const val BUILTIN_PROVIDER_SCOPE = "builtin:face-detector"

        /** 无插件 Provider 生效时，内置人脸嵌入模型使用的 modelScope 标识。 */
        internal const val BUILTIN_MODEL_SCOPE = "builtin:face-embedding-v1"

        /** 外置便携卷 / PC 伴侣导入的人脸向量所使用的独立作用域前缀，按嵌入维度隔离，避免与本机模型混用。 */
        internal const val PORTABLE_PROVIDER_SCOPE = "portable:face"

        internal const val BATCH_SIZE = 128
        internal const val UNCLUSTERED_PAGES_PER_SCAN = 1
        internal const val MAX_BATCHES_PER_WORK = 4
        private const val MAX_WORK_WALL_NS = 3_000_000_000L
        private const val BATCH_YIELD_MS = 150L
        private const val SUCCESSOR_DELAY_SECONDS = 15L
        private const val PREEMPTION_DEFER_SECONDS = 30L
        private const val WORK_NAME = "face_cluster_prototype_maintenance"
        private const val KEY_UNCLUSTERED_CURSOR = "unclustered_cursor"
        private val codec = FaceClusterer()

        fun enqueue(context: Context) {
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<FaceClusterMaintenanceWorker>().build(),
            )
        }

        internal fun appendSuccessor(context: Context, unclusteredCursor: Long = 0L) {
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<FaceClusterMaintenanceWorker>()
                    .setInitialDelay(SUCCESSOR_DELAY_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                    .setInputData(workDataOf(KEY_UNCLUSTERED_CURSOR to unclusteredCursor))
                    .build(),
            )
        }

        internal fun scheduleDeferred(
            context: Context,
            delaySeconds: Long,
            unclusteredCursor: Long = 0L,
        ) {
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<FaceClusterMaintenanceWorker>()
                    .setInitialDelay(delaySeconds, java.util.concurrent.TimeUnit.SECONDS)
                    .setInputData(workDataOf(KEY_UNCLUSTERED_CURSOR to unclusteredCursor))
                    .build(),
            )
        }
    }
}
