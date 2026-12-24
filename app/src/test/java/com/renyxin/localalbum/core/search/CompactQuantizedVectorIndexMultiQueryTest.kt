package com.renyxin.localalbum.core.search

import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentEmbeddingDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentSearchRow
import com.renyxin.localalbum.data.db.dao.VideoSegmentTierRow
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactQuantizedVectorIndexMultiQueryTest {

    private class FakeEmbeddingDao(
        private val rowsBySpace: Map<String, List<MediaEmbedding>>,
    ) : EmbeddingDao {
        override suspend fun insertEmbedding(embedding: MediaEmbedding) = Unit
        override suspend fun insertEmbeddings(embeddings: List<MediaEmbedding>) = Unit
        override suspend fun getByFilePath(filePath: String): MediaEmbedding? =
            rowsBySpace.values.flatten().firstOrNull { it.filePath == filePath }
        override suspend fun getByFilePathInSpace(filePath: String, spaceId: String): MediaEmbedding? =
            rowsBySpace[spaceId]?.firstOrNull { it.filePath == filePath }
        override suspend fun getByFilePathsInSpace(filePaths: List<String>, spaceId: String): List<MediaEmbedding> =
            rowsBySpace[spaceId]?.filter { it.filePath in filePaths }.orEmpty()
        @Deprecated("Legacy")
        override suspend fun getAllForLegacyExport(): List<MediaEmbedding> = emptyList()
        override suspend fun getPaged(limit: Int, offset: Int): List<MediaEmbedding> = emptyList()
        override suspend fun getPagedAfter(afterPath: String?, limit: Int): List<MediaEmbedding> = emptyList()
        override suspend fun getPagedAfterComposite(afterPath: String?, afterSpaceId: String?, limit: Int): List<MediaEmbedding> = emptyList()
        override suspend fun getPagedAfterInSpace(spaceId: String, afterPath: String?, limit: Int): List<MediaEmbedding> =
            rowsBySpace[spaceId].orEmpty()
                .sortedBy { it.filePath }
                .filter { afterPath == null || it.filePath > afterPath }
                .take(limit)
        override suspend fun getLegacyBackfillPage(legacySpaceId: String, afterPath: String?, limit: Int): List<MediaEmbedding> = emptyList()
        override suspend fun updateLegacyPayloadMetadata(
            filePath: String,
            legacySpaceId: String,
            blob: ByteArray,
            providerId: String,
            modelId: String,
            dimension: Int,
            generation: Long,
            codecId: String,
            formatVersion: Int,
        ): Int = 0
        override suspend fun getAllFilePaths(): List<String> = emptyList()
        override suspend fun getCount(): Int = rowsBySpace.values.sumOf { it.size }
        override suspend fun getCountInSpace(spaceId: String): Int = rowsBySpace[spaceId]?.size ?: 0
        override suspend fun getCountByModelVersion(modelVersion: Int): Int = 0
        override suspend fun deleteByFilePath(filePath: String) = Unit
        override suspend fun deleteByFilePaths(filePaths: List<String>) = Unit
        override suspend fun deleteByFilePathsInSpace(filePaths: List<String>, spaceId: String) = Unit
        override suspend fun clearAll() = Unit
        override suspend fun getMissingEmbeddings(limit: Int): List<String> = emptyList()
        override suspend fun getMissingEmbeddingsInSpace(spaceId: String, limit: Int): List<String> = emptyList()
        override suspend fun getDistinctSpaces(): List<String> = rowsBySpace.keys.sorted()
        override suspend fun getStaleEmbeddings(currentVersion: Int): List<String> = emptyList()
    }

    private class FakeVideoSegmentDao(
        private val segmentsBySpace: Map<String, List<VideoSegmentEmbeddingEntity>>,
    ) : VideoSegmentEmbeddingDao {
        override suspend fun insertAll(segments: List<VideoSegmentEmbeddingEntity>) = Unit
        override suspend fun getByFilePathInSpace(filePath: String, spaceId: String): List<VideoSegmentEmbeddingEntity> =
            segmentsBySpace[spaceId].orEmpty().filter { it.filePath == filePath }.sortedBy { it.segmentIndex }
        override suspend fun getCountInSpace(spaceId: String): Int = segmentsBySpace[spaceId]?.size ?: 0
        override suspend fun getSearchRowsPagedAfterInSpace(
            spaceId: String,
            afterPath: String?,
            afterSegment: Int,
            limit: Int,
        ): List<VideoSegmentSearchRow> = segmentsBySpace[spaceId].orEmpty()
            .sortedWith(compareBy<VideoSegmentEmbeddingEntity> { it.filePath }.thenBy { it.segmentIndex })
            .filter {
                afterPath == null || it.filePath > afterPath || (it.filePath == afterPath && it.segmentIndex > afterSegment)
            }
            .take(limit)
            .map { VideoSegmentSearchRow(it.filePath, it.segmentIndex, it.startMs, it.embeddingBlob) }
        override suspend fun getSyncTiersByFilePathsInSpace(filePaths: List<String>, spaceId: String): List<VideoSegmentTierRow> = emptyList()
        override suspend fun getPagedAfterInSpace(
            spaceId: String,
            afterPath: String?,
            afterSegment: Int,
            limit: Int,
        ): List<VideoSegmentEmbeddingEntity> = emptyList()
        override suspend fun getDistinctSpaces(): List<String> = segmentsBySpace.keys.sorted()
        override suspend fun deleteByFilePathInSpace(filePath: String, spaceId: String) = Unit
        override suspend fun deleteByFilePaths(filePaths: List<String>) = Unit
    }

    private fun emb(path: String, vec: FloatArray, spaceId: String = "sp1", blobOverride: ByteArray? = null): MediaEmbedding =
        MediaEmbedding(
            filePath = path,
            embedding = "",
            modelVersion = 1,
            embeddingBlob = blobOverride ?: EmbeddingCodec.encodeQuantized(vec),
            spaceId = spaceId,
            dimension = vec.size,
            codecId = EmbeddingCodec.CODEC_ID_SQ8,
        )

    private fun seg(path: String, idx: Int, startMs: Long, vec: FloatArray, spaceId: String = "sp1"): VideoSegmentEmbeddingEntity =
        VideoSegmentEmbeddingEntity(
            filePath = path,
            segmentIndex = idx,
            startMs = startMs,
            endMs = startMs + 2000L,
            spaceId = spaceId,
            dimension = vec.size,
            embeddingBlob = EmbeddingCodec.encodeQuantized(vec),
        )

    @Test
    fun searchMultiQuery_matchesMultipleSingleQueries_andVideoMaxPooling() = runTest {
        val dao = FakeEmbeddingDao(
            mapOf(
                "sp1" to listOf(
                    emb("/a.jpg", floatArrayOf(1f, 0f, 0f, 0f)),
                    emb("/b.jpg", floatArrayOf(0f, 1f, 0f, 0f)),
                    emb("/c.jpg", floatArrayOf(0.8f, 0.6f, 0f, 0f)),
                ),
            ),
        )
        val vDao = FakeVideoSegmentDao(
            mapOf(
                "sp1" to listOf(
                    seg("/v1.mp4", 0, 0L, floatArrayOf(0f, 0f, 1f, 0f)),
                    seg("/v1.mp4", 1, 5000L, floatArrayOf(0f, 0.99f, 0.14f, 0f)),
                ),
            ),
        )
        val fallback = ExactPagedVectorIndex(dao, decode = { EmbeddingCodec.decode(it.embeddingBlob!!) }, cosineSimilarity = ::cosineSimilarityUnitSafe, videoSegmentEmbeddingDao = vDao)
        val index = CompactQuantizedVectorIndex(dao, fallback, videoSegmentEmbeddingDao = vDao)

        val result = index.searchMultiQuery(
            spaceId = "sp1",
            groups = listOf(
                VectorIndex.MultiQueryGroup("g1", listOf(floatArrayOf(1f, 0f, 0f, 0f)), topK = 5, minSimilarity = 0.2f),
                VectorIndex.MultiQueryGroup("g2", listOf(floatArrayOf(0f, 1f, 0f, 0f)), topK = 5, minSimilarity = 0.2f),
            ),
        )

        assertEquals("/a.jpg", result.hitsByGroup["g1"]!!.first().filePath)
        assertEquals("/b.jpg", result.hitsByGroup["g2"]!!.first().filePath)
        val videoHit = result.hitsByGroup["g2"]!!.first { it.filePath == "/v1.mp4" }
        assertEquals(5000L, videoHit.bestSegmentStartMs)
        assertTrue(videoHit.maxSimilarity > 0.95f)
    }

    @Test
    fun searchMultiQuery_respectsMaxSimilarityCeiling_andNegativePenalty() = runTest {
        val dao = FakeEmbeddingDao(
            mapOf(
                "sp1" to listOf(
                    emb("/exact.jpg", floatArrayOf(1f, 0f, 0f, 0f)),
                    emb("/sweet.jpg", floatArrayOf(0.85f, 0.52f, 0f, 0f)),
                    emb("/bad.jpg", floatArrayOf(0.75f, 0.66f, 0f, 0f)),
                ),
            ),
        )
        val fallback = ExactPagedVectorIndex(dao, decode = { EmbeddingCodec.decode(it.embeddingBlob!!) }, cosineSimilarity = ::cosineSimilarityUnitSafe)
        val index = CompactQuantizedVectorIndex(dao, fallback)

        val result = index.searchMultiQuery(
            spaceId = "sp1",
            groups = listOf(
                VectorIndex.MultiQueryGroup("session", listOf(floatArrayOf(1f, 0f, 0f, 0f)), topK = 5, minSimilarity = 0.22f, maxSimilarity = 0.96f),
            ),
            negativeQueries = listOf(floatArrayOf(0.75f, 0.66f, 0f, 0f)),
            negativeThreshold = 0.65f,
        )
        val paths = result.hitsByGroup["session"]!!.map { it.filePath }
        assertFalse("/exact.jpg" in paths)
        assertTrue("/sweet.jpg" in paths)
        assertTrue((result.negativeMaxSimByPath["/bad.jpg"] ?: 0f) > 0.95f)
    }

    @Test
    fun searchMultiQuery_streamingFallback_matchesCachedMatrix() = runTest {
        val dao = FakeEmbeddingDao(
            mapOf(
                "sp1" to listOf(
                    emb("/a.jpg", floatArrayOf(0.9f, 0.1f, 0f, 0f)),
                    emb("/b.jpg", floatArrayOf(0.2f, 0.9f, 0f, 0f)),
                    emb("/c.jpg", floatArrayOf(0.5f, 0.5f, 0.7f, 0f)),
                ),
            ),
        )
        val fallback = ExactPagedVectorIndex(dao, decode = { EmbeddingCodec.decode(it.embeddingBlob!!) }, cosineSimilarity = ::cosineSimilarityUnitSafe)
        val cachedIdx = CompactQuantizedVectorIndex(dao, fallback)
        val streamIdx = CompactQuantizedVectorIndex(dao, fallback, maxCachedVectors = 0, maxImageMatrixBytes = 0L)

        val groups = listOf(
            VectorIndex.MultiQueryGroup("g", listOf(floatArrayOf(1f, 0f, 0f, 0f)), topK = 3, minSimilarity = 0.1f),
        )
        val rCached = cachedIdx.searchMultiQuery("sp1", groups)
        val rStream = streamIdx.searchMultiQuery("sp1", groups)
        assertEquals(rCached.hitsByGroup["g"]!!.map { it.filePath }, rStream.hitsByGroup["g"]!!.map { it.filePath })
    }

    @Test
    fun searchMultiQuery_isolatesZeroNanNullAndMismatchedVectors() = runTest {
        val dao = FakeEmbeddingDao(
            mapOf(
                "sp1" to listOf(
                    emb("/good.jpg", floatArrayOf(1f, 0f, 0f, 0f)),
                    emb("/zero.jpg", floatArrayOf(0f, 0f, 0f, 0f)),
                    emb("/null.jpg", floatArrayOf(1f, 0f, 0f, 0f)).copy(embeddingBlob = null),
                    emb("/wrongdim.jpg", floatArrayOf(1f, 0f)),
                ),
            ),
        )
        val fallback = ExactPagedVectorIndex(dao, decode = { EmbeddingCodec.decode(it.embeddingBlob!!) }, cosineSimilarity = ::cosineSimilarityUnitSafe)
        val index = CompactQuantizedVectorIndex(dao, fallback)

        val result = index.searchMultiQuery(
            spaceId = "sp1",
            groups = listOf(
                VectorIndex.MultiQueryGroup(
                    "g",
                    listOf(floatArrayOf(Float.NaN, 0f, 0f, 0f), floatArrayOf(0f, 0f, 0f, 0f), floatArrayOf(1f, 0f, 0f, 0f)),
                    topK = 5,
                    minSimilarity = 0.2f,
                ),
            ),
            negativeQueries = listOf(floatArrayOf(Float.POSITIVE_INFINITY, 0f, 0f, 0f)),
        )
        assertEquals(listOf("/good.jpg"), result.hitsByGroup["g"]!!.map { it.filePath })
        assertTrue(result.negativeMaxSimByPath.isEmpty())
    }
}
