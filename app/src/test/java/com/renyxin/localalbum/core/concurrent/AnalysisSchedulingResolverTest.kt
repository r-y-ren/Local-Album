package com.renyxin.localalbum.core.concurrent

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisSchedulingResolverTest {
    @Test
    fun `concrete modes map thumbnail concurrency to one three and six`() {
        val capabilities = capabilities(totalGb = 12, cores = 8)

        assertEquals(
            1,
            AnalysisSchedulingResolver.resolve(AnalysisSchedulingMode.STABILITY,capabilities)
                .thumbnailConcurrency,
        )
        assertEquals(
            3,
            AnalysisSchedulingResolver.resolve(AnalysisSchedulingMode.BALANCED,capabilities)
                .thumbnailConcurrency,
        )
        assertEquals(
            6,
            AnalysisSchedulingResolver.resolve(AnalysisSchedulingMode.PERFORMANCE,capabilities)
                .thumbnailConcurrency,
        )
    }

    @Test
    fun `auto selects stability for low memory devices`() {
        val profile = AnalysisSchedulingResolver.resolve(
            AnalysisSchedulingMode.AUTO,
            capabilities(totalGb = 4, cores = 8),
        )

        assertEquals(AnalysisSchedulingMode.STABILITY, profile.effectiveMode)
        assertEquals(1, profile.workerLeaseGroups)
        assertEquals(1, profile.thumbnailConcurrency)
        assertFalse(profile.allowFaceQualityParallel)
    }

    @Test
    fun `auto selects balanced and scales window by memory`() {
        val sixGb = AnalysisSchedulingResolver.resolve(
            AnalysisSchedulingMode.AUTO,
            capabilities(totalGb = 6, cores = 6),
        )
        val eightGb = AnalysisSchedulingResolver.resolve(
            AnalysisSchedulingMode.AUTO,
            capabilities(totalGb = 8, cores = 8),
        )

        assertEquals(AnalysisSchedulingMode.BALANCED, sixGb.effectiveMode)
        assertEquals(2, sixGb.workerLeaseGroups)
        assertEquals(3, sixGb.thumbnailConcurrency)
        assertEquals(4, eightGb.workerLeaseGroups)
        assertEquals(3, eightGb.thumbnailConcurrency)
        assertTrue(eightGb.allowFaceQualityParallel)
    }

    @Test
    fun `auto recommends performance only for high end devices`() {
        val profile = AnalysisSchedulingResolver.resolve(
            AnalysisSchedulingMode.AUTO,
            capabilities(totalGb = 12, cores = 8),
        )

        assertEquals(AnalysisSchedulingMode.PERFORMANCE, profile.effectiveMode)
        assertEquals(4, profile.workerLeaseGroups)
        assertEquals(6, profile.thumbnailConcurrency)
        assertEquals(1, profile.semanticConcurrency)
        assertEquals(1, profile.ocrConcurrency)
    }

    @Test
    fun `memory pressure overrides user performance request`() {
        val profile = AnalysisSchedulingResolver.resolve(
            AnalysisSchedulingMode.PERFORMANCE,
            capabilities(totalGb = 12, cores = 8, lowMemory = true),
        )

        assertEquals(AnalysisSchedulingMode.PERFORMANCE, profile.requestedMode)
        assertEquals(AnalysisSchedulingMode.STABILITY, profile.effectiveMode)
        assertEquals(1, profile.thumbnailConcurrency)
        assertTrue(profile.protectionReason?.contains("内存") == true)
    }

    @Test
    fun `serious thermal pressure overrides user performance thumbnail concurrency`() {
        val profile = AnalysisSchedulingResolver.resolve(
            AnalysisSchedulingMode.PERFORMANCE,
            capabilities(
                totalGb = 12,
                cores = 8,
                thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
            ),
        )

        assertEquals(AnalysisSchedulingMode.STABILITY, profile.effectiveMode)
        assertEquals(1, profile.thumbnailConcurrency)
        assertTrue(profile.protectionReason?.contains("发热") == true)
    }

    @Test
    fun `auto recommends performance for 12gb devices accounting for kernel memory carveout`() {
        // Real 12 GB Android devices report ~10.8-11.5 GiB via ActivityManager.MemoryInfo.totalMem
        // (e.g. peridot reports 11,542,568 kB ≈ 11.01 GiB).
        val real12Gb = AnalysisDeviceCapabilities(
            logicalCpuCores = 8,
            totalMemoryBytes = 11_542_568L * 1024L,
            availableMemoryBytes = 5_491_856L * 1024L,
            lowMemory = false,
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
        )
        val real8Gb = AnalysisDeviceCapabilities(
            logicalCpuCores = 8,
            totalMemoryBytes = (7.3 * 1024 * 1024 * 1024).toLong(),
            availableMemoryBytes = 2L * 1024 * 1024 * 1024,
            lowMemory = false,
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
        )
        val real6Gb = AnalysisDeviceCapabilities(
            logicalCpuCores = 8,
            totalMemoryBytes = (5.5 * 1024 * 1024 * 1024).toLong(),
            availableMemoryBytes = 2L * 1024 * 1024 * 1024,
            lowMemory = false,
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
        )

        val p12 = AnalysisSchedulingResolver.resolve(AnalysisSchedulingMode.AUTO, real12Gb)
        val p8 = AnalysisSchedulingResolver.resolve(AnalysisSchedulingMode.AUTO, real8Gb)
        val p6 = AnalysisSchedulingResolver.resolve(AnalysisSchedulingMode.AUTO, real6Gb)

        assertEquals(AnalysisSchedulingMode.PERFORMANCE, p12.effectiveMode)
        assertEquals(6, p12.thumbnailConcurrency)
        assertEquals(AnalysisSchedulingMode.BALANCED, p8.effectiveMode)
        assertEquals(4, p8.workerLeaseGroups)
        assertEquals(AnalysisSchedulingMode.BALANCED, p6.effectiveMode)
        assertEquals(2, p6.workerLeaseGroups)
    }

    @Test
    fun `thumbnail concurrency safety clamp cannot exceed bitmap boundary`() {
        assertEquals(1, AnalysisSchedulingResolver.clampThumbnailConcurrency(Int.MIN_VALUE))
        assertEquals(1, AnalysisSchedulingResolver.clampThumbnailConcurrency(0))
        assertEquals(5, AnalysisSchedulingResolver.clampThumbnailConcurrency(5))
        assertEquals(6, AnalysisSchedulingResolver.clampThumbnailConcurrency(Int.MAX_VALUE))
    }

    private fun capabilities(
        totalGb: Long,
        cores: Int,
        lowMemory: Boolean = false,
        thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    ) = AnalysisDeviceCapabilities(
        logicalCpuCores = cores,
        totalMemoryBytes = totalGb * 1024L * 1024L * 1024L,
        availableMemoryBytes = 2L * 1024L * 1024L * 1024L,
        lowMemory = lowMemory,
        thermalStatus = thermalStatus,
    )
}
