package com.renyxin.localalbum.core.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimilarPhotoGrouperTest {

    @Test
    fun `groups burst shots and picks highest quality and resolution as recommended keep`() {
        val baseTime = 1_700_000_000_000L
        val candidates = listOf(
            SimilarPhotoGrouper.Candidate(
                filePath = "/dcim/burst_1.jpg",
                capturedAtMs = baseTime,
                fileSize = 2_000_000L,
                width = 4000,
                height = 3000,
                qualityScore = 0.55f,
                modifiedAtMs = baseTime,
                embedding = floatArrayOf(1f, 0.05f, 0f, 0f),
            ),
            SimilarPhotoGrouper.Candidate(
                filePath = "/dcim/burst_2_sharp.jpg",
                capturedAtMs = baseTime + 2_000L,
                fileSize = 2_400_000L,
                width = 4000,
                height = 3000,
                qualityScore = 0.92f,
                modifiedAtMs = baseTime + 2_000L,
                embedding = floatArrayOf(1f, 0.04f, 0f, 0f),
            ),
            SimilarPhotoGrouper.Candidate(
                filePath = "/dcim/unrelated.jpg",
                capturedAtMs = baseTime + 3_000L,
                fileSize = 3_000_000L,
                width = 4000,
                height = 3000,
                qualityScore = 0.8f,
                modifiedAtMs = baseTime + 3_000L,
                embedding = floatArrayOf(0f, 0f, 1f, 0f),
            ),
        )

        val groups = SimilarPhotoGrouper.group(candidates)
        assertEquals(1, groups.size)
        val group = groups.single()
        assertTrue(group.isBurst)
        assertEquals(2, group.filePaths.size)
        assertEquals("/dcim/burst_2_sharp.jpg", group.recommendedKeepPath)
        assertEquals(listOf("/dcim/burst_1.jpg"), group.recommendedDeletePaths)
    }

    @Test
    fun `detects cross-time near-duplicates with high visual similarity`() {
        val t1 = 1_700_000_000_000L
        val t2 = t1 + 10L * 24 * 3600 * 1000L // 10 days apart
        val candidates = listOf(
            SimilarPhotoGrouper.Candidate(
                filePath = "/art/lowres.jpg",
                capturedAtMs = t1,
                fileSize = 300_000L,
                width = 800,
                height = 1200,
                qualityScore = 0.6f,
                modifiedAtMs = t1,
                embedding = floatArrayOf(0.8f, 0.6f, 0f, 0f),
            ),
            SimilarPhotoGrouper.Candidate(
                filePath = "/art/original.png",
                capturedAtMs = t2,
                fileSize = 4_500_000L,
                width = 2400,
                height = 3600,
                qualityScore = 0.85f,
                modifiedAtMs = t2,
                embedding = floatArrayOf(0.805f, 0.593f, 0f, 0f),
            ),
        )
        val groups = SimilarPhotoGrouper.group(candidates)
        assertEquals(1, groups.size)
        assertEquals(false, groups.single().isBurst)
        assertEquals("/art/original.png", groups.single().recommendedKeepPath)
    }
}
