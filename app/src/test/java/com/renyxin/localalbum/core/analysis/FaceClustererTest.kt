package com.renyxin.localalbum.core.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FaceClusterer 单元测试（Phase 3.3 人脸聚类）。
 *
 * 验证 DBSCAN 聚类算法在余弦距离下的正确性：
 * - 相同人的多张人脸应归入同一聚类
 * - 不同人的人脸应归入不同聚类
 * - 孤立人脸应标记为噪声
 */
class FaceClustererTest {

    private val clusterer = FaceClusterer(eps = 0.4f, minPts = 2)

    @Test
    fun `空样本集返回空结果`() {
        val result = clusterer.cluster(emptyList())
        assertEquals(0, result.clusterCount)
        assertEquals(0, result.noiseCount)
    }

    @Test
    fun `相同人的多张人脸归入同一聚类`() {
        // 模拟同一人的 3 张人脸特征向量（高度相似）
        val base = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1.0f,
            0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1.0f, 0.5f)
        val samples = listOf(
            FaceClusterer.FaceSample(id = 1, embedding = base.copyOf()),
            FaceClusterer.FaceSample(id = 2, embedding = base.copyOf().also { it[0] += 0.01f }),
            FaceClusterer.FaceSample(id = 3, embedding = base.copyOf().also { it[1] -= 0.01f }),
        )

        val result = clusterer.cluster(samples)

        assertEquals(1, result.clusterCount)
        assertEquals(3, result.clusters[0].sampleIds.size)
        assertEquals(0, result.noiseCount)
    }

    @Test
    fun `不同人的人脸归入不同聚类`() {
        // 两个差异很大的特征向量组
        val personA = floatArrayOf(0.9f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f,
            0.9f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.9f)
        val personB = floatArrayOf(0.1f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f,
            0.1f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.1f)

        val samples = listOf(
            FaceClusterer.FaceSample(id = 1, embedding = personA.copyOf()),
            FaceClusterer.FaceSample(id = 2, embedding = personA.copyOf().also { it[0] += 0.01f }),
            FaceClusterer.FaceSample(id = 3, embedding = personB.copyOf()),
            FaceClusterer.FaceSample(id = 4, embedding = personB.copyOf().also { it[1] += 0.01f }),
        )

        val result = clusterer.cluster(samples)

        assertEquals(2, result.clusterCount)
        assertEquals(0, result.noiseCount)
        // 每个聚类应包含 2 个样本
        assertTrue(result.clusters.all { it.sampleIds.size == 2 })
    }

    @Test
    fun `孤立人脸标记为噪声`() {
        // 使用正交方向的特征向量确保余弦距离足够大
        val base = floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f)
        val similar = floatArrayOf(1f, 0.01f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f)
        // outlier 与 base 正交，余弦距离 = 1.0（远大于 eps=0.4）
        val outlier = floatArrayOf(0f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            0f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 0f)

        val samples = listOf(
            FaceClusterer.FaceSample(id = 1, embedding = base),
            FaceClusterer.FaceSample(id = 2, embedding = similar),
            FaceClusterer.FaceSample(id = 3, embedding = outlier),
        )

        val result = clusterer.cluster(samples)

        // 应有 1 个聚类（2 个相似样本）+ 1 个噪声
        assertEquals(1, result.clusterCount)
        assertEquals(1, result.noiseCount)
        assertEquals(3L, result.noise[0])
    }

    @Test
    fun `先被判为噪声的边界点应被后续簇吸收`() {
        // 审计 F-P1-4 回归：v0 只与 v3 相邻（邻域 {v0,v3} < minPts=3），按外层顺序先被标为
        // 噪声；v1/v2/v3 构成核心链且 v3 的邻域包含 v0——标准 DBSCAN 中 v0 是该簇的边界点，
        // 必须在核心点扩展时被吸收，而不是永久留在噪声里。
        val chainClusterer = FaceClusterer(eps = 0.3f, minPts = 3)
        val samples = listOf(
            // d(v0,v3)≈0.08 ≤ eps；d(v0,v1)=0.5、d(v0,v2)≈0.42 > eps
            FaceClusterer.FaceSample(id = 0, embedding = floatArrayOf(0.5f, 0.866f, 0f)),
            FaceClusterer.FaceSample(id = 1, embedding = floatArrayOf(1f, 0f, 0f)),
            FaceClusterer.FaceSample(id = 2, embedding = floatArrayOf(0.995f, 0.0995f, 0f)),
            FaceClusterer.FaceSample(id = 3, embedding = floatArrayOf(0.8f, 0.6f, 0f)),
        )

        val result = chainClusterer.cluster(samples)

        assertEquals(1, result.clusterCount)
        assertEquals(0, result.noiseCount)
        assertEquals(4, result.clusters[0].sampleIds.size)
    }

    @Test
    fun `余弦距离计算正确`() {
        val a = floatArrayOf(1f, 0f, 0f)
        val b = floatArrayOf(0f, 1f, 0f)
        val c = floatArrayOf(1f, 0f, 0f)

        // 正交向量余弦距离 = 1
        val distAB = clusterer.cosineDistance(a, b)
        assertTrue(kotlin.math.abs(distAB - 1f) < 0.01f)

        // 相同向量余弦距离 = 0
        val distAC = clusterer.cosineDistance(a, c)
        assertTrue(kotlin.math.abs(distAC - 0f) < 0.01f)
    }

    @Test
    fun `序列化与反序列化保持一致`() {
        val original = floatArrayOf(0.123456f, 0.789012f, 0.345678f, -0.111111f)
        val serialized = clusterer.serializeEmbedding(original)
        val parsed = clusterer.parseEmbedding(serialized)

        assertEquals(original.size, parsed.size)
        for (i in original.indices) {
            assertTrue(kotlin.math.abs(original[i] - parsed[i]) < 0.001f)
        }
    }

    @Test
    fun `minPts 为 2 时单个样本为噪声`() {
        val sample = listOf(
            FaceClusterer.FaceSample(id = 1, embedding = FloatArray(21) { 0.5f }),
        )
        val result = clusterer.cluster(sample)
        assertEquals(0, result.clusterCount)
        assertEquals(1, result.noiseCount)
    }

    @Test
    fun `serializeEmbedding and parseEmbedding round-trip under comma-decimal Locales`() {
        val original = floatArrayOf(0.123456f, -0.789012f, 0.345678f, 1.0f, 0.0f)
        val previousLocale = java.util.Locale.getDefault()
        try {
            for (locale in listOf(java.util.Locale.GERMANY, java.util.Locale.FRANCE)) {
                java.util.Locale.setDefault(locale)
                val serialized = clusterer.serializeEmbedding(original)
                assertEquals(
                    "Locale ${locale.toLanguageTag()} should produce dot decimals and exact token count",
                    original.size,
                    serialized.split(",").size,
                )
                assertTrue("Serialized vector should use dot decimals: $serialized", serialized.contains("."))
                val parsed = clusterer.parseEmbedding(serialized)
                assertEquals(original.size, parsed.size)
                for (i in original.indices) {
                    assertEquals(original[i], parsed[i], 1e-5f)
                }
            }
        } finally {
            java.util.Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun `parseEmbedding rejects empty blank embedded-empty NaN Infinity and malformed strings`() {
        val invalidInputs = listOf(
            "",
            "   ",
            ",,,",
            "0.1,,0.2",
            ",0.1,0.2",
            "0.1,0.2,",
            "NaN,0.5",
            "Infinity,0.0",
            "-Infinity,0.0",
            "abc,1.0",
        )
        for (raw in invalidInputs) {
            var failed = false
            try {
                clusterer.parseEmbedding(raw)
            } catch (_: IllegalArgumentException) {
                failed = true
            }
            assertTrue("Expected IllegalArgumentException for input: '$raw'", failed)
        }
    }

    @Test
    fun `serializeEmbedding rejects NaN and Infinity values`() {
        val invalidVectors = listOf(
            floatArrayOf(0.5f, Float.NaN),
            floatArrayOf(Float.POSITIVE_INFINITY, 0.1f),
            floatArrayOf(0.1f, Float.NEGATIVE_INFINITY),
        )
        for (vec in invalidVectors) {
            var failed = false
            try {
                clusterer.serializeEmbedding(vec)
            } catch (_: IllegalArgumentException) {
                failed = true
            }
            assertTrue("Expected IllegalArgumentException for non-finite vector", failed)
        }
    }

    @Test
    fun `cosineDistance returns 2f and never NaN for invalid inputs and avoids Float square overflow`() {
        assertEquals(2f, clusterer.cosineDistance(floatArrayOf(), floatArrayOf()), 0f)
        assertEquals(2f, clusterer.cosineDistance(floatArrayOf(1f, 0f), floatArrayOf(1f)), 0f)
        assertEquals(2f, clusterer.cosineDistance(floatArrayOf(0f, 0f), floatArrayOf(1f, 0f)), 0f)
        assertEquals(2f, clusterer.cosineDistance(floatArrayOf(Float.NaN, 1f), floatArrayOf(1f, 0f)), 0f)
        assertEquals(2f, clusterer.cosineDistance(floatArrayOf(Float.POSITIVE_INFINITY, 0f), floatArrayOf(1f, 0f)), 0f)
        assertEquals(2f, clusterer.cosineDistance(floatArrayOf(1f, 0f), floatArrayOf(Float.NEGATIVE_INFINITY, 0f)), 0f)

        // Large finite magnitudes (>1e19f) would overflow Float*Float to Infinity without Double accumulation.
        val huge = floatArrayOf(1e20f, 0f)
        val distSameHuge = clusterer.cosineDistance(huge, huge.copyOf())
        assertTrue("Expected finite distance for huge identical vectors, got $distSameHuge", distSameHuge.isFinite())
        assertEquals(0f, distSameHuge, 1e-5f)
    }

    @Test
    fun `cluster keeps zero-norm empty and NaN embeddings as noise even when minPts is 1`() {
        val singleClusterer = FaceClusterer(eps = 0.4f, minPts = 1)
        val samples = listOf(
            FaceClusterer.FaceSample(id = 1, embedding = floatArrayOf(0f, 0f, 0f)),
            FaceClusterer.FaceSample(id = 2, embedding = floatArrayOf(Float.NaN, 1f, 0f)),
            FaceClusterer.FaceSample(id = 3, embedding = floatArrayOf()),
            FaceClusterer.FaceSample(id = 4, embedding = floatArrayOf(Float.POSITIVE_INFINITY, 0f, 0f)),
            FaceClusterer.FaceSample(id = 5, embedding = floatArrayOf(1f, 0f, 0f)),
        )

        val result = singleClusterer.cluster(samples)

        assertEquals(1, result.clusterCount)
        assertEquals(listOf(5L), result.clusters.single().sampleIds)
        assertEquals(setOf(1L, 2L, 3L, 4L), result.noise.toSet())
    }

    @Test
    fun `cluster handles dimension mismatch and identical duplicates across FaceGroupingStrictness presets`() {
        for (strictness in FaceGroupingStrictness.entries) {
            val c = FaceClusterer(eps = strictness.clusterEps, minPts = 2)
            val samples = listOf(
                FaceClusterer.FaceSample(id = 1, embedding = floatArrayOf(1f, 0f, 0f)),
                FaceClusterer.FaceSample(id = 2, embedding = floatArrayOf(1f, 0f, 0f)),
                FaceClusterer.FaceSample(id = 3, embedding = floatArrayOf(1f, 0f)), // mismatched dim
            )
            val result = c.cluster(samples)
            assertEquals(1, result.clusterCount)
            assertEquals(setOf(1L, 2L), result.clusters.single().sampleIds.toSet())
            assertEquals(listOf(3L), result.noise)
        }
    }

    @Test
    fun `cosineDistance and cluster validate each vector norm individually against 1e-6`() {
        // 1. Small valid vector (norm = 1e-4 > 1e-6): self-distance must be 0f and identical pair must cluster together
        val smallValid = floatArrayOf(1e-4f, 0f, 0f, 0f)
        assertTrue(FacePrototypePolicy.isValidEmbedding(smallValid))
        assertEquals(0f, clusterer.cosineDistance(smallValid, smallValid.copyOf()), 1e-5f)

        val smallResult = clusterer.cluster(
            listOf(
                FaceClusterer.FaceSample(id = 1L, embedding = smallValid.copyOf()),
                FaceClusterer.FaceSample(id = 2L, embedding = smallValid.copyOf()),
            ),
        )
        assertEquals(1, smallResult.clusterCount)
        assertEquals(setOf(1L, 2L), smallResult.clusters.single().sampleIds.toSet())
        assertEquals(0, smallResult.noiseCount)

        // 2. Large valid vector vs invalid near-zero vector (norm = 1e-12 <= 1e-6): distance must be 2f and tiny must never be absorbed
        val big = floatArrayOf(1e10f, 0f, 0f, 0f)
        val tiny = floatArrayOf(1e-12f, 0f, 0f, 0f)
        assertTrue(FacePrototypePolicy.isValidEmbedding(big))
        assertTrue(!FacePrototypePolicy.isValidEmbedding(tiny))
        assertEquals(2f, clusterer.cosineDistance(big, tiny), 0f)
        assertEquals(2f, clusterer.cosineDistance(tiny, big), 0f)

        val mixedResult = clusterer.cluster(
            listOf(
                FaceClusterer.FaceSample(id = 10L, embedding = big),
                FaceClusterer.FaceSample(id = 11L, embedding = tiny),
            ),
        )
        assertEquals(0, mixedResult.clusterCount)
        assertEquals(setOf(10L, 11L), mixedResult.noise.toSet())

        // Even at minPts = 1, tiny stays noise and is never absorbed into big's cluster
        val minPts1Result = FaceClusterer(eps = 0.4f, minPts = 1).cluster(
            listOf(
                FaceClusterer.FaceSample(id = 10L, embedding = big),
                FaceClusterer.FaceSample(id = 11L, embedding = tiny),
            ),
        )
        assertEquals(1, minPts1Result.clusterCount)
        assertEquals(listOf(10L), minPts1Result.clusters.single().sampleIds)
        assertEquals(listOf(11L), minPts1Result.noise)
    }

    @Test
    fun `serializeEmbedding rejects empty FloatArray for round-trip symmetry with parseEmbedding`() {
        var threw = false
        try {
            clusterer.serializeEmbedding(floatArrayOf())
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected serializeEmbedding(floatArrayOf()) to throw IllegalArgumentException", threw)
    }

    @Test
    fun `512d parseEmbedding with whitespace and cosineDistance non-finite handling`() {
        val vec = FloatArray(512) { idx -> ((idx % 17) - 8) * 0.05f }
        val padded = "  " + clusterer.serializeEmbedding(vec).replace(",", ", ") + "  "
        val parsed = clusterer.parseEmbedding(padded)
        assertEquals(512, parsed.size)
        for (i in vec.indices) {
            assertEquals(vec[i], parsed[i], 1e-5f)
        }

        val withNaN = vec.copyOf().also { it[100] = Float.NaN }
        val withInf = vec.copyOf().also { it[200] = Float.POSITIVE_INFINITY }
        assertEquals(2f, clusterer.cosineDistance(vec, withNaN), 0f)
        assertEquals(2f, clusterer.cosineDistance(vec, withInf), 0f)
        assertEquals(2f, FacePrototypePolicy.cosineDistance(vec, withNaN), 0f)
        assertEquals(2f, FacePrototypePolicy.cosineDistance(vec, withInf), 0f)
    }

    @Test
    fun `zero-alloc parseEmbedding handles signs leading trailing dots scientific notation and rejects malformed tokens`() {
        val validRaw = "0, -1, +42, .5, -0.5, 5., 1.25e-4, -3.5E+2, 0.1234567890123456789, -0.0, 0.000000"
        val parsed = clusterer.parseEmbedding(validRaw)
        val expected = floatArrayOf(
            0f,
            -1f,
            42f,
            0.5f,
            -0.5f,
            5f,
            1.25e-4f,
            -3.5e2f,
            0.12345679f,
            0f,
            0f,
        )
        assertEquals(expected.size, parsed.size)
        for (i in expected.indices) {
            assertEquals("Mismatch at index $i", expected[i], parsed[i], 1e-6f)
        }

        val malformed = listOf(".", "-", "+", "1.2.3", "1e", "0.1,foo", "--1.0", "1..0")
        for (raw in malformed) {
            var threw = false
            try {
                clusterer.parseEmbedding(raw)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for malformed input '$raw'", threw)
        }
    }

    @Test
    fun `normalizeIfValid and cosineDistanceNormalized match cosineDistance on normal small and huge vectors`() {
        val pairs = listOf(
            floatArrayOf(0.3f, -0.4f, 0.5f, 0.6f) to floatArrayOf(0.25f, -0.35f, 0.55f, 0.61f),
            floatArrayOf(1e-4f, 0f, 0f, 0f) to floatArrayOf(1e-4f, 1e-4f, 0f, 0f),
            floatArrayOf(1e20f, 0f, 0f, 0f) to floatArrayOf(1e20f, 1e20f, 0f, 0f),
        )
        for ((a, b) in pairs) {
            val ua = FacePrototypePolicy.normalizeIfValid(a)
            val ub = FacePrototypePolicy.normalizeIfValid(b)
            assertNotNull(ua)
            assertNotNull(ub)
            val expected = FacePrototypePolicy.cosineDistance(a, b)
            val actual = FacePrototypePolicy.cosineDistanceNormalized(ua!!, ub!!)
            assertEquals(expected, actual, 1e-5f)
        }

        val invalidVectors = listOf(
            floatArrayOf(),
            floatArrayOf(0f, 0f, 0f),
            floatArrayOf(1e-12f, 0f, 0f),
            floatArrayOf(Float.NaN, 1f),
            floatArrayOf(Float.POSITIVE_INFINITY, 0f),
        )
        for (vec in invalidVectors) {
            assertNull(FacePrototypePolicy.normalizeIfValid(vec))
        }
    }
}
