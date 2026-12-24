package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.core.analysis.RecommendationPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationQuadrantPolicyTest {

    @Test
    fun resolve_centerReturnsBalancedDefaults() {
        val p = RecommendationQuadrantPolicy.resolve(0f, 0f)
        assertEquals(0f, p.x, 1e-5f)
        assertEquals(0f, p.y, 1e-5f)
        assertEquals(0.375f, p.exploreRatio, 1e-4f)
        assertEquals(0.405f, p.wTaste, 1e-4f)
        assertEquals(0.335f, p.wExplore, 1e-4f)
        assertEquals(0.20f, p.wQuality, 1e-4f)
        assertEquals(0.70f, p.mmrLambda, 1e-4f)
        assertEquals(6, p.maxFocusClusters)
        assertEquals(2, p.maxConsecutiveDir)
        assertEquals(1.5f, p.ucbExplorationC, 1e-4f)
        assertEquals(QuadrantMood.BALANCED, p.mood)
    }

    @Test
    fun resolve_cornersAndClampingMatchSpec() {
        val topLeft = RecommendationQuadrantPolicy.resolve(-2f, 2f)
        assertEquals(-1f, topLeft.x, 1e-5f)
        assertEquals(1f, topLeft.y, 1e-5f)
        assertEquals(0.10f, topLeft.exploreRatio, 1e-4f)
        assertEquals(0.60f, topLeft.wTaste, 1e-4f)
        assertEquals(0.12f, topLeft.wExplore, 1e-4f)
        assertEquals(0.88f, topLeft.mmrLambda, 1e-4f)
        assertEquals(1, topLeft.maxFocusClusters)
        assertEquals(4, topLeft.maxConsecutiveDir)
        assertEquals(QuadrantMood.DEEP_IMMERSION, topLeft.mood)

        val topRight = RecommendationQuadrantPolicy.resolve(1f, 1f)
        assertEquals(0.65f, topRight.exploreRatio, 1e-4f)
        assertEquals(QuadrantMood.THEME_BLINDBOX, topRight.mood)

        val bottomLeft = RecommendationQuadrantPolicy.resolve(-1f, -1f)
        assertEquals(0.52f, bottomLeft.mmrLambda, 1e-4f)
        assertEquals(1, bottomLeft.maxConsecutiveDir)
        assertEquals(6, bottomLeft.maxFocusClusters)
        assertEquals(QuadrantMood.TASTE_MIX, bottomLeft.mood)

        val bottomRight = RecommendationQuadrantPolicy.resolve(1f, -1f)
        assertEquals(QuadrantMood.LIBRARY_ROAM, bottomRight.mood)
        assertEquals(1, bottomRight.maxConsecutiveDir)

        val nanSafe = RecommendationQuadrantPolicy.resolve(Float.NaN, Float.POSITIVE_INFINITY)
        assertEquals(0f, nanSafe.x, 1e-5f)
        assertEquals(0f, nanSafe.y, 1e-5f)
        assertEquals(QuadrantMood.BALANCED, nanSafe.mood)
    }

    @Test
    fun resolve_parametersAreMonotonicAlongAxes() {
        val steps = listOf(-1f, -0.5f, 0f, 0.5f, 1f)
        for (i in 0 until steps.lastIndex) {
            val a = RecommendationQuadrantPolicy.resolve(steps[i], 0f)
            val b = RecommendationQuadrantPolicy.resolve(steps[i + 1], 0f)
            assertTrue(b.exploreRatio > a.exploreRatio)
            assertTrue(b.wTaste < a.wTaste)
            assertTrue(b.wExplore > a.wExplore)
            assertTrue(b.ucbExplorationC > a.ucbExplorationC)

            val ya = RecommendationQuadrantPolicy.resolve(0f, steps[i])
            val yb = RecommendationQuadrantPolicy.resolve(0f, steps[i + 1])
            assertTrue(yb.mmrLambda > ya.mmrLambda)
            assertTrue(yb.maxConsecutiveDir >= ya.maxConsecutiveDir)
        }
    }

    @Test
    fun fromLegacyPreference_mapsAllEnumEntries() {
        assertEquals(0f to 0f, RecommendationQuadrantPolicy.fromLegacyPreference(RecommendationPreference.BALANCED))
        assertEquals(-0.3f to 0.2f, RecommendationQuadrantPolicy.fromLegacyPreference(RecommendationPreference.QUALITY))
        assertEquals(-0.8f to -0.2f, RecommendationQuadrantPolicy.fromLegacyPreference(RecommendationPreference.FAVORITES))
        assertEquals(0.4f to -0.3f, RecommendationQuadrantPolicy.fromLegacyPreference(RecommendationPreference.MEMORIES))
        assertEquals(-0.2f to 0.4f, RecommendationQuadrantPolicy.fromLegacyPreference(RecommendationPreference.RECENT))
    }

    @Test
    fun discoveryMediaFilter_roundTripsPersistedValues() {
        assertEquals(DiscoveryMediaFilter.ALL, DiscoveryMediaFilter.fromPersistedValue(0))
        assertEquals(DiscoveryMediaFilter.PHOTO, DiscoveryMediaFilter.fromPersistedValue(1))
        assertEquals(DiscoveryMediaFilter.VIDEO, DiscoveryMediaFilter.fromPersistedValue(2))
        assertEquals(DiscoveryMediaFilter.ALL, DiscoveryMediaFilter.fromPersistedValue(99))
    }
}
