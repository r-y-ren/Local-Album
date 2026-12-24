package com.renyxin.localalbum.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaViewerOfflineReminderStateTest {

    @Test
    fun resolveOfflineViewerState_coversAllImageAndVideoCases() {
        assertEquals(
            OfflineViewerState.ONLINE,
            resolveOfflineViewerState(
                isExternal = false,
                isVideo = false,
                isVolumeOnline = false,
                hasCachedOriginal = false,
                hasCachedPreview = false,
                cachedVideoBytes = 0L,
            ),
        )
        assertEquals(
            OfflineViewerState.ONLINE,
            resolveOfflineViewerState(
                isExternal = true,
                isVideo = false,
                isVolumeOnline = true,
                hasCachedOriginal = false,
                hasCachedPreview = false,
                cachedVideoBytes = 0L,
            ),
        )
        assertEquals(
            OfflineViewerState.OFFLINE_ORIGINAL_CACHED,
            resolveOfflineViewerState(
                isExternal = true,
                isVideo = false,
                isVolumeOnline = false,
                hasCachedOriginal = true,
                hasCachedPreview = false,
                cachedVideoBytes = 0L,
            ),
        )
        assertEquals(
            OfflineViewerState.OFFLINE_PREVIEW_ONLY,
            resolveOfflineViewerState(
                isExternal = true,
                isVideo = false,
                isVolumeOnline = false,
                hasCachedOriginal = false,
                hasCachedPreview = true,
                cachedVideoBytes = 0L,
            ),
        )
        assertEquals(
            OfflineViewerState.OFFLINE_UNCACHED,
            resolveOfflineViewerState(
                isExternal = true,
                isVideo = false,
                isVolumeOnline = false,
                hasCachedOriginal = false,
                hasCachedPreview = false,
                cachedVideoBytes = 0L,
            ),
        )
        assertEquals(
            OfflineViewerState.OFFLINE_VIDEO_CACHED,
            resolveOfflineViewerState(
                isExternal = true,
                isVideo = true,
                isVolumeOnline = false,
                hasCachedOriginal = false,
                hasCachedPreview = false,
                cachedVideoBytes = 1024L,
            ),
        )
        assertEquals(
            OfflineViewerState.OFFLINE_VIDEO_UNCACHED,
            resolveOfflineViewerState(
                isExternal = true,
                isVideo = true,
                isVolumeOnline = false,
                hasCachedOriginal = false,
                hasCachedPreview = false,
                cachedVideoBytes = 0L,
            ),
        )
    }
}
