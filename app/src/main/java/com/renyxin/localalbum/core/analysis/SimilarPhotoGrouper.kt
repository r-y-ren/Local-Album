package com.renyxin.localalbum.core.analysis

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 相似照片与连拍优选分组器（纯 Kotlin、有界内存、离线确定性）。
 *
 * 复用 EVA02-CLIP 已有图像向量 + QualityStage 质量评分 + 分辨率，实现两类高价值聚合：
 * 1. **连拍优选（Burst）**：拍摄时间间隔 ≤ [burstWindowMs]（默认 5 分钟）且余弦相似度 ≥ [burstSimilarityThreshold]（默认 0.88）；
 * 2. **视觉高度相似（Near-Duplicate）**：在有界窗口内跨时间检测余弦相似度 ≥ [nearDuplicateThreshold]（默认 0.94）的近重复图（例如不同压缩率、轻微裁剪或重复下载的二次元图）。
 *
 * 每组按 `0.6 * qualityScore + 0.4 * normalizedResolution` 选出最佳保留项 [SimilarGroup.recommendedKeepPath]。
 */
object SimilarPhotoGrouper {

    data class Candidate(
        val filePath: String,
        val capturedAtMs: Long,
        val fileSize: Long,
        val width: Int,
        val height: Int,
        val qualityScore: Float,
        val modifiedAtMs: Long,
        val embedding: FloatArray,
    )

    data class SimilarGroup(
        val groupId: String,
        val filePaths: List<String>,
        val recommendedKeepPath: String,
        val isBurst: Boolean,
        val averageSimilarity: Float,
        val fileSizes: Map<String, Long>,
        val qualityScores: Map<String, Float>,
        val modifiedTimes: Map<String, Long>,
    ) {
        val recommendedDeletePaths: List<String>
            get() = filePaths.filter { it != recommendedKeepPath }
    }

    const val DEFAULT_BURST_WINDOW_MS = 5L * 60L * 1000L
    const val DEFAULT_BURST_SIMILARITY = 0.88f
    const val DEFAULT_NEAR_DUP_SIMILARITY = 0.94f
    const val DEFAULT_BURST_LOOKAHEAD = 24
    const val DEFAULT_GLOBAL_PAIRWISE_LIMIT = 600

    fun group(
        candidates: List<Candidate>,
        burstWindowMs: Long = DEFAULT_BURST_WINDOW_MS,
        burstSimilarityThreshold: Float = DEFAULT_BURST_SIMILARITY,
        nearDuplicateThreshold: Float = DEFAULT_NEAR_DUP_SIMILARITY,
        burstLookahead: Int = DEFAULT_BURST_LOOKAHEAD,
        globalPairwiseLimit: Int = DEFAULT_GLOBAL_PAIRWISE_LIMIT,
    ): List<SimilarGroup> {
        if (candidates.size < 2) return emptyList()
        val dim = candidates.first().embedding.size
        if (dim <= 0) return emptyList()

        val sorted = candidates
            .filter { it.embedding.size == dim }
            .sortedWith(compareBy<Candidate> { it.capturedAtMs }.thenBy { it.filePath })
        val n = sorted.size
        if (n < 2) return emptyList()

        val normalized = Array(n) { l2NormalizedCopy(sorted[it].embedding) }
        val uf = UnionFind(n)
        val pairSims = mutableListOf<Triple<Int, Int, Float>>()

        // 1. 滑动时间窗检测连拍/相近时刻相似图（O(N * lookahead)，支持数千张图极速扫描）
        for (i in 0 until n) {
            val baseTime = sorted[i].capturedAtMs
            val maxJ = minOf(n - 1, i + burstLookahead)
            for (j in (i + 1)..maxJ) {
                if (abs(sorted[j].capturedAtMs - baseTime) > burstWindowMs) break
                val sim = dot(normalized[i], normalized[j])
                if (sim >= burstSimilarityThreshold) {
                    uf.union(i, j)
                    pairSims += Triple(i, j, sim)
                }
            }
        }

        // 2. 有界全局近重复检测（取最新 globalPairwiseLimit 张做跨时间高阈值匹配）
        val startGlobal = (n - globalPairwiseLimit).coerceAtLeast(0)
        for (i in startGlobal until n) {
            for (j in (i + 1) until n) {
                if (uf.find(i) == uf.find(j)) continue
                val sim = dot(normalized[i], normalized[j])
                if (sim >= nearDuplicateThreshold) {
                    uf.union(i, j)
                    pairSims += Triple(i, j, sim)
                }
            }
        }

        // 3. 汇总成员 ≥ 2 的连通分量并计算最佳保留项
        val components = LinkedHashMap<Int, MutableList<Int>>()
        for (i in 0 until n) {
            components.getOrPut(uf.find(i)) { mutableListOf() }.add(i)
        }
        val simsByRoot = HashMap<Int, MutableList<Float>>()
        for ((a, _, sim) in pairSims) {
            simsByRoot.getOrPut(uf.find(a)) { mutableListOf() }.add(sim)
        }

        val groups = mutableListOf<SimilarGroup>()
        for ((root, indices) in components) {
            if (indices.size < 2) continue
            val items = indices.map { sorted[it] }
            val maxPixels = items.maxOf { it.width.toLong() * it.height.toLong() }.coerceAtLeast(0L)
            val maxSize = items.maxOf { it.fileSize }.coerceAtLeast(1L)

            val ranked = items.sortedWith(
                compareByDescending<Candidate> { item ->
                    val resolutionRatio = if (maxPixels > 0L && item.width > 0 && item.height > 0) {
                        (item.width.toLong() * item.height.toLong()).toFloat() / maxPixels.toFloat()
                    } else {
                        item.fileSize.toFloat() / maxSize.toFloat()
                    }
                    0.6f * item.qualityScore.coerceIn(0f, 1f) + 0.4f * resolutionRatio.coerceIn(0f, 1f)
                }.thenByDescending { it.fileSize }.thenBy { it.filePath },
            )
            val keep = ranked.first()
            val timeSpan = items.maxOf { it.capturedAtMs } - items.minOf { it.capturedAtMs }
            val isBurst = timeSpan <= burstWindowMs
            val avgSim = simsByRoot[root]?.takeIf { it.isNotEmpty() }?.average()?.toFloat()
                ?: nearDuplicateThreshold

            groups += SimilarGroup(
                groupId = "sim:${keep.filePath.hashCode().toUInt().toString(16)}:${items.size}",
                filePaths = ranked.map { it.filePath },
                recommendedKeepPath = keep.filePath,
                isBurst = isBurst,
                averageSimilarity = avgSim.coerceIn(0f, 1f),
                fileSizes = ranked.associate { it.filePath to it.fileSize },
                qualityScores = ranked.associate { it.filePath to it.qualityScore },
                modifiedTimes = ranked.associate { it.filePath to it.modifiedAtMs },
            )
        }

        return groups.sortedWith(
            compareByDescending<SimilarGroup> { it.filePaths.size }
                .thenByDescending { it.averageSimilarity }
                .thenBy { it.groupId },
        )
    }

    private class UnionFind(size: Int) {
        private val parent = IntArray(size) { it }
        private val rank = IntArray(size)

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra == rb) return
            when {
                rank[ra] < rank[rb] -> parent[ra] = rb
                rank[ra] > rank[rb] -> parent[rb] = ra
                else -> {
                    parent[rb] = ra
                    rank[ra]++
                }
            }
        }
    }

    private fun l2NormalizedCopy(vec: FloatArray): FloatArray {
        val out = vec.copyOf()
        var sum = 0.0
        for (v in out) sum += v.toDouble() * v.toDouble()
        val norm = sqrt(sum)
        if (norm > 1e-9) {
            val inv = (1.0 / norm).toFloat()
            for (i in out.indices) out[i] *= inv
        }
        return out
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var sum = 0.0
        for (i in a.indices) sum += a[i].toDouble() * b[i].toDouble()
        return sum.toFloat()
    }
}
