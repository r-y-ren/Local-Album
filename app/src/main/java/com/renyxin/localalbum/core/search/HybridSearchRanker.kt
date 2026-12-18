package com.renyxin.localalbum.core.search

import com.renyxin.localalbum.core.analysis.SemanticSearchStrictness
import kotlin.math.sqrt

/**
 * 语义搜索结果的自适应相关度分档。
 */
enum class SearchMatchTier {
    /** 高置信度视觉语义命中，或视觉 + 关键词双命中。 */
    HIGH,
    /** 中等置信度语义相关，或视觉存在时的头部关键词命中。 */
    RELATED,
    /** 低于自适应分界的弱相关长尾（UI 默认折叠，可按需展开）。 */
    EXTENDED,
}

/**
 * 单条语义搜索结果的召回来源。
 */
enum class SearchMatchSource {
    VISUAL_AND_TEXT,
    VISUAL_ONLY,
    TEXT_ONLY,
}

/**
 * 倒数排名融合（Reciprocal Rank Fusion, RRF）混合搜索排序器。
 *
 * 将两路异构检索结果统一到同一相关度排序中：
 * 1. **CLIP 视觉语义检索**（按各向量空间独立分布做自适应分档，严禁跨空间直接比较原始余弦）；
 * 2. **FTS4 关键词检索**（命中文件名、路径、OCR 文字、人物姓名、AI 场景/域标签及 AIGC 提示词/模型名）。
 *
 * 同时命中两路的结果自动获得显著排名加权；当视觉有结果时降低纯关键词插队权重，避免误导性高分覆盖强视觉匹配。
 */
object HybridSearchRanker {

    private const val DISTRIBUTION_MIN_SAMPLES = 16
    private const val MIN_TAIL_STD = 0.005f
    private const val TEXT_ONLY_RELATED_CAP = 15

    data class AdaptiveTierPolicy(
        val highRatio: Float,
        val relatedRatio: Float,
        val highSigma: Float,
        val relatedSigma: Float,
        val minTopForHigh: Float,
    ) {
        companion object {
            val PRECISE = AdaptiveTierPolicy(
                highRatio = 0.86f,
                relatedRatio = 0.78f,
                highSigma = 3.5f,
                relatedSigma = 2.2f,
                minTopForHigh = 0.24f,
            )
            val STANDARD = AdaptiveTierPolicy(
                highRatio = 0.82f,
                relatedRatio = 0.72f,
                highSigma = 2.8f,
                relatedSigma = 1.6f,
                minTopForHigh = 0.20f,
            )
            val MORE_RESULTS = AdaptiveTierPolicy(
                highRatio = 0.76f,
                relatedRatio = 0.64f,
                highSigma = 2.0f,
                relatedSigma = 1.0f,
                minTopForHigh = 0.16f,
            )
            val DEFAULT: AdaptiveTierPolicy = STANDARD

            fun forStrictness(strictness: SemanticSearchStrictness): AdaptiveTierPolicy = when (strictness) {
                SemanticSearchStrictness.PRECISE -> PRECISE
                SemanticSearchStrictness.STANDARD -> STANDARD
                SemanticSearchStrictness.MORE_RESULTS -> MORE_RESULTS
            }
        }
    }

    data class RankedHit(
        val filePath: String,
        val rrfScore: Float,
        /** 展示给 UI 的 0~1 单调相关度分数。 */
        val displayScore: Float,
        val semanticSimilarity: Float? = null,
        val matchedKeyword: Boolean = false,
        val bestTimestampMs: Long? = null,
        val tier: SearchMatchTier = SearchMatchTier.HIGH,
        val matchSource: SearchMatchSource = SearchMatchSource.VISUAL_ONLY,
    )

    /**
     * 对单个向量空间的候选结果做自适应分档（仅依赖当前空间自身分布，绝不跨空间比较原始余弦）。
     */
    internal fun classifySpaceTiers(
        list: List<Pair<String, Float>>,
        policy: AdaptiveTierPolicy = AdaptiveTierPolicy.DEFAULT,
    ): Map<String, SearchMatchTier> {
        if (list.isEmpty()) return emptyMap()
        val dedup = LinkedHashMap<String, Float>(list.size)
        for ((path, sim) in list) {
            val prev = dedup[path]
            if (prev == null || sim > prev) {
                dedup[path] = sim
            }
        }
        val sortedSims = dedup.values.sortedDescending()
        val top1 = sortedSims.first()
        if (!top1.isFinite() || top1 <= 0f) {
            return dedup.keys.associateWith { SearchMatchTier.EXTENDED }
        }

        val highCutoff: Float
        val relatedCutoff: Float
        val weakTop: Boolean

        if (sortedSims.size >= DISTRIBUTION_MIN_SAMPLES) {
            val tailStart = (sortedSims.size * 0.4f).toInt().coerceAtLeast(8)
            val tail = sortedSims.subList(tailStart, sortedSims.size)
            var sum = 0.0
            for (v in tail) sum += v.toDouble()
            val tailMean = (sum / tail.size).toFloat()
            var sqSum = 0.0
            for (v in tail) {
                val d = (v - tailMean).toDouble()
                sqSum += d * d
            }
            val tailStd = maxOf(sqrt(sqSum / tail.size).toFloat(), MIN_TAIL_STD)
            weakTop = top1 < policy.minTopForHigh && top1 < tailMean + 2.0f * tailStd
            highCutoff = maxOf(top1 * policy.highRatio, tailMean + policy.highSigma * tailStd)
            relatedCutoff = minOf(
                highCutoff,
                maxOf(top1 * policy.relatedRatio, tailMean + policy.relatedSigma * tailStd),
            )
        } else {
            weakTop = false
            highCutoff = top1 * policy.highRatio
            relatedCutoff = top1 * policy.relatedRatio
        }

        val result = HashMap<String, SearchMatchTier>(dedup.size)
        for ((path, sim) in dedup) {
            result[path] = when {
                !weakTop && sim >= highCutoff -> SearchMatchTier.HIGH
                sim >= relatedCutoff -> SearchMatchTier.RELATED
                else -> SearchMatchTier.EXTENDED
            }
        }
        return result
    }

    fun fuse(
        semanticHits: List<Pair<String, Float>>,
        keywordPaths: List<String>,
        k: Int = 60,
        semanticWeight: Float = 1.0f,
        keywordWeight: Float = 0.55f,
        limit: Int = 100,
        tierPolicy: AdaptiveTierPolicy = AdaptiveTierPolicy.DEFAULT,
    ): List<RankedHit> = fuseMultiSpace(
        semanticLists = if (semanticHits.isEmpty()) emptyList() else listOf(semanticHits),
        keywordPaths = keywordPaths,
        k = k,
        semanticWeight = semanticWeight,
        keywordWeight = keywordWeight,
        limit = limit,
        tierPolicy = tierPolicy,
    )

    fun fuseMultiSpace(
        semanticLists: List<List<Pair<String, Float>>>,
        keywordPaths: List<String>,
        k: Int = 60,
        semanticWeight: Float = 1.0f,
        keywordWeight: Float = 0.55f,
        limit: Int = 100,
        timestampByPath: Map<String, Long> = emptyMap(),
        tierPolicy: AdaptiveTierPolicy = AdaptiveTierPolicy.DEFAULT,
    ): List<RankedHit> {
        val nonEmptySemantic = semanticLists.filter { it.isNotEmpty() }
        if (nonEmptySemantic.isEmpty() && keywordPaths.isEmpty()) return emptyList()
        val effectiveK = k.coerceAtLeast(1)

        val rrfByPath = LinkedHashMap<String, Float>()
        val simByPath = HashMap<String, Float>()
        val bestSemanticTierByPath = HashMap<String, SearchMatchTier>()
        val kwRankByPath = HashMap<String, Int>()

        for (list in nonEmptySemantic) {
            val spaceTiers = classifySpaceTiers(list, tierPolicy)
            val seenInList = HashSet<String>(list.size)
            list.forEachIndexed { idx, (path, sim) ->
                if (!seenInList.add(path)) return@forEachIndexed
                val prevSim = simByPath[path]
                if (prevSim == null || sim > prevSim) {
                    simByPath[path] = sim
                }
                val tier = spaceTiers[path] ?: SearchMatchTier.EXTENDED
                val prevTier = bestSemanticTierByPath[path]
                if (prevTier == null || tier.ordinal < prevTier.ordinal) {
                    bestSemanticTierByPath[path] = tier
                }
                rrfByPath[path] = (rrfByPath[path] ?: 0f) + semanticWeight / (effectiveK + idx + 1).toFloat()
            }
        }

        keywordPaths.forEachIndexed { idx, path ->
            if (path in kwRankByPath) return@forEachIndexed
            kwRankByPath[path] = idx
            rrfByPath[path] = (rrfByPath[path] ?: 0f) + keywordWeight / (effectiveK + idx + 1).toFloat()
        }

        val hasSemantic = nonEmptySemantic.isNotEmpty()
        val maxObservedRrf = rrfByPath.values.maxOrNull()?.takeIf { it > 0f } ?: 1f

        return rrfByPath.entries
            .map { (path, rrf) ->
                val sim = simByPath[path]
                val kwRank = kwRankByPath[path]
                val semTier = bestSemanticTierByPath[path]
                val source = when {
                    sim != null && kwRank != null -> SearchMatchSource.VISUAL_AND_TEXT
                    sim != null -> SearchMatchSource.VISUAL_ONLY
                    else -> SearchMatchSource.TEXT_ONLY
                }
                val tier = when (source) {
                    SearchMatchSource.VISUAL_AND_TEXT ->
                        if (semTier == SearchMatchTier.EXTENDED) SearchMatchTier.RELATED else SearchMatchTier.HIGH
                    SearchMatchSource.VISUAL_ONLY -> semTier ?: SearchMatchTier.EXTENDED
                    SearchMatchSource.TEXT_ONLY -> when {
                        !hasSemantic -> SearchMatchTier.HIGH
                        (kwRank ?: Int.MAX_VALUE) < TEXT_ONLY_RELATED_CAP -> SearchMatchTier.RELATED
                        else -> SearchMatchTier.EXTENDED
                    }
                }
                val normRrf = (rrf / maxObservedRrf).coerceIn(0f, 1f)
                val display = when (source) {
                    SearchMatchSource.VISUAL_AND_TEXT ->
                        maxOf((sim ?: 0f) + 0.15f, 0.55f + 0.40f * normRrf).coerceIn(0f, 0.99f)
                    SearchMatchSource.VISUAL_ONLY ->
                        (sim ?: normRrf).coerceIn(0f, 1f)
                    SearchMatchSource.TEXT_ONLY -> if (!hasSemantic) {
                        (0.85f - (kwRank ?: 0) * 0.005f).coerceIn(0.45f, 0.85f)
                    } else {
                        (0.35f - (kwRank ?: 0) * 0.003f).coerceIn(0.10f, 0.35f)
                    }
                }
                RankedHit(
                    filePath = path,
                    rrfScore = rrf,
                    displayScore = display,
                    semanticSimilarity = sim,
                    matchedKeyword = kwRank != null,
                    bestTimestampMs = timestampByPath[path],
                    tier = tier,
                    matchSource = source,
                )
            }
            .sortedWith(
                compareBy<RankedHit> { it.tier.ordinal }
                    .thenByDescending { it.rrfScore }
                    .thenByDescending { it.displayScore }
                    .thenBy { it.filePath },
            )
            .take(limit.coerceAtLeast(1))
    }

    fun fuseMultiSpaceResults(
        semanticLists: List<List<SemanticSearcher.SearchResult>>,
        keywordPaths: List<String>,
        k: Int = 60,
        semanticWeight: Float = 1.0f,
        keywordWeight: Float = 0.55f,
        limit: Int = 100,
        tierPolicy: AdaptiveTierPolicy = AdaptiveTierPolicy.DEFAULT,
    ): List<RankedHit> {
        val bestTimestampRankByPath = HashMap<String, Triple<Int, Float, Long>>()
        val pairLists = semanticLists.map { list ->
            val seen = HashSet<String>(list.size)
            val pairs = ArrayList<Pair<String, Float>>(list.size)
            var dedupRank = 0
            for (res in list) {
                if (!seen.add(res.filePath)) continue
                pairs.add(res.filePath to res.similarity)
                val ts = res.matchedTimestampMs
                if (ts != null) {
                    val existing = bestTimestampRankByPath[res.filePath]
                    if (existing == null ||
                        dedupRank < existing.first ||
                        (dedupRank == existing.first && res.similarity > existing.second)
                    ) {
                        bestTimestampRankByPath[res.filePath] = Triple(dedupRank, res.similarity, ts)
                    }
                }
                dedupRank++
            }
            pairs
        }
        return fuseMultiSpace(
            semanticLists = pairLists,
            keywordPaths = keywordPaths,
            k = k,
            semanticWeight = semanticWeight,
            keywordWeight = keywordWeight,
            limit = limit,
            timestampByPath = bestTimestampRankByPath.mapValues { it.value.third },
            tierPolicy = tierPolicy,
        )
    }
}
