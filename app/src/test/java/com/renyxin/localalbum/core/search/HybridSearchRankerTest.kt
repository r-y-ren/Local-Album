package com.renyxin.localalbum.core.search

import com.renyxin.localalbum.core.analysis.SemanticSearchStrictness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridSearchRankerTest {

    @Test
    fun `items matched by both semantic and keyword rank at the top`() {
        val semantic = listOf(
            "/a.jpg" to 0.42f,
            "/both.jpg" to 0.38f,
            "/b.jpg" to 0.35f,
        )
        val keyword = listOf(
            "/kw1.jpg",
            "/both.jpg",
            "/kw2.jpg",
        )
        val fused = HybridSearchRanker.fuse(semanticHits = semantic, keywordPaths = keyword)
        assertEquals("/both.jpg", fused.first().filePath)
        assertTrue(fused.first().matchedKeyword)
        assertEquals(SearchMatchTier.HIGH, fused.first().tier)
        assertEquals(SearchMatchSource.VISUAL_AND_TEXT, fused.first().matchSource)
        assertEquals(0.38f, fused.first().semanticSimilarity!!, 0.001f)
        assertTrue(fused.first().displayScore > 0.45f)
    }

    @Test
    fun `works smoothly when only keyword results exist`() {
        val fused = HybridSearchRanker.fuse(
            semanticHits = emptyList(),
            keywordPaths = listOf("/doc1.png", "/doc2.png"),
        )
        assertEquals(listOf("/doc1.png", "/doc2.png"), fused.map { it.filePath })
        assertTrue(fused.all { it.matchedKeyword && it.semanticSimilarity == null })
        assertTrue(fused.all { it.tier == SearchMatchTier.HIGH && it.matchSource == SearchMatchSource.TEXT_ONLY })
    }

    @Test
    fun `respects limit and deduplicates paths`() {
        val fused = HybridSearchRanker.fuse(
            semanticHits = listOf("/a.jpg" to 0.5f, "/a.jpg" to 0.4f, "/b.jpg" to 0.3f),
            keywordPaths = listOf("/c.jpg", "/c.jpg", "/d.jpg"),
            limit = 3,
        )
        assertEquals(3, fused.size)
        assertEquals(3, fused.map { it.filePath }.toSet().size)
    }

    @Test
    fun `sparse real hits isolate into HIGH while background tail moves to EXTENDED`() {
        val strong = listOf(
            "/hit_1.jpg" to 0.33f,
            "/hit_2.jpg" to 0.31f,
            "/hit_3.jpg" to 0.30f,
            "/hit_4.jpg" to 0.29f,
        )
        val noise = (1..80).map { i ->
            "/noise_$i.jpg" to (0.18f - (i % 10) * 0.003f)
        }
        val fused = HybridSearchRanker.fuse(
            semanticHits = strong + noise,
            keywordPaths = emptyList(),
            limit = 400,
            tierPolicy = HybridSearchRanker.AdaptiveTierPolicy.forStrictness(SemanticSearchStrictness.STANDARD),
        )
        val highPaths = fused.filter { it.tier == SearchMatchTier.HIGH }.map { it.filePath }
        val extendedCount = fused.count { it.tier == SearchMatchTier.EXTENDED }
        assertEquals(listOf("/hit_1.jpg", "/hit_2.jpg", "/hit_3.jpg", "/hit_4.jpg"), highPaths)
        assertTrue("Noise tail should be demoted to EXTENDED, got $extendedCount", extendedCount >= 75)
    }

    @Test
    fun `dense relevant cluster scales well beyond old 50 item cap`() {
        val denseCluster = (1..80).map { i ->
            "/sunset_$i.jpg" to (0.34f - i * 0.0008f) // 0.3392 .. 0.276
        }
        val background = (1..120).map { i ->
            "/bg_$i.jpg" to (0.17f - (i % 8) * 0.002f)
        }
        val fused = HybridSearchRanker.fuse(
            semanticHits = denseCluster + background,
            keywordPaths = emptyList(),
            limit = 400,
            tierPolicy = HybridSearchRanker.AdaptiveTierPolicy.forStrictness(SemanticSearchStrictness.STANDARD),
        )
        val primaryCount = fused.count { it.tier != SearchMatchTier.EXTENDED }
        assertTrue("Expected > 50 primary results for dense sunset cluster, got $primaryCount", primaryCount > 50)
        assertEquals(200, fused.size)
    }

    @Test
    fun `flat weak noise distribution assigns zero items to HIGH tier`() {
        val flatNoise = (1..60).map { i ->
            "/flat_$i.jpg" to (0.155f - i * 0.0003f)
        }
        val fused = HybridSearchRanker.fuse(
            semanticHits = flatNoise,
            keywordPaths = emptyList(),
            limit = 100,
            tierPolicy = HybridSearchRanker.AdaptiveTierPolicy.forStrictness(SemanticSearchStrictness.STANDARD),
        )
        assertTrue(
            "Flat weak distribution must not claim HIGH matches",
            fused.none { it.tier == SearchMatchTier.HIGH },
        )
    }

    @Test
    fun `keyword-only hits do not hijack HIGH tier or show inflated 85 percent scores when visual hits exist`() {
        val visual = (1..25).map { i ->
            "/vis_$i.jpg" to (0.34f - i * 0.004f)
        }
        val keyword = listOf("/kw_only_1.jpg", "/kw_only_2.jpg", "/vis_2.jpg")
        val fused = HybridSearchRanker.fuse(
            semanticHits = visual,
            keywordPaths = keyword,
            limit = 100,
        )
        // Dual hit ranks #1 in HIGH
        assertEquals("/vis_2.jpg", fused.first().filePath)
        assertEquals(SearchMatchTier.HIGH, fused.first().tier)
        // Keyword-only hits stay out of HIGH and never get inflated >0.40 score
        val kwOnly1 = fused.first { it.filePath == "/kw_only_1.jpg" }
        assertEquals(SearchMatchSource.TEXT_ONLY, kwOnly1.matchSource)
        assertFalse(kwOnly1.tier == SearchMatchTier.HIGH)
        assertTrue("Keyword-only displayScore should not inflate to 0.85, got ${kwOnly1.displayScore}", kwOnly1.displayScore <= 0.36f)
        // All HIGH tier items precede RELATED and EXTENDED
        val tierOrdinals = fused.map { it.tier.ordinal }
        assertEquals(tierOrdinals.sorted(), tierOrdinals)
    }
}
