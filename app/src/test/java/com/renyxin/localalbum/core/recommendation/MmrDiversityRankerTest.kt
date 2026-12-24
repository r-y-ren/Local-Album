package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.core.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MmrDiversityRankerTest {

    private val ranker = MmrDiversityRanker()

    private fun cand(
        path: String,
        dir: String = "/d1",
        type: MediaType = MediaType.IMAGE,
        hash: Long = 0L,
        scene: String? = null,
        score: Double = 0.8,
        explore: Boolean = false,
    ) = ScoredCandidate(
        filePath = path,
        parentPath = dir,
        mediaType = type,
        perceptualHash = hash,
        sceneType = scene,
        userTagIds = emptySet(),
        score = score,
        isExploration = explore,
        sourceChannel = if (explore) "explore" else "taste",
    )

    @Test
    fun collapseBursts_keepsHighestScoreWithinHamming6_inSameDirectoryOnly() {
        val out = ranker.collapseBursts(
            listOf(
                cand("/d1/low.jpg", "/d1", hash = 0b1111_0000L, score = 0.5),
                cand("/d1/best.jpg", "/d1", hash = 0b1111_0011L, score = 0.9), // hamming = 2
                cand("/d2/other_dir.jpg", "/d2", hash = 0b1111_0000L, score = 0.4), // different dir kept
                cand("/d1/far.jpg", "/d1", hash = 0b1111_1111_0000_1100L, score = 0.6), // hamming > 6
            ),
        )
        val paths = out.map { it.filePath }.toSet()
        assertEquals(setOf("/d1/best.jpg", "/d2/other_dir.jpg", "/d1/far.jpg"), paths)
    }

    @Test
    fun mmr_lowLambdaScattersSimilarItems_highLambdaClustersThem() {
        val items = listOf(
            cand("/a1.jpg", "/a", scene = "cat", score = 0.95),
            cand("/a2.jpg", "/b", scene = "cat", score = 0.93),
            cand("/a3.jpg", "/c", scene = "cat", score = 0.91),
            cand("/b1.jpg", "/d", scene = "mountain", score = 0.80),
        )
        val simFn: (ScoredCandidate, ScoredCandidate) -> Float = { x, y ->
            if (x.sceneType == y.sceneType) 0.95f else 0.05f
        }
        val diverse = ranker.rank(
            items,
            RecommendationQuadrantPolicy.resolve(-1f, -1f), // low mmrLambda = 0.52
            pageSize = 2,
            similarityFn = simFn,
        )
        assertEquals("mountain", diverse[1].sceneType)

        val focused = ranker.rank(
            items,
            RecommendationQuadrantPolicy.resolve(-1f, 1f), // high mmrLambda = 0.88
            pageSize = 2,
            similarityFn = simFn,
        )
        assertEquals("cat", focused[1].sceneType)
    }

    @Test
    fun mmr_enforcesMaxConsecutiveDirectoryCap_withRelaxationFallback() {
        val items = listOf(
            cand("/a/1.jpg", "/a", score = 0.99),
            cand("/a/2.jpg", "/a", score = 0.98),
            cand("/a/3.jpg", "/a", score = 0.97),
            cand("/b/1.jpg", "/b", score = 0.70),
        )
        val ranked = ranker.rank(
            items,
            RecommendationQuadrantPolicy.resolve(0f, -1f), // maxConsecutiveDir = 1
            pageSize = 4,
            similarityFn = { _, _ -> 0f },
        )
        assertEquals("/a", ranked[0].parentPath)
        assertEquals("/b", ranked[1].parentPath)
        assertEquals(4, ranked.size) // relaxed fallback still returns remaining
    }

    @Test
    fun mmr_interleavesVideosEvenly_whenFilterIsAll() {
        val photos = (1..16).map { cand("/p$it/img.jpg", "/p$it", MediaType.IMAGE, score = 0.9 - it * 0.01) }
        val videos = (1..4).map { cand("/v$it/clip.mp4", "/v$it", MediaType.VIDEO, score = 0.5) }
        val ranked = ranker.rank(
            photos + videos,
            RecommendationQuadrantPolicy.resolve(0f, 0f),
            pageSize = 20,
            videoInterleaveRatio = 0.20f,
            mediaFilter = DiscoveryMediaFilter.ALL,
            similarityFn = { _, _ -> 0f },
        )
        val videoIndices = ranked.mapIndexedNotNull { idx, c -> if (c.mediaType == MediaType.VIDEO) idx else null }
        assertEquals(4, videoIndices.size)
        // Not all bunched in first 5 or last 5
        assertTrue("Expected spread videos, got $videoIndices", videoIndices.first() >= 2 && videoIndices.last() >= 14)
    }
}
