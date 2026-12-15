package com.renyxin.localalbum.core.analysis

import java.util.Locale
import kotlin.math.sqrt

/**
 * 人脸特征聚类器（Phase 3.3 人脸聚类）。
 *
 * 采用 DBSCAN（Density-Based Spatial Clustering of Applications with Noise）算法，
 * 基于人脸特征向量的余弦距离进行聚类。
 *
 * 选择 DBSCAN 的理由：
 * - 不需要预先指定聚类数量 K（人物数量未知）
 * - 能发现任意形状的簇
 * - 可将孤立人脸标记为噪声（不归入任何聚类）
 * - 对异常值鲁棒
 *
 * 距离度量：余弦距离 = 1 - cos(θ)，范围 [0, 2]
 * - 同一人不同照片：通常 < 0.3
 * - 不同人：通常 > 0.5
 *
 * @param eps 邻域半径（余弦距离），默认 0.4
 * @param minPts 形成聚类所需的最少样本数，默认 2
 */
class FaceClusterer(
    private val eps: Float = DEFAULT_EPS,
    private val minPts: Int = DEFAULT_MIN_PTS,
) {
    init {
        require(eps.isFinite() && eps >= 0f) { "eps must be finite and >= 0: $eps" }
        require(minPts >= 1) { "minPts must be >= 1: $minPts" }
    }

    companion object {
        const val DEFAULT_EPS = 0.4f
        const val DEFAULT_MIN_PTS = 2

        private val POW10_DOUBLE = doubleArrayOf(
            1.0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7,
            1e8, 1e9, 1e10, 1e11, 1e12, 1e13, 1e14, 1e15,
        )
    }

    /**
     * 单个人脸样本。
     *
     * @param id 样本唯一标识（对应 FaceEntity.faceId）
     * @param embedding 特征向量（L2 归一化）
     */
    data class FaceSample(
        val id: Long,
        val embedding: FloatArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FaceSample) return false
            return id == other.id
        }
        override fun hashCode(): Int = id.hashCode()
    }

    /**
     * 聚类结果。
     *
     * @param clusters 聚类列表，每个聚类含样本 ID 列表与生成的 clusterId
     * @param noise 噪声样本 ID 列表（未归入任何聚类）
     */
    data class ClusterResult(
        val clusters: List<Cluster>,
        val noise: List<Long>,
    ) {
        /** 聚类数量 */
        val clusterCount: Int get() = clusters.size
        /** 噪声数量 */
        val noiseCount: Int get() = noise.size
    }

    /**
     * 单个聚类。
     *
     * @param clusterId 聚类 ID（UUID）
     * @param sampleIds 该聚类包含的样本 ID 列表
     */
    data class Cluster(
        val clusterId: String,
        val sampleIds: List<Long>,
    )

    /**
     * 对人脸样本集合执行 DBSCAN 聚类。
     *
     * @param samples 人脸样本列表
     * @return 聚类结果
     */
    fun cluster(samples: List<FaceSample>): ClusterResult {
        if (samples.isEmpty()) return ClusterResult(emptyList(), emptyList())

        val n = samples.size
        val visited = BooleanArray(n)
        val clusterLabels = IntArray(n) { -1 } // -1 = 未分类, -2 = 噪声, >=0 = 聚类索引
        var clusterIdx = 0

        // 预归一化并用上三角对称计算邻域（距离矩阵计算量与归一化开方开销减半）
        val normalized = Array(n) { i -> FacePrototypePolicy.normalizeIfValid(samples[i].embedding) }
        val neighborsCache = Array(n) { i ->
            if (normalized[i] != null) mutableListOf(i) else mutableListOf()
        }
        for (i in 0 until n) {
            val embI = normalized[i] ?: continue
            for (j in (i + 1) until n) {
                val embJ = normalized[j] ?: continue
                if (embI.size == embJ.size && FacePrototypePolicy.cosineDistanceNormalized(embI, embJ) <= eps) {
                    neighborsCache[i].add(j)
                    neighborsCache[j].add(i)
                }
            }
        }

        for (i in 0 until n) {
            if (visited[i]) continue
            visited[i] = true

            val neighbors = neighborsCache[i]
            if (neighbors.size < minPts) {
                clusterLabels[i] = -2 // 标记为噪声（后续可能被并入其他簇）
                continue
            }

            // 开始新聚类
            val currentCluster = clusterIdx
            clusterIdx++
            clusterLabels[i] = currentCluster

            // 使用队列扩展聚类（BFS）
            val queue = ArrayDeque<Int>()
            queue.addAll(neighbors)

            while (queue.isNotEmpty()) {
                val q = queue.removeFirst()
                if (clusterLabels[q] >= 0) continue
                if (clusterLabels[q] == -2) {
                    // 之前被标为噪声的点实为当前簇的边界点：并入当前簇。它邻域不足
                    // minPts（否则当初就不会被判为噪声），无需再从它扩展。
                    clusterLabels[q] = currentCluster
                    continue
                }
                visited[q] = true
                clusterLabels[q] = currentCluster

                val qNeighbors = neighborsCache[q]
                if (qNeighbors.size >= minPts) {
                    // 核心点：未分类(-1)与噪声(-2)都入队——噪声点在 pop 时作为边界点
                    // 吸收，否则先于簇起点被判为噪声的边界点会永久留在噪声里（审计 F-P1-4）。
                    for (nb in qNeighbors) {
                        if (clusterLabels[nb] == -1 || clusterLabels[nb] == -2) {
                            queue.add(nb)
                        }
                    }
                }
            }
        }

        // 收集结果
        val clustersMap = mutableMapOf<Int, MutableList<Long>>()
        val noise = mutableListOf<Long>()
        for (i in 0 until n) {
            val label = clusterLabels[i]
            if (label >= 0) {
                clustersMap.getOrPut(label) { mutableListOf() }.add(samples[i].id)
            } else if (label == -2) {
                noise.add(samples[i].id)
            }
        }

        val clusters = clustersMap.map { (_, ids) ->
            Cluster(
                clusterId = java.util.UUID.randomUUID().toString(),
                sampleIds = ids,
            )
        }

        return ClusterResult(clusters, noise)
    }

    /**
     * 计算两个 L2 归一化向量的余弦距离 = 1 - cos(θ)。
     * 范围 [0, 2]，0 表示完全相同，2 表示完全相反。
     */
    fun cosineDistance(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 2f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val ai = a[i].toDouble()
            val bi = b[i].toDouble()
            dot += ai * bi
            normA += ai * ai
            normB += bi * bi
        }
        val lenA = sqrt(normA)
        val lenB = sqrt(normB)
        if (!dot.isFinite() || !lenA.isFinite() || !lenB.isFinite() || lenA <= 1e-6 || lenB <= 1e-6) return 2f
        val denom = lenA * lenB
        if (!denom.isFinite() || denom <= 0.0) return 2f
        val cosine = (dot / denom).toFloat()
        if (!cosine.isFinite()) return 2f
        return (1f - cosine).coerceIn(0f, 2f)
    }

    /**
     * 将特征向量从逗号分隔字符串解析为 FloatArray。
     */
    fun parseEmbedding(embeddingStr: String): FloatArray {
        val len = embeddingStr.length
        var start = 0
        while (start < len && embeddingStr[start].isWhitespace()) start++
        var end = len - 1
        while (end >= start && embeddingStr[end].isWhitespace()) end--
        require(start <= end) { "Embedding string is empty" }

        var count = 1
        for (i in start..end) {
            if (embeddingStr[i] == ',') count++
        }
        val result = FloatArray(count)
        var outIdx = 0
        var segStart = start
        for (i in start..(end + 1)) {
            if (i > end || embeddingStr[i] == ',') {
                var tokStart = segStart
                while (tokStart < i && embeddingStr[tokStart].isWhitespace()) tokStart++
                var tokEnd = i - 1
                while (tokEnd >= tokStart && embeddingStr[tokEnd].isWhitespace()) tokEnd--
                require(tokStart <= tokEnd) { "Empty token at index $outIdx in embedding" }
                val value = parseFloatSlice(embeddingStr, tokStart, tokEnd)
                require(value.isFinite()) { "Non-finite value at index $outIdx in embedding" }
                result[outIdx++] = value
                segStart = i + 1
            }
        }
        return result
    }

    /**
     * 零分配 ASCII 浮点数切片解析：常见 `%.6f` 向量零 String 分配，
     * 仅科学计数法或超 15 位高精度小数回退标准库解析。
     */
    private fun parseFloatSlice(str: String, start: Int, endInclusive: Int): Float {
        var idx = start
        var negative = false
        val first = str[idx]
        if (first == '-') {
            negative = true
            idx++
        } else if (first == '+') {
            idx++
        }
        require(idx <= endInclusive) { "Malformed float token" }

        var mantissa = 0L
        var sigDigits = 0
        var fracDigits = 0
        var seenDot = false
        var hasDigit = false

        while (idx <= endInclusive) {
            val ch = str[idx]
            when {
                ch in '0'..'9' -> {
                    hasDigit = true
                    if (seenDot) {
                        fracDigits++
                        if (fracDigits > 15) {
                            return str.substring(start, endInclusive + 1).toFloat()
                        }
                    }
                    val digit = ch - '0'
                    if (digit != 0 || sigDigits > 0) {
                        sigDigits++
                        if (sigDigits > 15) {
                            return str.substring(start, endInclusive + 1).toFloat()
                        }
                        mantissa = mantissa * 10L + digit
                    }
                }
                ch == '.' && !seenDot -> seenDot = true
                ch == 'e' || ch == 'E' -> return str.substring(start, endInclusive + 1).toFloat()
                else -> throw IllegalArgumentException("Malformed float token")
            }
            idx++
        }
        require(hasDigit) { "Malformed float token" }
        val value = (mantissa.toDouble() / POW10_DOUBLE[fracDigits]).toFloat()
        return if (negative) -value else value
    }

    /**
     * 将 FloatArray 序列化为逗号分隔字符串（用于数据库存储）。
     */
    fun serializeEmbedding(embedding: FloatArray): String {
        require(embedding.isNotEmpty()) { "Embedding must not be empty" }
        return embedding.joinToString(",") { value ->
            require(value.isFinite()) { "Embedding contains non-finite value: $value" }
            "%.6f".format(Locale.US, value)
        }
    }
}
