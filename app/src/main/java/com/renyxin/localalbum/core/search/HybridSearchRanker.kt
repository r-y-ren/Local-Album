package com.renyxin.localalbum.core.search

/**
 * 倒数排名融合（Reciprocal Rank Fusion, RRF）混合搜索排序器。
 *
 * 将两路异构检索结果统一到同一相关度排序中：
 * 1. **CLIP 视觉语义检索**（经 [BilingualQueryBridge] 支持中/英自然语言与二次元/实拍双域）；
 * 2. **FTS4 关键词检索**（命中文件名、路径、OCR 文字、人物姓名、AI 场景/域标签及 AIGC 提示词/模型名）。
 *
 * 同时命中两路的结果自动获得显著排名加权，且在某一路无命中或语义索引尚未建完时平滑退化，避免空结果。
 */
object HybridSearchRanker {

    data class RankedHit(
        val filePath: String,
        val rrfScore: Float,
        /** 展示给 UI 的 0~1 相关度分数（兼顾语义余弦相似度与关键词精确命中加权）。 */
        val displayScore: Float,
        val semanticSimilarity: Float? = null,
        val matchedKeyword: Boolean = false,
        val bestTimestampMs: Long? = null,
    )

    fun fuse(
        semanticHits: List<Pair<String, Float>>,
        keywordPaths: List<String>,
        k: Int = 60,
        semanticWeight: Float = 1.0f,
        keywordWeight: Float = 0.85f,
        limit: Int = 100,
    ): List<RankedHit> = fuseMultiSpace(
        semanticLists = if (semanticHits.isEmpty()) emptyList() else listOf(semanticHits),
        keywordPaths = keywordPaths,
        k = k,
        semanticWeight = semanticWeight,
        keywordWeight = keywordWeight,
        limit = limit,
    )

    fun fuseMultiSpace(
        semanticLists: List<List<Pair<String, Float>>>,
        keywordPaths: List<String>,
        k: Int = 60,
        semanticWeight: Float = 1.0f,
        keywordWeight: Float = 0.85f,
        limit: Int = 100,
        timestampByPath: Map<String, Long> = emptyMap(),
    ): List<RankedHit> {
        val nonEmptySemantic = semanticLists.filter { it.isNotEmpty() }
        if (nonEmptySemantic.isEmpty() && keywordPaths.isEmpty()) return emptyList()
        val effectiveK = k.coerceAtLeast(1)

        val rrfByPath = LinkedHashMap<String, Float>()
        val simByPath = HashMap<String, Float>()
        val kwRankByPath = HashMap<String, Int>()

        for (list in nonEmptySemantic) {
            val seenInList = HashSet<String>(list.size)
            list.forEachIndexed { idx, (path, sim) ->
                if (!seenInList.add(path)) return@forEachIndexed
                val prevSim = simByPath[path]
                if (prevSim == null || sim > prevSim) {
                    simByPath[path] = sim
                }
                rrfByPath[path] = (rrfByPath[path] ?: 0f) + semanticWeight / (effectiveK + idx + 1).toFloat()
            }
        }

        keywordPaths.forEachIndexed { idx, path ->
            if (path in kwRankByPath) return@forEachIndexed
            kwRankByPath[path] = idx
            rrfByPath[path] = (rrfByPath[path] ?: 0f) + keywordWeight / (effectiveK + idx + 1).toFloat()
        }

        val maxPossibleRrf =
            (semanticWeight * nonEmptySemantic.size.coerceAtLeast(1) + keywordWeight) /
                (effectiveK + 1).toFloat()

        return rrfByPath.entries
            .map { (path, rrf) ->
                val sim = simByPath[path]
                val kwRank = kwRankByPath[path]
                val display = when {
                    sim != null && kwRank != null -> (sim + 0.15f).coerceIn(0f, 0.99f)
                    sim != null -> sim.coerceIn(0f, 1f)
                    kwRank != null -> (0.85f - kwRank * 0.005f).coerceIn(0.45f, 0.85f)
                    else -> (rrf / maxPossibleRrf).coerceIn(0f, 1f)
                }
                RankedHit(
                    filePath = path,
                    rrfScore = rrf,
                    displayScore = display,
                    semanticSimilarity = sim,
                    matchedKeyword = kwRank != null,
                    bestTimestampMs = timestampByPath[path],
                )
            }
            .sortedWith(
                compareByDescending<RankedHit> { it.rrfScore }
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
        keywordWeight: Float = 0.85f,
        limit: Int = 100,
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
        )
    }
}
