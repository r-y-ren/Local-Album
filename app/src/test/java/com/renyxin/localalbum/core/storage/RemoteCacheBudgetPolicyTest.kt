package com.renyxin.localalbum.core.storage

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class RemoteCacheBudgetPolicyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val gib = 1024L * 1024L * 1024L
    private val mib = 1024L * 1024L

    @Test
    fun compute_default40GiBWith6GiBThumbCap_splits6_16_18() {
        val snapshot = RemoteCacheBudgetPolicy.compute(
            userMaxBytes = 40L * gib,
            userThumbCapBytes = 6L * gib,
            ratios = RemoteCacheRatios.DEFAULT,
            currentCacheUsedBytes = 0L,
            totalStorageBytes = 256L * gib,
            availableStorageBytes = 120L * gib,
        )

        assertFalse(snapshot.isDiskClamped)
        assertFalse(snapshot.isThumbCapReached)
        assertEquals(6L * gib, snapshot.way1ThumbBytes)
        val remaining = 34L * gib
        val expectedWay2 = (remaining * 40L) / 85L
        val expectedWay3 = remaining - expectedWay2
        assertEquals(expectedWay2, snapshot.way2OriginalBytes)
        assertEquals(expectedWay3, snapshot.way3VideoBytes)
        assertEquals(40L * gib, snapshot.way1ThumbBytes + snapshot.way2OriginalBytes + snapshot.way3VideoBytes)
    }

    @Test
    fun compute_thumbCapOverflow_redistributesProportionallyToWay2AndWay3() {
        val snapshot = RemoteCacheBudgetPolicy.compute(
            userMaxBytes = 40L * gib,
            userThumbCapBytes = 2L * gib,
            ratios = RemoteCacheRatios(thumbPercent = 15, originalPercent = 40, videoPercent = 45),
            currentCacheUsedBytes = 0L,
            totalStorageBytes = 256L * gib,
            availableStorageBytes = 120L * gib,
        )

        assertTrue(snapshot.isThumbCapReached)
        assertEquals(2L * gib, snapshot.way1ThumbBytes)
        val remaining = 38L * gib
        val expectedWay2 = (remaining * 40L) / 85L
        val expectedWay3 = remaining - expectedWay2
        assertEquals(expectedWay2, snapshot.way2OriginalBytes)
        assertEquals(expectedWay3, snapshot.way3VideoBytes)
        assertEquals(40L * gib, snapshot.way1ThumbBytes + snapshot.way2OriginalBytes + snapshot.way3VideoBytes)
    }

    @Test
    fun compute_customHigherThumbCap_allowsLargerWay1() {
        val snapshot = RemoteCacheBudgetPolicy.compute(
            userMaxBytes = 60L * gib,
            userThumbCapBytes = 12L * gib,
            ratios = RemoteCacheRatios(thumbPercent = 20, originalPercent = 40, videoPercent = 40),
            currentCacheUsedBytes = 0L,
            totalStorageBytes = 512L * gib,
            availableStorageBytes = 200L * gib,
        )

        assertFalse(snapshot.isThumbCapReached)
        assertEquals(12L * gib, snapshot.way1ThumbBytes)
        assertEquals(24L * gib, snapshot.way2OriginalBytes)
        assertEquals(24L * gib, snapshot.way3VideoBytes)
    }

    @Test
    fun compute_extremeLowDiskBelow256MiB_andZeroDisk_neverThrowsAndSumsExactly() {
        val small = RemoteCacheBudgetPolicy.compute(
            userMaxBytes = 40L * gib,
            userThumbCapBytes = 6L * gib,
            ratios = RemoteCacheRatios.DEFAULT,
            currentCacheUsedBytes = 100L * mib,
            totalStorageBytes = 16L * gib,
            availableStorageBytes = 2L * gib, // reserve = max(2 GiB, 1.6 GiB) = 2 GiB -> diskAllowed = 100 MiB
        )
        assertTrue(small.isDiskClamped)
        assertEquals(100L * mib, small.effectiveTotalBytes)
        assertEquals(100L * mib, small.way1ThumbBytes)
        assertEquals(0L, small.way2OriginalBytes)
        assertEquals(0L, small.way3VideoBytes)
        assertEquals(
            small.effectiveTotalBytes,
            small.way1ThumbBytes + small.way2OriginalBytes + small.way3VideoBytes,
        )

        val zero = RemoteCacheBudgetPolicy.compute(
            userMaxBytes = 8L * gib,
            userThumbCapBytes = 6L * gib,
            ratios = RemoteCacheRatios.DEFAULT,
            currentCacheUsedBytes = 0L,
            totalStorageBytes = 128L * gib,
            availableStorageBytes = 1L * gib,
        )
        assertTrue(zero.isDiskClamped)
        assertEquals(0L, zero.effectiveTotalBytes)
        assertEquals(0L, zero.way1ThumbBytes + zero.way2OriginalBytes + zero.way3VideoBytes)
    }

    @Test
    fun ratios_normalizedAndAdjust_alwaysSumTo100WithinBounds() {
        val weirdCases = listOf(
            RemoteCacheRatios(0, 0, 0),
            RemoteCacheRatios(-10, 200, -5),
            RemoteCacheRatios(50, 80, 80),
            RemoteCacheRatios(10, 20, 30),
            RemoteCacheRatios(5, 10, 10),
        )
        for (input in weirdCases) {
            val n = input.normalized()
            assertEquals("Sum for $input -> $n", 100, n.thumbPercent + n.originalPercent + n.videoPercent)
            assertTrue(n.thumbPercent in RemoteCacheRatios.THUMB_MIN..RemoteCacheRatios.THUMB_MAX)
            assertTrue(n.originalPercent in RemoteCacheRatios.ORIGINAL_MIN..RemoteCacheRatios.ORIGINAL_MAX)
            assertTrue(n.videoPercent in RemoteCacheRatios.VIDEO_MIN..RemoteCacheRatios.VIDEO_MAX)
        }

        val adjustedThumb = RemoteCacheRatios.DEFAULT.adjust(RemoteCacheWay.THUMBS, 50)
        assertEquals(50, adjustedThumb.thumbPercent)
        assertEquals(100, adjustedThumb.thumbPercent + adjustedThumb.originalPercent + adjustedThumb.videoPercent)
        assertTrue(adjustedThumb.originalPercent in RemoteCacheRatios.ORIGINAL_MIN..RemoteCacheRatios.ORIGINAL_MAX)
        assertTrue(adjustedThumb.videoPercent in RemoteCacheRatios.VIDEO_MIN..RemoteCacheRatios.VIDEO_MAX)

        val adjustedVideo = adjustedThumb.adjust(RemoteCacheWay.VIDEO, 80)
        assertEquals(80, adjustedVideo.videoPercent)
        assertEquals(100, adjustedVideo.thumbPercent + adjustedVideo.originalPercent + adjustedVideo.videoPercent)
        assertEquals(10, adjustedVideo.originalPercent)
        assertEquals(10, adjustedVideo.thumbPercent)
    }

    @Test
    fun admissionCaps_areBoundedByWay2Ceiling() {
        assertEquals(512L * mib, RemoteCacheBudgetPolicy.interactiveOriginalAdmissionCap(16L * gib))
        assertEquals(200L * mib, RemoteCacheBudgetPolicy.interactiveOriginalAdmissionCap(400L * mib))
        assertEquals(64L * mib, RemoteCacheBudgetPolicy.backgroundPromoteOriginalCap(16L * gib))
        assertEquals(50L * mib, RemoteCacheBudgetPolicy.backgroundPromoteOriginalCap(200L * mib))
    }

    @Test
    fun externalVolumePreferencesStore_persistsRemoteCacheSettings() = runTest {
        val dsFile = File(tempFolder.newFolder("ds"), "prefs.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = TestScope(UnconfinedTestDispatcher(testScheduler)),
            produceFile = { dsFile },
        )
        val store = ExternalVolumePreferencesStore(dataStore)
        // Defaults
        val defaults = store.preferences.first()
        assertEquals(RemoteCacheBudgetPolicy.DEFAULT_MAX_BYTES, defaults.remoteCacheMaxBytes)
        assertEquals(RemoteCacheBudgetPolicy.DEFAULT_THUMB_CAP_BYTES, defaults.remoteCacheThumbCapBytes)
        assertEquals(RemoteCacheRatios.DEFAULT, defaults.remoteCacheRatios)
        assertTrue(defaults.allowOfflineCachedBrowse)

        store.setRemoteCacheMaxBytes(40L * gib)
        store.setRemoteCacheThumbCapBytes(3L * gib)
        store.setRemoteCacheRatios(RemoteCacheRatios(thumbPercent = 25, originalPercent = 35, videoPercent = 40))
        store.setAllowOfflineCachedBrowse(false)

        val updated = store.preferences.first()
        assertEquals(40L * gib, updated.remoteCacheMaxBytes)
        assertEquals(3L * gib, updated.remoteCacheThumbCapBytes)
        assertEquals(25, updated.remoteCacheThumbPercent)
        assertEquals(35, updated.remoteCacheOriginalPercent)
        assertEquals(40, updated.remoteCacheVideoPercent)
        assertFalse(updated.allowOfflineCachedBrowse)

        // Clamps below minimums
        store.setRemoteCacheMaxBytes(100L * mib)
        store.setRemoteCacheThumbCapBytes(10L * mib)
        val clamped = store.preferences.first()
        assertEquals(RemoteCacheBudgetPolicy.MIN_MAX_BYTES, clamped.remoteCacheMaxBytes)
        assertEquals(RemoteCacheBudgetPolicy.MIN_THUMB_CAP_BYTES, clamped.remoteCacheThumbCapBytes)
    }
}
