package com.renyxin.localalbum.core.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SphericalKMeansTest {

    @Test
    fun `separates orthogonal semantic clusters deterministically`() {
        val items = buildList {
            for (i in 0 until 8) {
                add("/beach_$i.jpg" to floatArrayOf(1f, 0.02f * i, 0f, 0f))
            }
            for (i in 0 until 6) {
                add("/anime_$i.png" to floatArrayOf(0f, 1f, 0.02f * i, 0f))
            }
            for (i in 0 until 7) {
                add("/food_$i.jpg" to floatArrayOf(0f, 0f, 1f, 0.02f * i))
            }
        }

        val run1 = SphericalKMeans.cluster(items, k = 3)
        val run2 = SphericalKMeans.cluster(items, k = 3)

        assertEquals(3, run1.size)
        assertEquals(
            run1.map { c -> c.members.map { it.id } },
            run2.map { c -> c.members.map { it.id } },
        )
        // Each cluster should contain homogeneous prefixes
        val prefixSets = run1.map { c ->
            c.members.map { it.id.substringBefore("_") }.toSet()
        }
        assertTrue("Expected pure clusters, got: $prefixSets", prefixSets.all { it.size == 1 })
        assertEquals(setOf("/beach", "/anime", "/food"), prefixSets.map { it.single() }.toSet())
    }

    @Test
    fun `recommendedK adapts smoothly within bounds`() {
        assertEquals(0, SphericalKMeans.recommendedK(0))
        assertEquals(1, SphericalKMeans.recommendedK(1))
        assertEquals(2, SphericalKMeans.recommendedK(40, maxClusters = 8))
        assertEquals(8, SphericalKMeans.recommendedK(5_000, maxClusters = 8))
    }
}
