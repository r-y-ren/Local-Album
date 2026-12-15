package com.renyxin.localalbum.core.search

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 语义向量的紧凑二进制编解码。
 *
 * 支持两种 BLOB 格式并由 [decode] 自动透明识别：
 * 1. 无损小端 Float32（`float32-le`）：`4 * dim` 字节，保留既有索引与单测无损往返兼容；
 * 2. 对称 Int8 标量量化（`sq8-v1`）：12 字节自描述头（`"SQ8V"` 魔数 + `int32 dim` + `float32 scale`）
 *    + `dim` 字节有符号 Int8，512 维仅占 524 字节（体积缩减约 4×，余弦误差 < 0.002），
 *    且无需变更 `spaceId` 即可与存量 Float32 向量混合检索。
 */
object EmbeddingCodec {
    const val CODEC_ID = "float32-le"
    const val CODEC_ID_SQ8 = "sq8-v1"
    const val FORMAT_VERSION = 1

    private const val SQ8_MAGIC = 0x56385153 // 'S','Q','8','V' little-endian
    private const val SQ8_HEADER_BYTES = 12

    data class QuantizedVector(
        val data: ByteArray,
        val scale: Float,
    )

    fun encode(vector: FloatArray): ByteArray {
        require(vector.all { it.isFinite() }) { "语义向量包含非有限数值" }
        return ByteBuffer
            .allocate(vector.size * Float.SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply { vector.forEach(::putFloat) }
            .array()
    }

    /**
     * 对称 Int8 量化编码（12 + dim 字节，约 4× 压缩）。
     * 调用方向量会在编码前检查有限性；保留原始范数比例（通过 `scale = max(|x|) / 127` 还原）。
     */
    fun encodeQuantized(vector: FloatArray): ByteArray {
        require(vector.isNotEmpty()) { "语义向量为空" }
        require(vector.all { it.isFinite() }) { "语义向量包含非有限数值" }
        var maxAbs = 0f
        for (v in vector) {
            val a = abs(v)
            if (a > maxAbs) maxAbs = a
        }
        val scale = if (maxAbs > 1e-12f) maxAbs / 127f else 1f
        val invScale = if (maxAbs > 1e-12f) 127f / maxAbs else 0f
        val buf = ByteBuffer
            .allocate(SQ8_HEADER_BYTES + vector.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(SQ8_MAGIC)
        buf.putInt(vector.size)
        buf.putFloat(scale)
        for (v in vector) {
            val q = (v * invScale).roundToInt().coerceIn(-127, 127)
            buf.put(q.toByte())
        }
        return buf.array()
    }

    private fun readIntLE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    /** 结构化判定是否为自描述 SQ8 量化向量。 */
    fun isQuantized(bytes: ByteArray): Boolean {
        if (bytes.size <= SQ8_HEADER_BYTES) return false
        val magic = readIntLE(bytes, 0)
        if (magic != SQ8_MAGIC) return false
        val dim = readIntLE(bytes, 4)
        return dim > 0 && bytes.size == SQ8_HEADER_BYTES + dim
    }

    /** 读取自描述 SQ8 或 Float32 二进制载荷的向量维度；无效长度返回 null。 */
    fun dimensionOf(bytes: ByteArray): Int? {
        if (isQuantized(bytes)) {
            return readIntLE(bytes, 4)
        }
        return if (bytes.isNotEmpty() && bytes.size % Float.SIZE_BYTES == 0) {
            bytes.size / Float.SIZE_BYTES
        } else {
            null
        }
    }

    fun decode(bytes: ByteArray): FloatArray {
        if (isQuantized(bytes)) {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.int // magic
            val dim = buf.int
            val scale = buf.float
            require(scale.isFinite() && scale >= 0f) { "SQ8 缩放因子无效: $scale" }
            return FloatArray(dim) { bytes[SQ8_HEADER_BYTES + it].toInt() * scale }
        }
        require(bytes.isNotEmpty() && bytes.size % Float.SIZE_BYTES == 0) {
            "语义向量二进制长度无效: ${bytes.size}"
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / Float.SIZE_BYTES) { buffer.float }
            .also { vector -> require(vector.all { it.isFinite() }) { "语义向量包含非有限数值" } }
    }

    /**
     * 解码为单位 L2 范数的 Int8 量化表示（供 [CompactQuantizedVectorIndex] 紧凑常驻矩阵直接点积）。
     * 对于已按 SQ8 存储且近似单位范数的 CLIP 向量可零反量化快速拷贝；否则做一次 L2 归一化后量化。
     */
    fun decodeUnitQuantized(bytes: ByteArray): QuantizedVector {
        if (isQuantized(bytes)) {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.int // magic
            val dim = buf.int
            val scale = buf.float
            require(scale.isFinite() && scale >= 0f) { "SQ8 缩放因子无效: $scale" }
            var normSq = 0.0
            for (i in 0 until dim) {
                val q = bytes[SQ8_HEADER_BYTES + i].toInt()
                normSq += (q * q).toDouble()
            }
            val norm = sqrt(normSq) * scale
            if (norm <= 1e-12) return QuantizedVector(ByteArray(dim), 0f)
            // 直接把原始 Int8 载荷拷贝出来，把 L2 归一化因子吸收进 scale，免除整条向量重算！
            val raw = bytes.copyOfRange(SQ8_HEADER_BYTES, SQ8_HEADER_BYTES + dim)
            return QuantizedVector(raw, (scale / norm).toFloat())
        }
        val vec = decode(bytes)
        return quantizeUnit(vec)
    }

    /** 将任意有限浮点向量 L2 归一化后对称量化为 Int8。 */
    fun quantizeUnit(vector: FloatArray): QuantizedVector {
        require(vector.isNotEmpty()) { "语义向量为空" }
        var normSq = 0.0
        for (v in vector) normSq += (v * v).toDouble()
        val norm = sqrt(normSq)
        if (norm <= 1e-12) return QuantizedVector(ByteArray(vector.size), 0f)
        val invNorm = (1.0 / norm).toFloat()
        var maxAbs = 0f
        for (v in vector) {
            val a = abs(v * invNorm)
            if (a > maxAbs) maxAbs = a
        }
        val scale = if (maxAbs > 1e-12f) maxAbs / 127f else 0f
        val invScale = if (maxAbs > 1e-12f) 127f / maxAbs else 0f
        val out = ByteArray(vector.size) { i ->
            ((vector[i] * invNorm) * invScale).roundToInt().coerceIn(-127, 127).toByte()
        }
        return QuantizedVector(out, scale)
    }

    /**
     * 使用已 L2 归一化的查询向量直接与二进制向量载荷计算余弦相似度（SQ8 路径零堆分配）。
     */
    fun cosineSimilarityWithUnitQuery(unitQuery: FloatArray, bytes: ByteArray): Float {
        if (isQuantized(bytes)) {
            val dim = readIntLE(bytes, 4)
            require(dim == unitQuery.size) { "向量维度不匹配: expected=${unitQuery.size}, actual=$dim" }
            val scale = java.lang.Float.intBitsToFloat(readIntLE(bytes, 8))
            require(scale.isFinite() && scale >= 0f) { "SQ8 缩放因子无效: $scale" }
            if (scale <= 1e-12f) return 0f
            var dot = 0.0
            var normSq = 0L
            for (i in 0 until dim) {
                val q = bytes[SQ8_HEADER_BYTES + i].toInt()
                dot += unitQuery[i].toDouble() * q
                normSq += (q * q).toLong()
            }
            if (normSq <= 0L) return 0f
            return (dot / sqrt(normSq.toDouble())).toFloat()
        }
        val vec = decode(bytes)
        require(vec.size == unitQuery.size) { "向量维度不匹配: expected=${unitQuery.size}, actual=${vec.size}" }
        var dot = 0.0
        var normSq = 0.0
        for (i in vec.indices) {
            val v = vec[i].toDouble()
            dot += unitQuery[i].toDouble() * v
            normSq += v * v
        }
        return if (normSq > 1e-24) (dot / sqrt(normSq)).toFloat() else 0f
    }
}
