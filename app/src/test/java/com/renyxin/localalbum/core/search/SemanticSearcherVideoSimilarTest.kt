package com.renyxin.localalbum.core.search

import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentEmbeddingDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentSearchRow
import com.renyxin.localalbum.data.db.dao.VideoSegmentTierRow
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticSearcherVideoSimilarTest {

    private class MemoryEmbeddingDao(
        private val rows: List<MediaEmbedding>,
    ) : EmbeddingDao {
        override suspend fun insertEmbedding(embedding: MediaEmbedding) = Unit
        override suspend fun insertEmbeddings(embeddings: List<MediaEmbedding>) = Unit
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

    private class MemoryVideoSegmentDao(
        private val segs: List<VideoSegmentEmbeddingEntity>,
    ) : VideoSegmentEmbeddingDao {
        override suspend fun insertAll(segments: List<VideoSegmentEmbeddingEntity>) = Unit
        override suspend fun getByFilePathInSpace(filePath: String, spaceId: String): List<VideoSegmentEmbeddingEntity> =
            segs.filter { it.filePath == filePath && it.spaceId == spaceId }.sortedBy { it.segmentIndex }
        override suspend fun getCountInSpace(spaceId: String): Int = segs.count { it.spaceId == spaceId }
        override suspend fun getSearchRowsPagedAfterInSpace(
            spaceId: String, afterPath: String?, afterSegment: Int, limit: Int,
        ): List<VideoSegmentSearchRow> = segs.filter { it.spaceId == spaceId }
            .sortedWith(compareBy<VideoSegmentEmbeddingEntity> { it.filePath }.thenBy { it.segmentIndex })
            .filter { afterPath == null || it.filePath > afterPath || (it.filePath == afterPath && it.segmentIndex > afterSegment) }
            .take(limit)
            .map { VideoSegmentSearchRow(it.filePath, it.segmentIndex, it.startMs, it.embeddingBlob) }
        override suspend fun getSyncTiersByFilePathsInSpace(filePaths: List<String>, spaceId: String): List<VideoSegmentTierRow> = emptyList()
        override suspend fun getPagedAfterInSpace(
            spaceId: String, afterPath: String?, afterSegment: Int, limit: Int,
        ): List<VideoSegmentEmbeddingEntity> = emptyList()
        override suspend fun getDistinctSpaces(): List<String> = segs.map { it.spaceId }.distinct().sorted()
        override suspend fun deleteByFilePathInSpace(filePath: String, spaceId: String) = Unit
        override suspend fun deleteByFilePaths(filePaths: List<String>) = Unit
    }

    private fun emb(path: String, vec: FloatArray) = MediaEmbedding(
        filePath = path, embedding = "", modelVersion = 1, spaceId = "sp1",
        dimension = vec.size, embeddingBlob = EmbeddingCodec.encodeQuantized(vec),
        codecId = EmbeddingCodec.CODEC_ID_SQ8,
    )

    private fun seg(path: String, idx: Int, vec: FloatArray) = VideoSegmentEmbeddingEntity(
        filePath = path, segmentIndex = idx, startMs = idx * 1000L, endMs = (idx + 1) * 1000L,
        spaceId = "sp1", dimension = vec.size, embeddingBlob = EmbeddingCodec.encodeQuantized(vec),
    )

    @Test
    fun extractRepresentativeVideoVectors_returnsMeanForShort_andThreeRepsForLongVideo() = runTest {
        val dao = MemoryVideoSegmentDao(
            listOf(
                seg("/short.mp4", 0, floatArrayOf(1f, 0f, 0f, 0f)),
                seg("/short.mp4", 1, floatArrayOf(0f, 1f, 0f, 0f)),
                seg("/long.mp4", 0, floatArrayOf(1f, 0f, 0f, 0f)),
                seg("/long.mp4", 1, floatArrayOf(0.5f, 0.5f, 0f, 0f)),
                seg("/long.mp4", 2, floatArrayOf(0f, 1f, 0f, 0f)),
                seg("/long.mp4", 3, floatArrayOf(0f, 0f, 1f, 0f)),
                seg("/long.mp4", 4, floatArrayOf(0f, 0f, 0f, 1f)),
            ),
        )
        val shortReps = SemanticSearcher.extractRepresentativeVideoVectors(dao, "/short.mp4", "sp1")
        assertEquals(1, shortReps.size)
        assertTrue(shortReps[0][0] > 0.6f && shortReps[0][1] > 0.6f)

        val longReps = SemanticSearcher.extractRepresentativeVideoVectors(dao, "/long.mp4", "sp1")
        assertEquals(3, longReps.size)
        assertTrue(longReps[0][0] > 0.9f)
        assertTrue(longReps[1][1] > 0.9f)
        assertTrue(longReps[2][3] > 0.9f)
    }

    @Test
    fun findSimilarFromPersistedVectors_worksWithoutProvider_forImageAndVideoSeeds() = runTest {
        val embDao = MemoryEmbeddingDao(
            listOf(
                emb("/img_a.jpg", floatArrayOf(1f, 0f, 0f, 0f)),
                emb("/img_b.jpg", floatArrayOf(0.95f, 0.31f, 0f, 0f)),
                emb("/img_other.jpg", floatArrayOf(0f, 0f, 0f, 1f)),
            ),
        )
        val vidDao = MemoryVideoSegmentDao(
            listOf(
                seg("/vid_seed.mp4", 0, floatArrayOf(0.98f, 0.2f, 0f, 0f)),
            ),
        )
        val imgResults = SemanticSearcher.findSimilarFromPersistedVectors(embDao, vidDao, "/img_a.jpg", topK = 5)
        assertTrue(imgResults.any { it.filePath == "/img_b.jpg" })
        assertTrue(imgResults.any { it.filePath == "/vid_seed.mp4" })

        val vidResults = SemanticSearcher.findSimilarFromPersistedVectors(embDao, vidDao, "/vid_seed.mp4", topK = 5)
        assertEquals("/img_b.jpg", vidResults.first().filePath)
        assertTrue(vidResults.none { it.filePath == "/vid_seed.mp4" })
    }
}
