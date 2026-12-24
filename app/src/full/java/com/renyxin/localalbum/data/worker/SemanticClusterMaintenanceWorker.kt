package com.renyxin.localalbum.data.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.renyxin.localalbum.LocalAlbumApplication
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.SemanticClusterGenerationEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterMemberEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.SemanticIndexMetaEntity
import com.renyxin.localalbum.edition.EditionConfiguration
import java.util.PriorityQueue

/**
 * 当前 active space 的唯一主题簇维护任务。使用稳定 bottom-k 有界样本，生成 centroid 与每簇
 * Top-N 路径后在单个 Room 事务中发布 generation。前台只读已发布结果。
 */
class SemanticClusterMaintenanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? LocalAlbumApplication ?: return Result.failure()
        if (!EditionConfiguration.features.enableSemanticSearch) return Result.success()
        val db = app.container.database
        val semanticDao = db.semanticDao()
        val embeddingDao = db.embeddingDao()
        val reservoir = PriorityQueue<Sample>(
            compareByDescending<Sample> { it.priority }
                .thenByDescending { it.row.filePath },
        )
        var snapshot: Snapshot? = null
        var cursor: String? = null

        while (!isStopped) {
            if (
                app.container.albumRepository.isCoreScanActive() ||
                EnhancementResourceGate.isAutomaticWorkBlocked
            ) {
                return Result.retry()
            }
            val pageResult = EnhancementResourceGate.tryWithAutomaticEnhancement {
                val activeIndex = semanticDao.getActiveIndexMeta()
                    ?: return@tryWithAutomaticEnhancement PageResult.NoIndex
                val currentSnapshot = snapshot ?: Snapshot(
                    index = activeIndex,
                    exclusiveEpoch = EnhancementResourceGate.currentExclusiveEpoch,
                ).also { snapshot = it }
                if (
                    currentSnapshot.exclusiveEpoch != EnhancementResourceGate.currentExclusiveEpoch ||
                    currentSnapshot.index != activeIndex
                ) {
                    return@tryWithAutomaticEnhancement PageResult.Stale
                }
                val page = embeddingDao.getPagedAfterInSpace(
                    activeIndex.spaceId,
                    cursor,
                    PAGE_SIZE,
                )
                page.forEach { row -> retainSample(reservoir, row) }
                cursor = page.lastOrNull()?.filePath
                if (page.size < PAGE_SIZE) PageResult.Complete else PageResult.Continue
            } ?: return Result.retry()

            when (pageResult) {
                PageResult.NoIndex -> return Result.success()
                PageResult.Stale -> return Result.retry()
                PageResult.Continue -> continue
                PageResult.Complete -> break
            }
        }
        if (isStopped) return Result.retry()
        val stableSnapshot = snapshot ?: return Result.success()
        val published = EnhancementResourceGate.tryWithAutomaticEnhancement {
            val activeIndex = semanticDao.getActiveIndexMeta()
            if (
                stableSnapshot.exclusiveEpoch != EnhancementResourceGate.currentExclusiveEpoch ||
                stableSnapshot.index != activeIndex
            ) {
                return@tryWithAutomaticEnhancement false
            }
            buildAndPublish(app, stableSnapshot.index, reservoir.toList(), db)
        } ?: return Result.retry()
        return if (published) Result.success() else Result.retry()
    }

    private fun retainSample(
        reservoir: PriorityQueue<Sample>,
        row: MediaEmbedding,
    ) {
        val sample = Sample(stablePriority(row.filePath), row)
        val largestSample = reservoir.peek()
        if (reservoir.size < SAMPLE_LIMIT) {
            reservoir += sample
        } else if (
            largestSample != null &&
            compareValuesBy(
                sample,
                largestSample,
                Sample::priority,
                { it.row.filePath },
            ) < 0
        ) {
            reservoir.poll()
            reservoir += sample
        }
    }

    private suspend fun buildAndPublish(
        app: LocalAlbumApplication,
        index: SemanticIndexMetaEntity,
        samples: List<Sample>,
        db: com.renyxin.localalbum.data.db.AppDatabase,
    ): Boolean {
        val semanticDao = db.semanticDao()
        val mediaDao = db.mediaDao()
        val vectors = samples.mapNotNull { sample ->
            runCatching {
                sample.row.filePath to
                    EmbeddingCodec.decode(requireNotNull(sample.row.embeddingBlob))
            }.getOrNull()
        }.filter { it.second.size == index.dimension }.sortedBy { it.first }

        val generation = semanticDao.maxClusterGeneration(index.spaceId) + 1
        val now = System.currentTimeMillis()
        if (vectors.size < MIN_CLUSTER_SIZE) {
            val generationRow = SemanticClusterGenerationEntity(
                spaceId = index.spaceId,
                generation = generation,
                status = "BUILDING",
                isActive = false,
                sampleLimit = SAMPLE_LIMIT,
                sampledCount = vectors.size,
                clusterCount = 0,
                createdAt = now,
                completedAt = 0,
            )
            return semanticDao.replaceAndPublishClusters(generationRow, emptyList(), emptyList(), now)
        }

        // 批量读取样本的 qualityScore 与 sceneType（按 500 分块，无 N+1），排除实用图簇污染
        val metaByPath = HashMap<String, com.renyxin.localalbum.data.db.entity.MediaEntity>(vectors.size)
        vectors.map { it.first }.chunked(500).forEach { chunk ->
            mediaDao.getEntitiesByPaths(chunk).forEach { entity ->
                metaByPath[entity.filePath] = entity
            }
        }
        val contentVectors = vectors.filter { (path, _) ->
            val entity = metaByPath[path]
            val scene = entity?.sceneType?.lowercase()
            val domain = entity?.mediaDomain?.lowercase()
            scene !in UTILITY_SCENES && domain !in UTILITY_SCENES
        }.ifEmpty { vectors }

        // 获取零样本双域锚点，用于给每个球面聚类质心自动命名
        val sceneProvider = app.container.capabilityRegistry.getProvider<
            com.renyxin.localalbum.core.plugin.capability.SceneProvider
        >("scene", com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotSceneProvider.PROVIDER_ID)
            as? com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotSceneProvider
        val anchorBundle = runCatching { sceneProvider?.getOrComputeAnchors() }.getOrNull()
        val matchingAnchors = anchorBundle?.takeIf { it.first.spaceId == index.spaceId }?.second

        val targetK = com.renyxin.localalbum.core.search.SphericalKMeans.recommendedK(
            sampleCount = contentVectors.size,
            maxClusters = MAX_CLUSTERS,
        )
        val kMeansClusters = com.renyxin.localalbum.core.search.SphericalKMeans.cluster(
            items = contentVectors,
            k = targetK,
        )

        val clusters = mutableListOf<SemanticClusterMetaEntity>()
        val members = mutableListOf<SemanticClusterMemberEntity>()
        val usedTitleCounts = HashMap<String, Int>()

        kMeansClusters.forEachIndexed { clusterIndex, cluster ->
            if (cluster.members.size < MIN_CLUSTER_SIZE) return@forEachIndexed
            val clusterId = "cluster-$generation-$clusterIndex"

            // 按 0.6 * 余弦相似度 + 0.4 * 画面质量 挑选最具代表性且画质最佳的 Top-N 封面与成员
            val rankedMembers = cluster.members.sortedWith(
                compareByDescending<com.renyxin.localalbum.core.search.SphericalKMeans.Member> { member ->
                    val quality = (metaByPath[member.id]?.qualityScore ?: 0.5f).coerceIn(0f, 1f)
                    0.6f * member.similarity + 0.4f * quality
                }.thenBy { it.id },
            )
            val topPaths = rankedMembers.take(TOP_N).map { it.id }

            val rawTitle = resolveClusterTitle(
                centroid = cluster.centroid,
                anchors = matchingAnchors,
                memberEntities = cluster.members.mapNotNull { metaByPath[it.id] },
                fallbackIndex = clusterIndex,
            )
            val seenCount = (usedTitleCounts[rawTitle] ?: 0) + 1
            usedTitleCounts[rawTitle] = seenCount
            val uniqueTitle = if (seenCount == 1) rawTitle else "$rawTitle $seenCount"

            val avgQuality = rankedMembers.take(TOP_N)
                .map { (metaByPath[it.id]?.qualityScore ?: 0.5f).toDouble() }
                .average()
            val cohesion = cluster.members.map { it.similarity.toDouble() }.average().coerceIn(0.0, 1.0)
            val sizeRatio = cluster.members.size.toDouble() / vectors.size.coerceAtLeast(1)
            val clusterScore = (0.45 * sizeRatio + 0.35 * cohesion + 0.20 * avgQuality).coerceIn(0.0, 1.0)

            clusters += SemanticClusterMetaEntity(
                spaceId = index.spaceId,
                generation = generation,
                clusterId = clusterId,
                status = "READY",
                centroidBlob = EmbeddingCodec.encode(cluster.centroid),
                memberCount = cluster.members.size,
                score = clusterScore,
                title = uniqueTitle,
                createdAt = now,
            )
            topPaths.forEachIndexed { rank, path ->
                members += SemanticClusterMemberEntity(
                    index.spaceId,
                    generation,
                    clusterId,
                    rank,
                    path,
                )
            }
        }
        val generationRow = SemanticClusterGenerationEntity(
            spaceId = index.spaceId,
            generation = generation,
            status = "BUILDING",
            isActive = false,
            sampleLimit = SAMPLE_LIMIT,
            sampledCount = vectors.size,
            clusterCount = 0,
            createdAt = now,
            completedAt = 0,
        )
        return semanticDao.replaceAndPublishClusters(generationRow, clusters, members, now)
    }

    private fun resolveClusterTitle(
        centroid: FloatArray,
        anchors: Map<String, FloatArray>?,
        memberEntities: List<com.renyxin.localalbum.data.db.entity.MediaEntity>,
        fallbackIndex: Int,
    ): String {
        if (!anchors.isNullOrEmpty()) {
            val titled = com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotTaxonomy
                .bestClusterTitle(centroid, anchors, fallbackIndex)
            if (!titled.startsWith("语义主题")) return titled
        }
        val dominantScene = memberEntities.mapNotNull { it.sceneType }
            .filter { it.isNotBlank() && it != "unknown" && it.lowercase() !in UTILITY_SCENES }
            .groupingBy { it.lowercase() }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key
        if (dominantScene != null) {
            val zh = com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotTaxonomy
                .displayNameZh(dominantScene)
            return "${zh}主题"
        }
        val dominantAiLabel = memberEntities.asSequence()
            .mapNotNull { it.aiLabels }
            .flatMap { raw -> raw.split(',', ';', '、').asSequence() }
            .map { it.trim() }
            .filter { it.isNotBlank() && it.length in 2..12 }
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key
        if (dominantAiLabel != null) {
            return "${dominantAiLabel}精选"
        }
        val dominantDir = memberEntities.asSequence()
            .map { it.parentPath.substringAfterLast('/').trim() }
            .filter { it.isNotBlank() && it.lowercase() !in GENERIC_DIR_NAMES }
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key
        if (dominantDir != null) {
            return "${dominantDir}主题"
        }
        return "语义主题 ${fallbackIndex + 1}"
    }

    private data class Snapshot(
        val index: SemanticIndexMetaEntity,
        val exclusiveEpoch: Long,
    )

    private enum class PageResult {
        NoIndex,
        Stale,
        Continue,
        Complete,
    }

    private data class Sample(val priority: Long, val row: MediaEmbedding)

    private fun stablePriority(path: String): Long {
        var hash = -0x340d631b7bdddcdbL
        path.toByteArray(Charsets.UTF_8).forEach { byte -> hash = (hash xor (byte.toLong() and 0xffL)) * 0x100000001b3L }
        return hash xor Long.MIN_VALUE
    }

    companion object {
        const val SAMPLE_LIMIT = 4_096
        const val PAGE_SIZE = 256
        const val TOP_N = 20
        const val MAX_CLUSTERS = 16
        const val MIN_CLUSTER_SIZE = 5
        private val UTILITY_SCENES = setOf("screenshot", "document", "whiteboard")
        private val GENERIC_DIR_NAMES = setOf("dcim", "camera", "pictures", "download", "downloads", "images", "img", "photos")
        private const val WORK_NAME = "semantic_cluster_maintenance"

        fun enqueue(context: Context) = WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<SemanticClusterMaintenanceWorker>().build(),
        )
    }
}
