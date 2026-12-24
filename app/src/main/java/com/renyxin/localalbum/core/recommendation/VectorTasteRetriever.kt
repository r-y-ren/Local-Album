package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.SemanticSearcher
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.search.SphericalKMeans
import com.renyxin.localalbum.core.search.VectorIndex
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentEmbeddingDao
import kotlin.math.sqrt

data class WeightedSeed(
    val filePath: String,
    val weight: Double,
)

data class VectorTasteRequest(
    val sessionSeeds: List<WeightedSeed>,
    val longTermSeeds: List<WeightedSeed>,
    val dislikedPaths: List<String>,
    val maxFocusClusters: Int,
    val sessionTopK: Int = 80,
    val interestTopK: Int = 120,
    val excludedPaths: Set<String> = emptySet(),
)

data class VectorTasteResponse(
    val sessionSimByPath: Map<String, Float> = emptyMap(),
    val sessionSeedDirByPath: Map<String, String> = emptyMap(),
    val interestSimByPath: Map<String, Float> = emptyMap(),
    val negativePenaltyByPath: Map<String, Float> = emptyMap(),
    val activeSpaceIds: List<String> = emptyList(),
    val usedMultiSpaceRrf: Boolean = false,
    val candidateVectorsBySpace: Map<String, Map<String, FloatArray>> = emptyMap(),
)

/**
 * 向量品味召回抽象：`full` 注入 [DefaultVectorTasteRetriever]，`lite` 注入 [NoOpVectorTasteRetriever]。
 */
interface VectorTasteRetriever {
    suspend fun retrieve(request: VectorTasteRequest): VectorTasteResponse
    suspend fun loadCandidateVectors(
        spaceIds: List<String>,
        paths: Collection<String>,
    ): Map<String, Map<String, FloatArray>> = emptyMap()
    fun invalidate()
}

object NoOpVectorTasteRetriever : VectorTasteRetriever {
    override suspend fun retrieve(request: VectorTasteRequest): VectorTasteResponse = VectorTasteResponse()
    override fun invalidate() = Unit
}

/**
 * 纯 Kotlin/Room 的多兴趣向量召回器（零 AI 运行时依赖）：
 * - 按 `spaceId` 独立执行 `SphericalKMeans` 多兴趣聚类（2~6 簇），避免多品味均值抵消；
 * - 复用 [CompactQuantizedVectorIndex.searchMultiQuery] 单遍扫描 SQ8 矩阵；
 * - 单空间使用线性标定余弦 `((sim - 0.15) / 0.70)`，多空间严格通过 RRF (`1/(60+rank)`) 归一化融合；
 * - 支持图片与视频分段代表向量双向召回与负向排斥原型软惩罚。
 */
class DefaultVectorTasteRetriever(
    private val embeddingDao: EmbeddingDao,
    private val videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao? = null,
    private val vectorIndex: CompactQuantizedVectorIndex,
) : VectorTasteRetriever {

    private data class CachedPrototypes(
        val signature: Long,
        val weightedCentroids: List<Pair<FloatArray, Double>>,
    )

    private val prototypeCache = LinkedHashMap<String, CachedPrototypes>(8, 0.75f, true)
    private val cacheLock = Any()

    override fun invalidate() {
        synchronized(cacheLock) {
            prototypeCache.clear()
        }
    }

    override suspend fun loadCandidateVectors(
        spaceIds: List<String>,
        paths: Collection<String>,
    ): Map<String, Map<String, FloatArray>> {
        if (spaceIds.isEmpty() || paths.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Map<String, FloatArray>>(spaceIds.size)
        for (spaceId in spaceIds) {
            if (spaceId.isBlank() || spaceId == SemanticVectorSpace.LEGACY_SPACE_ID) continue
            val map = vectorIndex.getCandidateVectors(spaceId, paths)
            if (map.isNotEmpty()) out[spaceId] = map
        }
        return out
    }

    override suspend fun retrieve(request: VectorTasteRequest): VectorTasteResponse {
        val spaces = buildList {
            for (s in embeddingDao.getDistinctSpaces()) {
                if (s.isNotBlank() && s != SemanticVectorSpace.LEGACY_SPACE_ID) add(s)
            }
            if (videoSegmentEmbeddingDao != null) {
                for (s in videoSegmentEmbeddingDao.getDistinctSpaces()) {
                    if (s.isNotBlank() && s != SemanticVectorSpace.LEGACY_SPACE_ID && s !in this) add(s)
                }
            }
        }
        if (spaces.isEmpty()) return VectorTasteResponse()

        val perSpaceSession = LinkedHashMap<String, List<VectorIndex.MultiQueryHit>>()
        val perSpaceInterest = LinkedHashMap<String, List<VectorIndex.MultiQueryHit>>()
        val perSpaceSessionSeedDirs = LinkedHashMap<String, Map<String, String>>()
        val perSpaceNeg = LinkedHashMap<String, Map<String, Float>>()
        val activeSpaces = mutableListOf<String>()

        for (spaceId in spaces) {
            val sessionSeedPairs = mutableListOf<Pair<String, FloatArray>>()
            for (seed in request.sessionSeeds.take(3)) {
                val vecs = loadSeedVectors(seed.filePath, spaceId, maxReps = 2)
                for (v in vecs) {
                    sessionSeedPairs += seed.filePath to v
                }
            }
            val sessionQueries = sessionSeedPairs.map { it.second }

            val prototypes = getOrBuildPrototypes(spaceId, request.longTermSeeds.take(MAX_LONG_TERM_SEEDS))
                .sortedByDescending { it.second }
                .take(request.maxFocusClusters.coerceAtLeast(1))
                .map { it.first }

            val negQueries = mutableListOf<FloatArray>()
            for (path in request.dislikedPaths.take(MAX_NEGATIVE_PROTOTYPES)) {
                negQueries += loadSeedVectors(path, spaceId, maxReps = 1)
            }

            val groups = buildList {
                if (sessionQueries.isNotEmpty() && request.sessionTopK > 0) {
                    add(
                        VectorIndex.MultiQueryGroup(
                            groupId = GROUP_SESSION,
                            queries = sessionQueries,
                            topK = request.sessionTopK,
                            minSimilarity = SESSION_MIN_SIM,
                            maxSimilarity = SESSION_MAX_SIM,
                        ),
                    )
                }
                if (prototypes.isNotEmpty() && request.interestTopK > 0) {
                    add(
                        VectorIndex.MultiQueryGroup(
                            groupId = GROUP_INTEREST,
                            queries = prototypes,
                            topK = request.interestTopK,
                            minSimilarity = INTEREST_MIN_SIM,
                            maxSimilarity = 1.0f,
                        ),
                    )
                }
            }
            if (groups.isEmpty()) continue
            activeSpaces += spaceId

            val multi = vectorIndex.searchMultiQuery(
                spaceId = spaceId,
                groups = groups,
                negativeQueries = negQueries,
                negativeThreshold = NEGATIVE_SIM_THRESHOLD,
                excludedPaths = request.excludedPaths,
            )
            val sHits = multi.hitsByGroup[GROUP_SESSION].orEmpty()
            val iHits = multi.hitsByGroup[GROUP_INTEREST].orEmpty()
            if (sHits.isNotEmpty()) {
                perSpaceSession[spaceId] = sHits
                val dirMap = HashMap<String, String>(sHits.size)
                for (hit in sHits) {
                    val seedPath = sessionSeedPairs.getOrNull(hit.bestQueryIndex)?.first ?: continue
                    dirMap[hit.filePath] = seedPath.substringBeforeLast('/', "")
                }
                perSpaceSessionSeedDirs[spaceId] = dirMap
            }
            if (iHits.isNotEmpty()) perSpaceInterest[spaceId] = iHits
            if (multi.negativeMaxSimByPath.isNotEmpty()) perSpaceNeg[spaceId] = multi.negativeMaxSimByPath
        }

        if (activeSpaces.isEmpty()) return VectorTasteResponse()

        val usedMultiSpaceRrf = activeSpaces.size > 1
        val sessionScore = if (usedMultiSpaceRrf) {
            fuseNormalizedRrf(perSpaceSession)
        } else {
            val single = perSpaceSession.values.firstOrNull().orEmpty()
            single.associate { it.filePath to calibrateCosine(it.maxSimilarity) }
        }
        val interestScore = if (usedMultiSpaceRrf) {
            fuseNormalizedRrf(perSpaceInterest)
        } else {
            val single = perSpaceInterest.values.firstOrNull().orEmpty()
            single.associate { it.filePath to calibrateCosine(it.maxSimilarity) }
        }
        val mergedSeedDirs = LinkedHashMap<String, String>()
        perSpaceSessionSeedDirs.values.forEach { map ->
            map.forEach { (path, dir) -> mergedSeedDirs.putIfAbsent(path, dir) }
        }
        val mergedNegPenalty = HashMap<String, Float>()
        perSpaceNeg.values.forEach { negMap ->
            negMap.forEach { (path, negSim) ->
                val penalty = ((negSim - NEGATIVE_SIM_THRESHOLD) / (1f - NEGATIVE_SIM_THRESHOLD))
                    .coerceIn(0f, 1f) * MAX_NEGATIVE_PENALTY
                val prev = mergedNegPenalty[path]
                if (prev == null || penalty > prev) {
                    mergedNegPenalty[path] = penalty
                }
            }
        }

        val allHitPaths = HashSet<String>(sessionScore.size + interestScore.size)
        allHitPaths += sessionScore.keys
        allHitPaths += interestScore.keys
        val candidateVectors = loadCandidateVectors(activeSpaces, allHitPaths)

        return VectorTasteResponse(
            sessionSimByPath = sessionScore,
            sessionSeedDirByPath = mergedSeedDirs,
            interestSimByPath = interestScore,
            negativePenaltyByPath = mergedNegPenalty,
            activeSpaceIds = activeSpaces,
            usedMultiSpaceRrf = usedMultiSpaceRrf,
            candidateVectorsBySpace = candidateVectors,
        )
    }

    private suspend fun getOrBuildPrototypes(
        spaceId: String,
        seeds: List<WeightedSeed>,
    ): List<Pair<FloatArray, Double>> {
        if (seeds.isEmpty()) return emptyList()
        val sig = computeSeedSignature(seeds)
        synchronized(cacheLock) {
            prototypeCache[spaceId]?.takeIf { it.signature == sig }?.let { return it.weightedCentroids }
        }
        val vectors = ArrayList<Pair<String, FloatArray>>(seeds.size)
        val weightByPath = HashMap<String, Double>(seeds.size)
        for (seed in seeds) {
            weightByPath[seed.filePath] = seed.weight
            val vecs = loadSeedVectors(seed.filePath, spaceId, maxReps = 1)
            val first = vecs.firstOrNull() ?: continue
            vectors += seed.filePath to first
        }
        if (vectors.isEmpty()) return emptyList()

        val dim = vectors.first().second.size
        val sameDim = vectors.filter { it.second.size == dim }
        val prototypes = if (sameDim.size < 4) {
            sameDim.map { (path, vec) -> vec to (weightByPath[path] ?: 1.0) }
        } else {
            val k = sqrt(sameDim.size / 4.0).toInt().coerceIn(2, 6)
            val clusters = SphericalKMeans.cluster(sameDim, k)
            if (clusters.isEmpty()) {
                sameDim.take(k).map { (path, vec) -> vec to (weightByPath[path] ?: 1.0) }
            } else {
                clusters.map { cluster ->
                    val totalWeight = cluster.members.sumOf { weightByPath[it.id] ?: 1.0 }
                    cluster.centroid to totalWeight
                }
            }
        }
        synchronized(cacheLock) {
            if (prototypeCache.size >= MAX_CACHED_SPACES) {
                val eldest = prototypeCache.keys.firstOrNull()
                if (eldest != null) prototypeCache.remove(eldest)
            }
            prototypeCache[spaceId] = CachedPrototypes(sig, prototypes)
        }
        return prototypes
    }

    private suspend fun loadSeedVectors(
        filePath: String,
        spaceId: String,
        maxReps: Int,
    ): List<FloatArray> {
        val imgRow = embeddingDao.getByFilePathInSpace(filePath, spaceId)
        val imgVec = imgRow?.embeddingBlob?.let { blob ->
            runCatching { EmbeddingCodec.decode(blob) }.getOrNull()?.takeIf { it.isNotEmpty() && it.all(Float::isFinite) }
        }
        if (imgVec != null) return listOf(imgVec)
        val videoDao = videoSegmentEmbeddingDao ?: return emptyList()
        return SemanticSearcher.extractRepresentativeVideoVectors(videoDao, filePath, spaceId, maxReps)
    }

    private fun computeSeedSignature(seeds: List<WeightedSeed>): Long {
        var hash = -0x340d631b7bdddcdbL
        for (seed in seeds) {
            for (b in seed.filePath.toByteArray(Charsets.UTF_8)) {
                hash = (hash xor (b.toLong() and 0xFFL)) * 0x100000001b3L
            }
            val wBucket = (seed.weight * 10.0).toLong()
            hash = (hash xor wBucket) * 0x100000001b3L
        }
        return hash
    }

    companion object {
        private const val GROUP_SESSION = "session"
        private const val GROUP_INTEREST = "interest"
        private const val MAX_LONG_TERM_SEEDS = 128
        private const val MAX_NEGATIVE_PROTOTYPES = 16
        private const val MAX_CACHED_SPACES = 4
        const val SESSION_MIN_SIM = 0.22f
        const val SESSION_MAX_SIM = 0.96f
        const val INTEREST_MIN_SIM = 0.20f
        const val NEGATIVE_SIM_THRESHOLD = 0.65f
        const val MAX_NEGATIVE_PENALTY = 0.45f
        private const val RRF_K = 60.0

        fun calibrateCosine(sim: Float): Float =
            ((sim - 0.15f) / 0.70f).coerceIn(0f, 1f)

        fun fuseNormalizedRrf(perSpaceHits: Map<String, List<VectorIndex.MultiQueryHit>>): Map<String, Float> {
            if (perSpaceHits.isEmpty()) return emptyMap()
            val scores = HashMap<String, Double>()
            for (list in perSpaceHits.values) {
                list.forEachIndexed { rank, hit ->
                    scores[hit.filePath] = (scores[hit.filePath] ?: 0.0) + 1.0 / (RRF_K + rank)
                }
            }
            val maxRrf = scores.values.maxOrNull() ?: return emptyMap()
            if (maxRrf <= 0.0) return emptyMap()
            return scores.mapValues { (_, v) -> (v / maxRrf).toFloat().coerceIn(0f, 1f) }
        }
    }
}
