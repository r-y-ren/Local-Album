package com.renyxin.localalbum.core.search

import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 确定性球面 K-Means（Spherical K-Means）聚类器，专用于 L2 归一化的 CLIP 语义嵌入向量。
 *
 * 与欧氏 K-Means 不同：
 * - 距离采用余弦距离 `1 - dot(x, c)`，与高维单位超球面上的语义相似度完全一致；
 * - 采用 K-Means++ 确定性初始化，避免随机塌缩与每次重建抖动；
 * - 每次质心更新后做 L2 归一化，保持质心仍在单位球面上，可直接与零样本锚点做余弦点积命名。
 */
object SphericalKMeans {

    data class Member(
        val id: String,
        val vector: FloatArray,
        val similarity: Float,
    )

    data class Cluster(
        val index: Int,
        val centroid: FloatArray,
        val members: List<Member>,
    )

    /**
     * 按样本数自适应推荐簇数：`clamp(sqrt(n / 20), 2, maxClusters)`。
     */
    fun recommendedK(sampleCount: Int, maxClusters: Int = 8, minClusters: Int = 2): Int {
        if (sampleCount <= 1) return sampleCount.coerceAtLeast(0)
        val upper = maxClusters.coerceAtMost(sampleCount).coerceAtLeast(1)
        val lower = minClusters.coerceAtMost(upper).coerceAtLeast(1)
        return sqrt(sampleCount / 20.0).toInt().coerceIn(lower, upper)
    }

    /**
     * 对一组 `(id, vector)` 执行球面 K-Means 聚类。
     *
     * 返回非空簇列表，按成员数量降序、首个成员 ID 升序稳定排序。
     */
    fun cluster(
        items: List<Pair<String, FloatArray>>,
        k: Int,
        maxIterations: Int = 20,
        seed: Long = 20260701L,
    ): List<Cluster> {
        if (items.isEmpty() || k <= 0) return emptyList()
        val dim = items.first().second.size
        if (dim <= 0) return emptyList()

        val normalized = items
            .filter { it.second.size == dim }
            .sortedBy { it.first }
            .map { (id, vec) -> id to l2NormalizedCopy(vec) }
        if (normalized.isEmpty()) return emptyList()

        val effectiveK = k.coerceIn(1, normalized.size)
        if (effectiveK == 1) {
            val centroid = computeCentroid(normalized.map { it.second }, dim)
            val members = normalized.map { (id, vec) -> Member(id, vec, dot(vec, centroid)) }
            return listOf(Cluster(index = 0, centroid = centroid, members = members))
        }

        val rng = Random(seed)
        val centroids = initKMeansPlusPlus(normalized, effectiveK, rng)
        val assignments = IntArray(normalized.size) { -1 }
        val similarities = FloatArray(normalized.size)

        for (iter in 0 until maxIterations) {
            var changed = false
            for (i in normalized.indices) {
                val vec = normalized[i].second
                var bestCluster = 0
                var bestSim = Float.NEGATIVE_INFINITY
                for (c in 0 until effectiveK) {
                    val sim = dot(vec, centroids[c])
                    if (sim > bestSim) {
                        bestSim = sim
                        bestCluster = c
                    }
                }
                if (assignments[i] != bestCluster) {
                    assignments[i] = bestCluster
                    changed = true
                }
                similarities[i] = bestSim
            }
            if (!changed && iter > 0) break

            // 更新各簇质心
            val sums = Array(effectiveK) { FloatArray(dim) }
            val counts = IntArray(effectiveK)
            for (i in normalized.indices) {
                val c = assignments[i]
                counts[c]++
                val vec = normalized[i].second
                val sum = sums[c]
                for (d in 0 until dim) {
                    sum[d] += vec[d]
                }
            }

            for (c in 0 until effectiveK) {
                if (counts[c] > 0) {
                    centroids[c] = l2NormalizeInPlace(sums[c])
                } else {
                    // 空簇修复：挑选当前与所属质心相似度最低的离群点重新播种
                    val farthestIdx = similarities.indices.minByOrNull { similarities[it] } ?: 0
                    centroids[c] = normalized[farthestIdx].second.copyOf()
                    similarities[farthestIdx] = 1f
                }
            }
        }

        // 构造最终非空簇，按成员数降序稳定排序
        val grouped = Array(effectiveK) { mutableListOf<Member>() }
        for (i in normalized.indices) {
            val c = assignments[i]
            val (id, vec) = normalized[i]
            val sim = dot(vec, centroids[c])
            grouped[c] += Member(id = id, vector = vec, similarity = sim)
        }

        return grouped.indices
            .filter { grouped[it].isNotEmpty() }
            .map { c ->
                val members = grouped[c].sortedWith(
                    compareByDescending<Member> { it.similarity }.thenBy { it.id },
                )
                Cluster(
                    index = c,
                    centroid = centroids[c],
                    members = members,
                )
            }
            .sortedWith(
                compareByDescending<Cluster> { it.members.size }
                    .thenBy { it.members.firstOrNull()?.id.orEmpty() },
            )
            .mapIndexed { idx, cluster -> cluster.copy(index = idx) }
    }

    private fun initKMeansPlusPlus(
        normalized: List<Pair<String, FloatArray>>,
        k: Int,
        rng: Random,
    ): Array<FloatArray> {
        val n = normalized.size
        val chosen = ArrayList<FloatArray>(k)
        // 第一个中心使用确定性随机选取
        val firstIdx = rng.nextInt(n)
        chosen += normalized[firstIdx].second.copyOf()

        val minDistSq = DoubleArray(n) { Double.POSITIVE_INFINITY }

        while (chosen.size < k) {
            val latest = chosen.last()
            var totalWeight = 0.0
            for (i in 0 until n) {
                val dist = (1.0 - dot(normalized[i].second, latest).toDouble()).coerceIn(0.0, 2.0)
                val distSq = dist * dist
                if (distSq < minDistSq[i]) {
                    minDistSq[i] = distSq
                }
                totalWeight += minDistSq[i]
            }
            val nextIdx = if (totalWeight <= 1e-12) {
                // 所有剩余样本与已有中心近乎重合，回退顺序选取未出现位置
                (chosen.size % n)
            } else {
                var target = rng.nextDouble() * totalWeight
                var picked = n - 1
                for (i in 0 until n) {
                    target -= minDistSq[i]
                    if (target <= 0.0) {
                        picked = i
                        break
                    }
                }
                picked
            }
            chosen += normalized[nextIdx].second.copyOf()
        }
        return chosen.toTypedArray()
    }

    private fun computeCentroid(vectors: List<FloatArray>, dim: Int): FloatArray {
        val sum = FloatArray(dim)
        vectors.forEach { vec ->
            for (d in 0 until dim) sum[d] += vec[d]
        }
        return l2NormalizeInPlace(sum)
    }

    private fun l2NormalizedCopy(vec: FloatArray): FloatArray = l2NormalizeInPlace(vec.copyOf())

    private fun l2NormalizeInPlace(vec: FloatArray): FloatArray {
        var normSq = 0.0
        for (v in vec) normSq += v.toDouble() * v.toDouble()
        val norm = sqrt(normSq)
        if (norm > 1e-9) {
            val inv = (1.0 / norm).toFloat()
            for (i in vec.indices) vec[i] *= inv
        }
        return vec
    }

    internal fun dot(a: FloatArray, b: FloatArray): Float {
        var sum = 0.0
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            sum += a[i].toDouble() * b[i].toDouble()
        }
        return sum.toFloat()
    }
}
