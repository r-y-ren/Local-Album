package com.renyxin.localalbum.core.plugin.capability.builtin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipZeroShotTaxonomyTest {

    private fun buildSyntheticAnchors(): Map<String, FloatArray> {
        val prompts = ClipZeroShotTaxonomy.orderedPrompts()
        val dim = prompts.size
        return prompts.mapIndexed { idx, (key, _) ->
            val vec = FloatArray(dim)
            vec[idx] = 1f
            key to vec
        }.toMap()
    }

    @Test
    fun `classifies illustration and anime embedding cleanly`() {
        val anchors = buildSyntheticAnchors()
        val dim = anchors.values.first().size
        val imgVec = FloatArray(dim)
        val illuAnchor = anchors.getValue("domain:illustration")
        val animeAnchor = anchors.getValue("tag:anime")
        val fantasyAnchor = anchors.getValue("tag:fantasy")
        for (i in 0 until dim) {
            imgVec[i] = 0.65f * illuAnchor[i] + 0.55f * animeAnchor[i] + 0.35f * fantasyAnchor[i]
        }

        val result = ClipZeroShotTaxonomy.classifyEmbedding(imgVec, anchors)
        assertNotNull(result)
        assertEquals("illustration", result!!.mediaDomain)
        assertEquals("anime", result.topSceneLabel)
        assertTrue(result.topTags.contains("anime"))
        assertTrue(result.topTags.contains("fantasy"))
    }

    @Test
    fun `generates readable Chinese cluster titles from centroid`() {
        val anchors = buildSyntheticAnchors()
        val dim = anchors.values.first().size
        val centroid = FloatArray(dim)
        val beachAnchor = anchors.getValue("tag:beach")
        val sunsetAnchor = anchors.getValue("tag:sunset")
        for (i in 0 until dim) {
            centroid[i] = 0.715f * beachAnchor[i] + 0.700f * sunsetAnchor[i]
        }

        val title = ClipZeroShotTaxonomy.bestClusterTitle(centroid, anchors, fallbackIndex = 0)
        assertTrue("Expected beach/sunset title, got: $title", title.contains("海滩") && title.contains("日落"))
    }
}
