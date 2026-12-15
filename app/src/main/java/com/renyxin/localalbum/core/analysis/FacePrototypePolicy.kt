package com.renyxin.localalbum.core.analysis

import kotlin.math.sqrt

/**
 * 纯 JVM 的有界人物多原型策略。
 *
 * - 每簇最多 [MAX_PROTOTYPES_PER_CLUSTER] 个原型；
 * - 命中阈值内吸收到最近原型并更新在线均值；
 * - 未命中且尚有槽位才新增；槽位已满则只在宽松更新阈值内吸收，否则拒绝污染簇。
 */
object FacePrototypePolicy {
    const val MAX_PROTOTYPES_PER_CLUSTER = 3
    const val MATCH_EPS = 0.30f
    const val UPDATE_EPS = 0.38f

    data class Prototype(
        val index: Int,
        val embedding: FloatArray,
        val sampleCount: Long,
    )

    data class Update(
        val prototypes: List<Prototype>,
        val updatedIndex: Int?,
        val accepted: Boolean,
    )

    fun isValidEmbedding(embedding: FloatArray): Boolean {
        if (embedding.isEmpty()) return false
        var normSq = 0.0
        for (value in embedding) {
            if (!value.isFinite()) return false
            val d = value.toDouble()
            normSq += d * d
        }
        return normSq.isFinite() && sqrt(normSq) > 1e-6
    }

    /**
     * 一次扫描校验并返回 L2 单位向量；空向量、含非有限值或接近零模时返回 null。
     */
    fun normalizeIfValid(embedding: FloatArray): FloatArray? {
        if (embedding.isEmpty()) return null
        var normSq = 0.0
        for (value in embedding) {
            if (!value.isFinite()) return null
            val d = value.toDouble()
            normSq += d * d
        }
        val norm = sqrt(normSq)
        if (!norm.isFinite() || norm <= 1e-6) return null
        val result = FloatArray(embedding.size)
        for (i in embedding.indices) {
            val v = (embedding[i].toDouble() / norm).toFloat()
            if (!v.isFinite()) return null
            result[i] = v
        }
        return result
    }

    /**
     * 对已通过 [normalizeIfValid] 归一化的单位向量计算余弦距离 = 1 - dot(a, b)。
     */
    fun cosineDistanceNormalized(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 2f
        var dot = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
        }
        if (!dot.isFinite()) return 2f
        return (1f - dot).coerceIn(0f, 2f)
    }

    fun nearest(sample: FloatArray, prototypes: List<Prototype>): Pair<Prototype, Float>? {
        if (!isValidEmbedding(sample)) return null
        return prototypes.asSequence()
            .filter { it.embedding.size == sample.size && isValidEmbedding(it.embedding) }
            .map { it to cosineDistance(sample, it.embedding) }
            .minWithOrNull(compareBy<Pair<Prototype, Float>> { it.second }.thenBy { it.first.index })
    }

    fun update(sample: FloatArray, current: List<Prototype>): Update {
        require(current.size <= MAX_PROTOTYPES_PER_CLUSTER)
        if (!isValidEmbedding(sample)) return Update(current, null, false)
        val validCurrent = current.filter { isValidEmbedding(it.embedding) }
        if (validCurrent.isEmpty()) {
            val created = Prototype(0, normalize(sample), 1)
            return Update(listOf(created), created.index, true)
        }
        val nearest = nearest(sample, validCurrent) ?: return Update(current, null, false)
        val (prototype, distance) = nearest
        if (distance <= MATCH_EPS || (validCurrent.size >= MAX_PROTOTYPES_PER_CLUSTER && distance <= UPDATE_EPS)) {
            val replacement = prototype.copy(
                embedding = weightedMean(prototype.embedding, prototype.sampleCount, sample),
                sampleCount = prototype.sampleCount + 1,
            )
            return Update(validCurrent.map { if (it.index == prototype.index) replacement else it }, prototype.index, true)
        }
        if (validCurrent.size < MAX_PROTOTYPES_PER_CLUSTER) {
            val usedIndices = validCurrent.mapTo(HashSet()) { it.index }
            val nextIndex = (0 until MAX_PROTOTYPES_PER_CLUSTER).firstOrNull { it !in usedIndices }
                ?: return Update(current, null, false)
            return Update(validCurrent + Prototype(nextIndex, normalize(sample), 1), nextIndex, true)
        }
        return Update(current, null, false)
    }

    fun cosineDistance(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 2f
        var dot = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in a.indices) {
            val ai = a[i].toDouble()
            val bi = b[i].toDouble()
            dot += ai * bi
            aa += ai * ai
            bb += bi * bi
        }
        val lenA = sqrt(aa)
        val lenB = sqrt(bb)
        if (!dot.isFinite() || !lenA.isFinite() || !lenB.isFinite() || lenA <= 1e-6 || lenB <= 1e-6) return 2f
        val denom = lenA * lenB
        if (!denom.isFinite() || denom <= 0.0) return 2f
        val cosine = (dot / denom).toFloat()
        if (!cosine.isFinite()) return 2f
        return (1f - cosine).coerceIn(0f, 2f)
    }

    private fun weightedMean(existing: FloatArray, count: Long, sample: FloatArray): FloatArray {
        val safeCount = count.coerceAtLeast(1).coerceAtMost(MAX_EFFECTIVE_SAMPLE_COUNT)
        val normExisting = normalize(existing)
        val normSample = normalize(sample)
        val result = FloatArray(normExisting.size) { index ->
            (((normExisting[index].toDouble() * safeCount) + normSample[index].toDouble()) / (safeCount + 1)).toFloat()
        }
        return normalize(result)
    }

    private fun normalize(input: FloatArray): FloatArray {
        var normSq = 0.0
        for (value in input) {
            val d = value.toDouble()
            normSq += d * d
        }
        val norm = sqrt(normSq)
        return if (!norm.isFinite() || norm <= 1e-6) {
            input.copyOf()
        } else {
            FloatArray(input.size) { (input[it].toDouble() / norm).toFloat() }
        }
    }

    private const val MAX_EFFECTIVE_SAMPLE_COUNT = 10_000L
}
