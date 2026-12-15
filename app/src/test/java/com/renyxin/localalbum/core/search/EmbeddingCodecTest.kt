package com.renyxin.localalbum.core.search

import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class EmbeddingCodecTest {

    @Test
    fun `sq8 encoding achieves ~4x compression with high cosine fidelity`() {
        val dim = 512
        val raw = FloatArray(dim) { i -> kotlin.math.sin(i * 0.13).toFloat() }
        val norm = sqrt(raw.sumOf { (it * it).toDouble() }).toFloat()
        val unit = FloatArray(dim) { raw[it] / norm }

        val fp32 = EmbeddingCodec.encode(unit)
        val sq8 = EmbeddingCodec.encodeQuantized(unit)

        assertEquals(dim * 4, fp32.size)
        assertEquals(12 + dim, sq8.size)
        assertTrue(EmbeddingCodec.isQuantized(sq8))
        assertFalse(EmbeddingCodec.isQuantized(fp32))

        val decoded = EmbeddingCodec.decode(sq8)
        assertEquals(dim, decoded.size)
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in 0 until dim) {
            dot += (unit[i] * decoded[i]).toDouble()
            normA += (unit[i] * unit[i]).toDouble()
            normB += (decoded[i] * decoded[i]).toDouble()
        }
        val cosine = dot / (sqrt(normA) * sqrt(normB))
        assertTrue("SQ8 解码余弦相似度应 > 0.999，实际=$cosine", cosine > 0.999)
    }

    @Test
    fun `compact quantized vector index matches exact top-k across mixed fp32 and sq8 rows`() = runBlocking {
        val spaceId = "sem:test-space"
        val vSunset = floatArrayOf(0.9f, 0.1f, 0.0f, 0.05f)
        val vBeach = floatArrayOf(0.75f, 0.55f, 0.1f, 0.05f)
        val vCat = floatArrayOf(0.0f, 0.05f, 0.95f, 0.1f)

        val rows = linkedMapOf(
            "/a/sunset.jpg" to MediaEmbedding(
                filePath = "/a/sunset.jpg",
                embedding = "",
                embeddingBlob = EmbeddingCodec.encodeQuantized(vSunset),
                modelVersion = 1,
                spaceId = spaceId,
                dimension = 4,
            ),
            "/b/beach.jpg" to MediaEmbedding(
                filePath = "/b/beach.jpg",
                embedding = "",
                embeddingBlob = EmbeddingCodec.encode(vBeach),
                modelVersion = 1,
                spaceId = spaceId,
                dimension = 4,
            ),
            "/c/cat.jpg" to MediaEmbedding(
                filePath = "/c/cat.jpg",
                embedding = "",
                embeddingBlob = EmbeddingCodec.encodeQuantized(vCat),
                modelVersion = 1,
                spaceId = spaceId,
                dimension = 4,
            ),
        )
        val dao = InMemorySpaceDao(rows)
        val exact = ExactPagedVectorIndex(
            embeddingDao = dao,
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = { a, b ->
                var dot = 0.0
                var na = 0.0
                var nb = 0.0
                for (i in a.indices) {
                    dot += a[i] * b[i]
                    na += a[i] * a[i]
                    nb += b[i] * b[i]
                }
                (dot / (sqrt(na) * sqrt(nb))).toFloat()
            },
        )
        val compact = CompactQuantizedVectorIndex(embeddingDao = dao, fallback = exact)

        val exactRes = exact.search(spaceId, vSunset, topK = 3, minSimilarity = 0.1f)
        val compactRes = compact.search(spaceId, vSunset, topK = 3, minSimilarity = 0.1f)

        assertEquals(exactRes.results.map { it.filePath }, compactRes.results.map { it.filePath })
        assertTrue(abs(exactRes.results.first().similarity - compactRes.results.first().similarity) < 0.02f)

        // 删除最匹配项并失效后，结果应立即反映变更
        rows.remove("/a/sunset.jpg")
        CompactQuantizedVectorIndex.invalidate(spaceId)
        val afterDelete = compact.search(spaceId, vSunset, topK = 3, minSimilarity = 0.1f)
        assertEquals("/b/beach.jpg", afterDelete.results.first().filePath)
    }

    @Test
    fun `dimensionOf and cosineSimilarityWithUnitQuery handle sq8 and float32 payloads accurately`() {
        val dim = 64
        val a = FloatArray(dim) { i -> kotlin.math.cos(i * 0.17).toFloat() }
        val b = FloatArray(dim) { i -> kotlin.math.sin(i * 0.23).toFloat() }
        val bNorm = sqrt(b.sumOf { (it * it).toDouble() }).toFloat()
        val bUnit = FloatArray(dim) { b[it] / bNorm }

        val sq8 = EmbeddingCodec.encodeQuantized(a)
        val fp32 = EmbeddingCodec.encode(a)
        assertEquals(dim, EmbeddingCodec.dimensionOf(sq8))
        assertEquals(dim, EmbeddingCodec.dimensionOf(fp32))
        assertEquals(null, EmbeddingCodec.dimensionOf(byteArrayOf(1, 2, 3)))

        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in 0 until dim) {
            dot += (a[i] * bUnit[i]).toDouble()
            normA += (a[i] * a[i]).toDouble()
            normB += (bUnit[i] * bUnit[i]).toDouble()
        }
        val expectedCos = (dot / (sqrt(normA) * sqrt(normB))).toFloat()

        val sq8Cos = EmbeddingCodec.cosineSimilarityWithUnitQuery(bUnit, sq8)
        val fp32Cos = EmbeddingCodec.cosineSimilarityWithUnitQuery(bUnit, fp32)
        assertTrue("SQ8 直算余弦应贴近理论值: exp=$expectedCos got=$sq8Cos", abs(expectedCos - sq8Cos) < 0.005f)
        assertTrue("Float32 直算余弦应精确匹配: exp=$expectedCos got=$fp32Cos", abs(expectedCos - fp32Cos) < 1e-4f)

        val zeroSq8 = EmbeddingCodec.encodeQuantized(FloatArray(dim))
        assertEquals(0f, EmbeddingCodec.cosineSimilarityWithUnitQuery(bUnit, zeroSq8), 1e-6f)

        var threwMismatch = false
        try {
            EmbeddingCodec.cosineSimilarityWithUnitQuery(FloatArray(dim + 1), sq8)
        } catch (_: IllegalArgumentException) {
            threwMismatch = true
        }
        assertTrue(threwMismatch)

        var threwCorrupt = false
        try {
            EmbeddingCodec.cosineSimilarityWithUnitQuery(bUnit, byteArrayOf(1, 2, 3))
        } catch (_: IllegalArgumentException) {
            threwCorrupt = true
        }
        assertTrue(threwCorrupt)
    }

    private class InMemorySpaceDao(
        private val map: MutableMap<String, MediaEmbedding>,
    ) : EmbeddingDao {
        override suspend fun insertEmbedding(embedding: MediaEmbedding) { map[embedding.filePath] = embedding }
        override suspend fun insertEmbeddings(embeddings: List<MediaEmbedding>) { embeddings.forEach { map[it.filePath] = it } }
        override suspend fun getByFilePath(filePath: String): MediaEmbedding? = map[filePath]
        override suspend fun getByFilePathInSpace(filePath: String, spaceId: String): MediaEmbedding? =
            map[filePath]?.takeIf { it.spaceId == spaceId }
        override suspend fun getByFilePathsInSpace(filePaths: List<String>, spaceId: String): List<MediaEmbedding> =
            filePaths.mapNotNull { path -> map[path]?.takeIf { it.spaceId == spaceId } }
        @Deprecated("Legacy")
        override suspend fun getAllForLegacyExport(): List<MediaEmbedding> = map.values.toList()
        override suspend fun getPaged(limit: Int, offset: Int): List<MediaEmbedding> =
            map.values.drop(offset).take(limit)
        override suspend fun getPagedAfter(afterPath: String?, limit: Int): List<MediaEmbedding> =
            map.values.sortedBy { it.filePath }.filter { afterPath == null || it.filePath > afterPath }.take(limit)
        override suspend fun getPagedAfterComposite(afterPath: String?, afterSpaceId: String?, limit: Int): List<MediaEmbedding> =
            map.values.sortedWith(compareBy<MediaEmbedding> { it.filePath }.thenBy { it.spaceId })
                .filter { afterPath == null || it.filePath > afterPath || (it.filePath == afterPath && (afterSpaceId == null || it.spaceId > afterSpaceId)) }
                .take(limit)
        override suspend fun getPagedAfterInSpace(spaceId: String, afterPath: String?, limit: Int): List<MediaEmbedding> =
            map.values.filter { it.spaceId == spaceId }.sortedBy { it.filePath }
                .filter { afterPath == null || it.filePath > afterPath }.take(limit)
        override suspend fun getLegacyBackfillPage(legacySpaceId: String, afterPath: String?, limit: Int): List<MediaEmbedding> = emptyList()
        override suspend fun updateLegacyPayloadMetadata(
            filePath: String, legacySpaceId: String, blob: ByteArray, providerId: String,
            modelId: String, dimension: Int, generation: Long, codecId: String, formatVersion: Int,
        ): Int = 0
        override suspend fun getAllFilePaths(): List<String> = map.keys.toList()
        override suspend fun getCount(): Int = map.size
        override suspend fun getCountInSpace(spaceId: String): Int = map.values.count { it.spaceId == spaceId }
        override suspend fun getCountByModelVersion(modelVersion: Int): Int = map.values.count { it.modelVersion == modelVersion }
        override suspend fun deleteByFilePath(filePath: String) { map.remove(filePath) }
        override suspend fun deleteByFilePaths(filePaths: List<String>) { filePaths.forEach { map.remove(it) } }
        override suspend fun deleteByFilePathsInSpace(filePaths: List<String>, spaceId: String) {
            filePaths.forEach { path -> if (map[path]?.spaceId == spaceId) map.remove(path) }
        }
        override suspend fun clearAll() { map.clear() }
        override suspend fun getMissingEmbeddings(limit: Int): List<String> = emptyList()
        override suspend fun getMissingEmbeddingsInSpace(spaceId: String, limit: Int): List<String> = emptyList()
        override suspend fun getDistinctSpaces(): List<String> = map.values.map { it.spaceId }.distinct().sorted()
        override suspend fun getStaleEmbeddings(currentVersion: Int): List<String> = emptyList()
    }
}
