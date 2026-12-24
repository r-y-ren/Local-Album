package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.ExactPagedVectorIndex
import com.renyxin.localalbum.core.search.cosineSimilarityUnitSafe
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultVectorTasteRetrieverTest {

    private class MemoryEmbeddingDao(
        private val rows: MutableList<MediaEmbedding>,
    ) : EmbeddingDao {
        override suspend fun insertEmbedding(embedding: MediaEmbedding) { rows += embedding }
        override suspend fun insertEmbeddings(embeddings: List<MediaEmbedding>) { rows += embeddings }
        override suspend fun getByFilePath(filePath: String): MediaEmbedding? = rows.firstOrNull { it.filePath == filePath }
        override suspend fun getByFilePathInSpace(filePath: String, spaceId: String): MediaEmbedding? =
            rows.firstOrNull { it.filePath == filePath && it.spaceId == spaceId }
        override suspend fun getByFilePathsInSpace(filePaths: List<String>, spaceId: String): List<MediaEmbedding> =
            rows.filter { it.filePath in filePaths && it.spaceId == spaceId }
        @Deprecated("Legacy")
        override suspend fun getAllForLegacyExport(): List<MediaEmbedding> = emptyList()
        override suspend fun getPaged(limit: Int, offset: Int): List<MediaEmbedding> = emptyList()
        override suspend fun getPagedAfter(afterPath: String?, limit: Int): List<MediaEmbedding> = emptyList()
        override suspend fun getPagedAfterComposite(afterPath: String?, afterSpaceId: String?, limit: Int): List<MediaEmbedding> = emptyList()
        override suspend fun getPagedAfterInSpace(spaceId: String, afterPath: String?, limit: Int): List<MediaEmbedding> =
            rows.filter { it.spaceId == spaceId }.sortedBy { it.filePath }.filter { afterPath == null || it.filePath > afterPath }.take(limit)
        override suspend fun getLegacyBackfillPage(legacySpaceId: String, afterPath: String?, limit: Int): List<MediaEmbedding> = emptyList()
        override suspend fun updateLegacyPayloadMetadata(
            filePath: String, legacySpaceId: String, blob: ByteArray, providerId: String,
            modelId: String, dimension: Int, generation: Long, codecId: String, formatVersion: Int,
        ): Int = 0
        override suspend fun getAllFilePaths(): List<String> = emptyList()
        override suspend fun getCount(): Int = rows.size
        override suspend fun getCountInSpace(spaceId: String): Int = rows.count { it.spaceId == spaceId }
        override suspend fun getCountByModelVersion(modelVersion: Int): Int = 0
        override suspend fun deleteByFilePath(filePath: String) = Unit
        override suspend fun deleteByFilePaths(filePaths: List<String>) = Unit
        override suspend fun deleteByFilePathsInSpace(filePaths: List<String>, spaceId: String) = Unit
        override suspend fun clearAll() = Unit
        override suspend fun getMissingEmbeddings(limit: Int): List<String> = emptyList()
        override suspend fun getMissingEmbeddingsInSpace(spaceId: String, limit: Int): List<String> = emptyList()
        override suspend fun getDistinctSpaces(): List<String> = rows.map { it.spaceId }.distinct().sorted()
        override suspend fun getStaleEmbeddings(currentVersion: Int): List<String> = emptyList()
    }

    private fun emb(path: String, vec: FloatArray, spaceId: String = "sp1") = MediaEmbedding(
        filePath = path, embedding = "", modelVersion = 1, spaceId = spaceId,
        dimension = vec.size, embeddingBlob = EmbeddingCodec.encodeQuantized(vec),
        codecId = EmbeddingCodec.CODEC_ID_SQ8,
    )

    private fun retrieverFor(dao: EmbeddingDao) = DefaultVectorTasteRetriever(
        embeddingDao = dao,
        videoSegmentEmbeddingDao = null,
        vectorIndex = CompactQuantizedVectorIndex(
            embeddingDao = dao,
            fallback = ExactPagedVectorIndex(dao, decode = { EmbeddingCodec.decode(it.embeddingBlob!!) }, cosineSimilarity = ::cosineSimilarityUnitSafe),
        ),
    )

    @Test
    fun singleSpace_returnsCalibratedCosine_andMultiInterestClustersRecallBothSides() = runTest {
        val dao = MemoryEmbeddingDao(
            mutableListOf(
                emb("/fav_a1.jpg", floatArrayOf(1f, 0f, 0f, 0f)),
                emb("/fav_a2.jpg", floatArrayOf(0.99f, 0.1f, 0f, 0f)),
                emb("/fav_b1.jpg", floatArrayOf(0f, 0f, 1f, 0f)),
                emb("/fav_b2.jpg", floatArrayOf(0f, 0f, 0.99f, 0.1f)),
                emb("/cand_a.jpg", floatArrayOf(0.97f, 0.24f, 0f, 0f)),
                emb("/cand_b.jpg", floatArrayOf(0f, 0f, 0.97f, 0.24f)),
                emb("/cand_noise.jpg", floatArrayOf(0f, 1f, 0f, 0f)),
            ),
        )
        val resp = retrieverFor(dao).retrieve(
            VectorTasteRequest(
                sessionSeeds = emptyList(),
                longTermSeeds = listOf(
                    WeightedSeed("/fav_a1.jpg", 3.0),
                    WeightedSeed("/fav_a2.jpg", 3.0),
                    WeightedSeed("/fav_b1.jpg", 2.5),
                    WeightedSeed("/fav_b2.jpg", 2.5),
                ),
                dislikedPaths = emptyList(),
                maxFocusClusters = 6,
                excludedPaths = setOf("/fav_a1.jpg", "/fav_a2.jpg", "/fav_b1.jpg", "/fav_b2.jpg"),
            ),
        )
        assertFalse(resp.usedMultiSpaceRrf)
        assertTrue("/cand_a.jpg" in resp.interestSimByPath)
        assertTrue("/cand_b.jpg" in resp.interestSimByPath)
        assertFalse("/cand_noise.jpg" in resp.interestSimByPath)
    }

    @Test
    fun multiSpace_usesNormalizedRrf_withoutRawCosineMixing() = runTest {
        val dao = MemoryEmbeddingDao(
            mutableListOf(
                emb("/seed.jpg", floatArrayOf(1f, 0f, 0f, 0f), "sp1"),
                emb("/both.jpg", floatArrayOf(0.9f, 0.4f, 0f, 0f), "sp1"),
                emb("/only1.jpg", floatArrayOf(0.8f, 0.6f, 0f, 0f), "sp1"),
                emb("/seed.jpg", floatArrayOf(0f, 1f, 0f, 0f), "sp2"),
                emb("/both.jpg", floatArrayOf(0f, 0.9f, 0.4f, 0f), "sp2"),
            ),
        )
        val resp = retrieverFor(dao).retrieve(
            VectorTasteRequest(
                sessionSeeds = listOf(WeightedSeed("/seed.jpg", 2.0)),
                longTermSeeds = emptyList(),
                dislikedPaths = emptyList(),
                maxFocusClusters = 2,
                excludedPaths = setOf("/seed.jpg"),
            ),
        )
        assertTrue(resp.usedMultiSpaceRrf)
        assertEquals(1f, resp.sessionSimByPath["/both.jpg"]!!, 1e-4f)
        assertTrue(resp.sessionSimByPath["/only1.jpg"]!! < resp.sessionSimByPath["/both.jpg"]!!)
    }

    @Test
    fun dislikedSeeds_applySoftNegativePenaltyAbove065() = runTest {
        val dao = MemoryEmbeddingDao(
            mutableListOf(
                emb("/seed.jpg", floatArrayOf(1f, 0f, 0f, 0f)),
                emb("/dislike.jpg", floatArrayOf(0.9f, 0.43f, 0f, 0f)),
                emb("/close_to_dislike.jpg", floatArrayOf(0.89f, 0.45f, 0f, 0f)),
            ),
        )
        val resp = retrieverFor(dao).retrieve(
            VectorTasteRequest(
                sessionSeeds = listOf(WeightedSeed("/seed.jpg", 2.0)),
                longTermSeeds = emptyList(),
                dislikedPaths = listOf("/dislike.jpg"),
                maxFocusClusters = 2,
                excludedPaths = setOf("/seed.jpg", "/dislike.jpg"),
            ),
        )
        val penalty = resp.negativePenaltyByPath["/close_to_dislike.jpg"] ?: 0f
        assertTrue("Expected positive penalty, got $penalty", penalty > 0.3f)
        assertTrue(penalty <= 0.45f)
    }

    @Test
    fun noOpRetriever_returnsEmptyResponse() = runTest {
        val resp = NoOpVectorTasteRetriever.retrieve(
            VectorTasteRequest(emptyList(), emptyList(), emptyList(), maxFocusClusters = 2),
        )
        assertTrue(resp.sessionSimByPath.isEmpty())
        assertTrue(resp.interestSimByPath.isEmpty())
        assertTrue(resp.activeSpaceIds.isEmpty())
    }
}
