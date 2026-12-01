package com.renyxin.localalbum.core.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FacePrototypePolicyTest {
    @Test
    fun `nearest prototype matches cosine threshold`() {
        val prototypes = listOf(
            FacePrototypePolicy.Prototype(0, floatArrayOf(1f, 0f), 2),
            FacePrototypePolicy.Prototype(1, floatArrayOf(0f, 1f), 1),
        )
        val nearest = requireNotNull(FacePrototypePolicy.nearest(floatArrayOf(0.99f, 0.01f), prototypes))
        assertEquals(0, nearest.first.index)
        assertTrue(nearest.second <= FacePrototypePolicy.MATCH_EPS)
    }

    @Test
    fun `matching sample updates weighted prototype without adding slot`() {
        val current = listOf(FacePrototypePolicy.Prototype(0, floatArrayOf(1f, 0f), 3))
        val result = FacePrototypePolicy.update(floatArrayOf(0.98f, 0.02f), current)
        assertTrue(result.accepted)
        assertEquals(1, result.prototypes.size)
        assertEquals(4, result.prototypes.single().sampleCount)
    }

    @Test
    fun `diverse samples never exceed three prototypes`() {
        var current = emptyList<FacePrototypePolicy.Prototype>()
        listOf(
            floatArrayOf(1f, 0f, 0f, 0f),
            floatArrayOf(0f, 1f, 0f, 0f),
            floatArrayOf(0f, 0f, 1f, 0f),
            floatArrayOf(0f, 0f, 0f, 1f),
        ).forEach { current = FacePrototypePolicy.update(it, current).prototypes }
        assertEquals(FacePrototypePolicy.MAX_PROTOTYPES_PER_CLUSTER, current.size)
    }

    @Test
    fun `full distant cluster rejects sample instead of poisoning prototype`() {
        val current = listOf(
            FacePrototypePolicy.Prototype(0, floatArrayOf(1f, 0f, 0f, 0f), 1),
            FacePrototypePolicy.Prototype(1, floatArrayOf(0f, 1f, 0f, 0f), 1),
            FacePrototypePolicy.Prototype(2, floatArrayOf(0f, 0f, 1f, 0f), 1),
        )
        val result = FacePrototypePolicy.update(floatArrayOf(0f, 0f, 0f, 1f), current)
        assertFalse(result.accepted)
        assertEquals(current, result.prototypes)
    }

    @Test
    fun `update rejects dimension-mismatched sample without wiping existing prototypes`() {
        val current = listOf(
            FacePrototypePolicy.Prototype(0, floatArrayOf(1f, 0f, 0f, 0f), 5),
            FacePrototypePolicy.Prototype(1, floatArrayOf(0f, 1f, 0f, 0f), 3),
        )
        val mismatched = floatArrayOf(1f, 0f)

        val result = FacePrototypePolicy.update(mismatched, current)

        assertFalse(result.accepted)
        assertEquals(null, result.updatedIndex)
        assertEquals(current, result.prototypes)
    }

    @Test
    fun `update rejects zero-norm empty NaN and Infinity samples when empty or partially filled`() {
        val invalidSamples = listOf(
            floatArrayOf(),
            floatArrayOf(0f, 0f, 0f, 0f),
            floatArrayOf(Float.NaN, 1f, 0f, 0f),
            floatArrayOf(Float.POSITIVE_INFINITY, 0f, 0f, 0f),
            floatArrayOf(0f, Float.NEGATIVE_INFINITY, 0f, 0f),
        )
        val existing = listOf(
            FacePrototypePolicy.Prototype(0, floatArrayOf(1f, 0f, 0f, 0f), 2),
        )
        for (sample in invalidSamples) {
            val fromEmpty = FacePrototypePolicy.update(sample, emptyList())
            assertFalse(fromEmpty.accepted)
            assertEquals(null, fromEmpty.updatedIndex)
            assertTrue(fromEmpty.prototypes.isEmpty())

            val fromExisting = FacePrototypePolicy.update(sample, existing)
            assertFalse(fromExisting.accepted)
            assertEquals(null, fromExisting.updatedIndex)
            assertEquals(existing, fromExisting.prototypes)
        }
    }

    @Test
    fun `nearest skips invalid or mismatched prototypes and breaks ties deterministically by lowest index`() {
        val prototypes = listOf(
            FacePrototypePolicy.Prototype(2, floatArrayOf(1f, 0f, 0f), 1),
            FacePrototypePolicy.Prototype(0, floatArrayOf(1f, 0f, 0f), 1),
            FacePrototypePolicy.Prototype(1, floatArrayOf(0f, 0f, 0f), 1), // invalid zero-norm
        )
        val match = requireNotNull(FacePrototypePolicy.nearest(floatArrayOf(1f, 0f, 0f), prototypes))
        assertEquals(0, match.first.index)
        assertEquals(0f, match.second, 1e-5f)

        assertEquals(null, FacePrototypePolicy.nearest(floatArrayOf(0f, 0f, 0f), prototypes))
        assertEquals(null, FacePrototypePolicy.nearest(floatArrayOf(Float.NaN, 1f, 0f), prototypes))
    }

    @Test
    fun `weightedMean normalizes unnormalized sample so large magnitude does not skew prototype`() {
        val existing = listOf(FacePrototypePolicy.Prototype(0, floatArrayOf(1f, 0f), 10))
        // Cosine distance between (1,0) and (0.95, 0.31225) is 0.05 <= MATCH_EPS.
        val unitSample = floatArrayOf(0.95f, 0.3122499f)
        val scaledSample = floatArrayOf(unitSample[0] * 100f, unitSample[1] * 100f)

        val unitUpdate = FacePrototypePolicy.update(unitSample, existing).prototypes.single().embedding
        val scaledUpdate = FacePrototypePolicy.update(scaledSample, existing).prototypes.single().embedding

        assertEquals(unitUpdate[0], scaledUpdate[0], 1e-5f)
        assertEquals(unitUpdate[1], scaledUpdate[1], 1e-5f)
    }

    @Test
    fun `cosineDistance returns 2f for invalid inputs and avoids overflow on large magnitudes`() {
        assertEquals(2f, FacePrototypePolicy.cosineDistance(floatArrayOf(), floatArrayOf()), 0f)
        assertEquals(2f, FacePrototypePolicy.cosineDistance(floatArrayOf(Float.NaN, 1f), floatArrayOf(1f, 0f)), 0f)
        assertEquals(2f, FacePrototypePolicy.cosineDistance(floatArrayOf(Float.POSITIVE_INFINITY, 0f), floatArrayOf(1f, 0f)), 0f)
        assertEquals(2f, FacePrototypePolicy.cosineDistance(floatArrayOf(0f, 0f), floatArrayOf(1f, 0f)), 0f)

        val huge = floatArrayOf(1e20f, 0f)
        val dist = FacePrototypePolicy.cosineDistance(huge, huge.copyOf())
        assertTrue(dist.isFinite())
        assertEquals(0f, dist, 1e-5f)
    }

    @Test
    fun `update reuses missing lower index slot instead of overflowing MAX_PROTOTYPES_PER_CLUSTER`() {
        val current = listOf(
            FacePrototypePolicy.Prototype(0, floatArrayOf(1f, 0f, 0f, 0f), 1),
            FacePrototypePolicy.Prototype(2, floatArrayOf(0f, 1f, 0f, 0f), 1),
        )
        val result = FacePrototypePolicy.update(floatArrayOf(0f, 0f, 1f, 0f), current)

        assertTrue(result.accepted)
        assertEquals(1, result.updatedIndex)
        assertEquals(setOf(0, 1, 2), result.prototypes.map { it.index }.toSet())
    }

    @Test
    fun `cosineDistance and update enforce individual 1e-6 norm threshold for small valid and big vs tiny vectors`() {
        val smallValid = floatArrayOf(1e-4f, 0f, 0f, 0f)
        assertTrue(FacePrototypePolicy.isValidEmbedding(smallValid))
        assertEquals(0f, FacePrototypePolicy.cosineDistance(smallValid, smallValid.copyOf()), 1e-5f)

        val current = listOf(FacePrototypePolicy.Prototype(0, smallValid.copyOf(), 1))
        val updated = FacePrototypePolicy.update(smallValid.copyOf(), current)
        assertTrue(updated.accepted)
        assertEquals(0, updated.updatedIndex)
        assertEquals(1, updated.prototypes.size)
        assertEquals(2L, updated.prototypes.single().sampleCount)

        val big = floatArrayOf(1e10f, 0f, 0f, 0f)
        val tiny = floatArrayOf(1e-12f, 0f, 0f, 0f)
        assertTrue(FacePrototypePolicy.isValidEmbedding(big))
        assertFalse(FacePrototypePolicy.isValidEmbedding(tiny))
        assertEquals(2f, FacePrototypePolicy.cosineDistance(big, tiny), 0f)
        assertEquals(2f, FacePrototypePolicy.cosineDistance(tiny, big), 0f)
    }

    @Test
    fun `update recovers cleanly when current contains only zero-norm prototypes while still protecting valid prototypes on dimension mismatch`() {
        val corruptOnly = listOf(
            FacePrototypePolicy.Prototype(0, floatArrayOf(0f, 0f, 0f, 0f), 1),
        )
        val sample = floatArrayOf(3f, 4f, 0f, 0f)

        val recovered = FacePrototypePolicy.update(sample, corruptOnly)
        assertTrue(recovered.accepted)
        assertEquals(0, recovered.updatedIndex)
        assertEquals(1, recovered.prototypes.size)
        assertEquals(1L, recovered.prototypes.single().sampleCount)
        assertEquals(0.6f, recovered.prototypes.single().embedding[0], 1e-5f)
        assertEquals(0.8f, recovered.prototypes.single().embedding[1], 1e-5f)

        // Dimension mismatch against a valid prototype (even alongside a corrupt one) must NOT wipe current
        val mixedWithValid = listOf(
            FacePrototypePolicy.Prototype(0, floatArrayOf(1f, 0f, 0f, 0f), 4),
            FacePrototypePolicy.Prototype(1, floatArrayOf(0f, 0f, 0f, 0f), 1),
        )
        val mismatchResult = FacePrototypePolicy.update(floatArrayOf(1f, 0f), mixedWithValid)
        assertFalse(mismatchResult.accepted)
        assertEquals(null, mismatchResult.updatedIndex)
        assertEquals(mixedWithValid, mismatchResult.prototypes)
    }
}
