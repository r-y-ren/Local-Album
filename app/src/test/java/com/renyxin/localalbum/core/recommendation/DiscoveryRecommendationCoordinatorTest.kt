package com.renyxin.localalbum.core.recommendation

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.RemoteCacheEntryEntity
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DiscoveryRecommendationCoordinatorTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun entity(
        path: String,
        dir: String = path.substringBeforeLast('/'),
        type: MediaType = MediaType.IMAGE,
        quality: Float = 0.7f,
        isFavorite: Boolean = false,
        sceneType: String? = null,
        isOnline: Boolean = true,
        libraryId: String? = null,
        capturedAtMs: Long = 1_700_000_000_000L,
    ) = MediaEntity(
        filePath = path,
        fileName = path.substringAfterLast('/'),
        mediaType = type,
        capturedAtMs = capturedAtMs,
        modifiedAtMs = capturedAtMs,
        parentPath = dir,
        qualityScore = quality,
        isFavorite = isFavorite,
        sceneType = sceneType,
        isOnline = isOnline,
        libraryId = libraryId,
    )

    private fun coordinator(
        clock: () -> Long = { 1_700_100_000_000L },
    ) = DiscoveryRecommendationCoordinator(
        mediaDao = db.mediaDao(),
        engagementDao = db.mediaEngagementDao(),
        vectorTasteRetriever = NoOpVectorTasteRetriever,
        semanticDao = db.semanticDao(),
        userTagDao = db.userTagDao(),
        customAlbumDao = db.customAlbumDao(),
        faceClusterDao = db.faceClusterDao(),
        clockMs = clock,
    )

    @Test
    fun coldStart_zeroEngagementZeroFavorites_returnsQualityAndVideosAndThemes() = runTest {
        db.mediaDao().insertAll(
            listOf(
                entity("/photos/1.jpg", quality = 0.9f),
                entity("/photos/2.jpg", quality = 0.8f),
                entity("/photos/3.jpg", quality = 0.7f),
                entity("/videos/1.mp4", type = MediaType.VIDEO, quality = 0.85f),
                entity("/videos/2.mp4", type = MediaType.VIDEO, quality = 0.75f),
            ),
        )
        db.albumSnapshotDao().replaceSnapshot(
            entries = listOf(
                AlbumSnapshotDirectoryEntity("/photos", 3, 1_700_000_000_000L, null, null, 1L),
                AlbumSnapshotDirectoryEntity("/videos", 2, 1_700_000_000_000L, null, null, 1L),
            ),
            version = 1L,
            updatedAtMs = 1_700_000_000_000L,
        )

        val state = coordinator().refresh(DiscoveryConfig(enableSemanticSearch = false, showPeopleAlbums = false))
        assertEquals(5, state.feed.size)
        assertTrue(state.themes.any { it.category == RecommendationCategory.VIDEO_DISCOVERY })
        assertTrue(state.themes.none { it.category == RecommendationCategory.WHOLE_ALBUM })
    }

    @Test
    fun tinyAllExposedLibrary_relaxesCooldownWithoutResurrectingDisliked() = runTest {
        val now = 1_700_100_000_000L
        db.mediaDao().insertAll(
            listOf(
                entity("/p/ok1.jpg"),
                entity("/p/ok2.jpg"),
                entity("/p/disliked.jpg"),
                entity("/p/trashed.jpg").copy(isTrashed = true),
                entity("/p/corrupt.jpg").copy(isCorrupted = true),
            ),
        )
        db.mediaEngagementDao().recordExposureBatch(
            listOf("/p/ok1.jpg" to "/p", "/p/ok2.jpg" to "/p"),
            nowMs = now - 1_000L,
        )
        db.mediaEngagementDao().setDisliked("/p/disliked.jpg", "/p", dislikedAtMs = now - 1_000L)

        val state = coordinator(clock = { now }).refresh(DiscoveryConfig(enableSemanticSearch = false))
        val paths = state.feed.map { it.item.filePath }.toSet()
        assertEquals(setOf("/p/ok1.jpg", "/p/ok2.jpg"), paths)
    }

    @Test
    fun offlineDiscovery_onlyIncludesReadyThumbsOnRetainedVolumes() = runTest {
        val now = 1_700_100_000_000L
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = "nas_keep",
                alias = "Keep",
                transportKind = "SMB",
                clearThumbsOnDisconnect = false,
            ),
        )
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = "nas_clear",
                alias = "Clear",
                transportKind = "SMB",
                clearThumbsOnDisconnect = true,
            ),
        )
        db.mediaDao().insertAll(
            listOf(
                entity("ext://nas_keep/ready.jpg", dir = "ext://nas_keep", isOnline = false, libraryId = "nas_keep"),
                entity("ext://nas_keep/evicting.jpg", dir = "ext://nas_keep", isOnline = false, libraryId = "nas_keep"),
                entity("ext://nas_keep/orig_only.jpg", dir = "ext://nas_keep", isOnline = false, libraryId = "nas_keep"),
                entity("ext://nas_clear/ready.jpg", dir = "ext://nas_clear", isOnline = false, libraryId = "nas_clear"),
                entity("ext://nas_keep/uncached.jpg", dir = "ext://nas_keep", isOnline = false, libraryId = "nas_keep"),
            ),
        )
        db.remoteCacheDao().upsert(
            RemoteCacheEntryEntity("k1", "ext://nas_keep/ready.jpg", "nas_keep", RemoteCacheEntryEntity.WAY_THUMBS, "grid", "t/k1", 100L, createdAtMs = now, lastAccessAtMs = now, lastValidatedAtMs = now, state = RemoteCacheEntryEntity.STATE_READY),
        )
        db.remoteCacheDao().upsert(
            RemoteCacheEntryEntity("k2", "ext://nas_keep/evicting.jpg", "nas_keep", RemoteCacheEntryEntity.WAY_THUMBS, "grid", "t/k2", 100L, createdAtMs = now, lastAccessAtMs = now, lastValidatedAtMs = now, state = RemoteCacheEntryEntity.STATE_EVICTING),
        )
        db.remoteCacheDao().upsert(
            RemoteCacheEntryEntity("k3", "ext://nas_keep/orig_only.jpg", "nas_keep", RemoteCacheEntryEntity.WAY_ORIGINALS, "orig", "o/k3", 100L, createdAtMs = now, lastAccessAtMs = now, lastValidatedAtMs = now, state = RemoteCacheEntryEntity.STATE_READY),
        )
        db.remoteCacheDao().upsert(
            RemoteCacheEntryEntity("k4", "ext://nas_clear/ready.jpg", "nas_clear", RemoteCacheEntryEntity.WAY_THUMBS, "grid", "t/k4", 100L, createdAtMs = now, lastAccessAtMs = now, lastValidatedAtMs = now, state = RemoteCacheEntryEntity.STATE_READY),
        )

        val state = coordinator(clock = { now }).refresh(
            DiscoveryConfig(
                allowOfflineCachedBrowse = true,
                hasOfflineExternalVolumes = true,
                enableSemanticSearch = false,
            ),
        )
        val paths = state.feed.map { it.item.filePath }.toSet()
        assertEquals(setOf("ext://nas_keep/ready.jpg"), paths)
        assertTrue(state.feed.single().isOfflineCached)
    }

    @Test
    fun utilityFilter_hidesScreenshotsByDefault_butKeepsFavorited() = runTest {
        db.mediaDao().insertAll(
            listOf(
                entity("/DCIM/Screenshots/s1.png", sceneType = "screenshot"),
                entity("/DCIM/Screenshots/fav.png", sceneType = "screenshot", isFavorite = true),
                entity("/DCIM/Camera/photo.jpg", sceneType = "landscape"),
            ),
        )
        val hidden = coordinator().refresh(DiscoveryConfig(hideUtilityMedia = true, enableSemanticSearch = false))
        val hiddenPaths = hidden.feed.map { it.item.filePath }.toSet()
        assertFalse("/DCIM/Screenshots/s1.png" in hiddenPaths)
        assertTrue("/DCIM/Screenshots/fav.png" in hiddenPaths)
        assertTrue("/DCIM/Camera/photo.jpg" in hiddenPaths)

        val shown = coordinator().refresh(DiscoveryConfig(hideUtilityMedia = false, enableSemanticSearch = false))
        assertTrue("/DCIM/Screenshots/s1.png" in shown.feed.map { it.item.filePath })
    }

    @Test
    fun unanalyzedZeroQuality_scoresAsNeutralHalf() = runTest {
        db.mediaDao().insertAll(
            listOf(
                entity("/a/zero.jpg", quality = 0f),
                entity("/b/half.jpg", quality = 0.5f),
            ),
        )
        val state = coordinator().refresh(DiscoveryConfig(enableSemanticSearch = false))
        val byPath = state.feed.associateBy { it.item.filePath }
        val diff = kotlin.math.abs(byPath.getValue("/a/zero.jpg").score - byPath.getValue("/b/half.jpg").score)
        assertTrue("Expected zero quality to match 0.5 neutral quality within tieBreaker, diff=$diff", diff <= 0.031)
    }

    @Test
    fun staleGenerationLoad_isDroppedOnPreferenceChange() = runTest {
        db.mediaDao().insertAll(
            listOf(
                entity("/p/1.jpg", quality = 0.8f),
                entity("/p/2.jpg", quality = 0.7f),
            ),
        )
        val firstEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val firstGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val callCount = java.util.concurrent.atomic.AtomicInteger(0)
        val slowRetriever = object : VectorTasteRetriever {
            override suspend fun retrieve(request: VectorTasteRequest): VectorTasteResponse {
                if (callCount.incrementAndGet() == 1) {
                    firstEntered.complete(Unit)
                    firstGate.await()
                }
                return VectorTasteResponse()
            }
            override fun invalidate() = Unit
        }
        val coord = DiscoveryRecommendationCoordinator(
            mediaDao = db.mediaDao(),
            engagementDao = db.mediaEngagementDao(),
            vectorTasteRetriever = slowRetriever,
            clockMs = { 1_700_100_000_000L },
        )

        val staleJob = launch(kotlinx.coroutines.Dispatchers.Default) {
            coord.refresh(DiscoveryConfig(x = -1f, y = 1f, enableSemanticSearch = true))
        }
        // Wait deterministically until first retrieve enters gate (virtual delay in runTest races Dispatchers.Default)
        firstEntered.await()
        val newerState = coord.refresh(DiscoveryConfig(x = 1f, y = -1f, enableSemanticSearch = true), incrementEpoch = true)
        assertEquals(QuadrantMood.LIBRARY_ROAM, newerState.moodParams.mood)

        firstGate.complete(Unit)
        staleJob.join()

        assertEquals(QuadrantMood.LIBRARY_ROAM, coord.snapshotState().moodParams.mood)
        assertEquals(newerState.generation, coord.snapshotState().generation)
    }

    @Test
    fun liteMode_skipsPeopleAndVectorChannels_andStillPopulatesThemesAndFeed() = runTest {
        db.mediaDao().insertAll(
            listOf(
                entity("/p/1.jpg", quality = 0.9f, isFavorite = true).copy(faceClusterId = "fc1"),
                entity("/p/2.jpg", quality = 0.8f).copy(faceClusterId = "fc1"),
                entity("/p/3.jpg", quality = 0.7f).copy(faceClusterId = "fc1"),
                entity("/v/1.mp4", type = MediaType.VIDEO, quality = 0.85f),
                entity("/v/2.mp4", type = MediaType.VIDEO, quality = 0.75f),
            ),
        )
        var vectorCalled = false
        val spyRetriever = object : VectorTasteRetriever {
            override suspend fun retrieve(request: VectorTasteRequest): VectorTasteResponse {
                vectorCalled = true
                return VectorTasteResponse()
            }
            override fun invalidate() = Unit
        }
        val coord = DiscoveryRecommendationCoordinator(
            mediaDao = db.mediaDao(),
            engagementDao = db.mediaEngagementDao(),
            vectorTasteRetriever = spyRetriever,
            clockMs = { 1_700_100_000_000L },
        )
        val state = coord.refresh(DiscoveryConfig(enableSemanticSearch = false, showPeopleAlbums = false))
        assertFalse(vectorCalled)
        assertTrue(state.themes.none { it.category == RecommendationCategory.PEOPLE_SPOTLIGHT })
        assertTrue(state.themes.none { it.category == RecommendationCategory.TASTE_DISCOVERY })
        assertTrue(state.themes.any { it.category == RecommendationCategory.VIDEO_DISCOVERY })
        assertEquals(5, state.feed.size)
    }
}
