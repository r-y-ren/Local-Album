package com.renyxin.localalbum.core.search

import org.junit.Assert.assertEquals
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
}
