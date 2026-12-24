package com.renyxin.localalbum.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaViewerEngagementHookTest {

    @Test
    fun computeVisitTelemetry_clampsDwell_detectsZoomOver1_5x_andVideoWatchRatio() {
        val short = computeVisitTelemetry(
            enteredAtMs = 1_000L,
            exitedAtMs = 1_400L,
            maxScale = 1.2f,
            videoPositionMs = 0L,
            videoDurationMs = 0L,
        )
        assertEquals(400L, short.rawDwellMs)
        assertFalse(short.zoomed)
        assertEquals(0f, short.videoWatchRatio, 1e-4f)

        val longVideo = computeVisitTelemetry(
            enteredAtMs = 0L,
            exitedAtMs = 120_000L,
            maxScale = 2.0f,
            videoPositionMs = 4_500L,
            videoDurationMs = 10_000L,
        )
        assertEquals(120_000L, longVideo.rawDwellMs)
        assertTrue(longVideo.zoomed)
        assertEquals(0.45f, longVideo.videoWatchRatio, 1e-4f)

        val overDuration = computeVisitTelemetry(
            enteredAtMs = 0L,
            exitedAtMs = 5_000L,
            maxScale = 1.0f,
            videoPositionMs = 15_000L,
            videoDurationMs = 10_000L,
        )
        assertEquals(1f, overDuration.videoWatchRatio, 1e-4f)
    }
}
