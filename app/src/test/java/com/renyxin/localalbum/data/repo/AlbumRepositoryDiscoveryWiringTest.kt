package com.renyxin.localalbum.data.repo

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import com.renyxin.localalbum.data.prefs.SettingsStore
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
class AlbumRepositoryDiscoveryWiringTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repo: AlbumRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val settingsRepo = SettingsRepository(
            store = SettingsStore(context),
            onScanScopeChanged = {},
        )
        repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            embeddingDao = db.embeddingDao(),
            semanticSearchEnabled = true,
            semanticProviderFactory = null, // explicitly NO loaded provider!
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun media(path: String, type: MediaType = MediaType.IMAGE) = MediaEntity(
        filePath = path,
        fileName = path.substringAfterLast('/'),
        mediaType = type,
        capturedAtMs = 1_700_000_000_000L,
        modifiedAtMs = 1_700_000_000_000L,
        parentPath = path.substringBeforeLast('/'),
        qualityScore = 0.8f,
        isOnline = true,
    )

    @Test
    fun findSimilarMedia_worksWithoutSemanticProvider_forImageAndVideo() = runTest {
        db.mediaDao().insertAll(
            listOf(
                media("/p/a.jpg"),
                media("/p/b.jpg"),
                media("/p/v.mp4", MediaType.VIDEO),
            ),
        )
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding("/p/a.jpg", "", 1, spaceId = "sp1", dimension = 4, embeddingBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f, 0f, 0f)), codecId = EmbeddingCodec.CODEC_ID_SQ8),
                MediaEmbedding("/p/b.jpg", "", 1, spaceId = "sp1", dimension = 4, embeddingBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(0.95f, 0.31f, 0f, 0f)), codecId = EmbeddingCodec.CODEC_ID_SQ8),
            ),
        )
        db.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(
                    filePath = "/p/v.mp4",
                    segmentIndex = 0,
                    startMs = 0L,
                    endMs = 2000L,
                    spaceId = "sp1",
                    dimension = 4,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(0.98f, 0.2f, 0f, 0f)),
                ),
            ),
        )
        val foundFromImg = repo.findSimilarMedia("/p/a.jpg", topK = 5)
        assertTrue(foundFromImg.any { it.filePath == "/p/b.jpg" })
        assertTrue(foundFromImg.any { it.filePath == "/p/v.mp4" })

        val foundFromVid = repo.findSimilarMedia("/p/v.mp4", topK = 5)
        assertEquals("/p/b.jpg", foundFromVid.first().filePath)
    }

    @Test
    fun refreshRecommendationsForDirectories_doesNotOverwriteNonEmptyDiscoveryFeed() = runTest {
        db.mediaDao().insertAll(listOf(media("/p/1.jpg"), media("/p/2.jpg")))
        repo.refreshDiscovery(incrementEpoch = false)
        val initialFeed = repo.discoveryState.value.feed.map { it.item.filePath }
        assertEquals(2, initialFeed.size)

        db.mediaDao().insertAll(listOf(media("/p/3.jpg")))
        repo.refreshRecommendationsForDirectories(setOf("/p"))
        val after = repo.discoveryState.value.feed.map { it.item.filePath }
        assertEquals(initialFeed, after)
    }

    @Test
    fun dislikeAndUndo_updatesDiscoveryStateImmediately() = runTest {
        db.mediaDao().insertAll(listOf(media("/p/1.jpg"), media("/p/2.jpg")))
        repo.refreshDiscovery(incrementEpoch = false)
        assertEquals(2, repo.discoveryState.value.feed.size)

        repo.dislikeMedia("/p/1.jpg")
        assertFalse(repo.discoveryState.value.feed.any { it.item.filePath == "/p/1.jpg" })

        repo.undoDislikeMedia("/p/1.jpg")
        assertTrue(repo.discoveryState.value.feed.any { it.item.filePath == "/p/1.jpg" })
    }
}
