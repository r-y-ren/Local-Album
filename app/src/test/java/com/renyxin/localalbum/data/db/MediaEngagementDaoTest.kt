package com.renyxin.localalbum.data.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.recommendation.EngagementSignalRecorder
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MediaEngagementDaoTest {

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

    @Test
    fun atomicUpsert_accumulatesOpenDwellZoomAndMaxVideoRatio() = runTest {
        val dao = db.mediaEngagementDao()
        dao.recordOpenVisit("/a/1.mp4", "/a", dwellDeltaMs = 5_000L, videoWatchRatio = 0.4f, zoomed = false, nowMs = 1000L)
        dao.recordOpenVisit("/a/1.mp4", "/a", dwellDeltaMs = 3_000L, videoWatchRatio = 0.2f, zoomed = true, nowMs = 2000L)
        dao.recordFindSimilar("/a/1.mp4", "/a", nowMs = 3000L)

        val row = dao.getByFilePaths(listOf("/a/1.mp4")).single()
        assertEquals(2, row.openCount)
        assertEquals(8_000L, row.totalDwellMs)
        assertEquals(0.4f, row.maxVideoWatchRatio, 1e-4f)
        assertEquals(1, row.zoomCount)
        assertEquals(1, row.findSimilarCount)
        assertEquals(3000L, row.lastOpenedAtMs)
    }

    @Test
    fun recordViewerVisit_ignoresSubThresholdDwell_andClampsAt60s() = runTest {
        val dao = db.mediaEngagementDao()
        var now = 10_000L
        val recorder = EngagementSignalRecorder(
            dao = dao,
            scope = this,
            clock = { now },
        )

        recorder.recordViewerVisit("/a/short.jpg", "/a", rawDwellMs = 400L)
        val shortRow = dao.getByFilePaths(listOf("/a/short.jpg")).single()
        assertEquals(1, shortRow.openCount)
        assertEquals(0L, shortRow.totalDwellMs)

        now = 20_000L
        recorder.recordViewerVisit("/a/long.jpg", "/a", rawDwellMs = 180_000L, zoomed = true)
        val longRow = dao.getByFilePaths(listOf("/a/long.jpg")).single()
        assertEquals(1, longRow.openCount)
        assertEquals(60_000L, longRow.totalDwellMs)
        assertEquals(1, longRow.zoomCount)
    }

    @Test
    fun getDirectoryEngagementSummaries_joinsAlbumSnapshotDirectories() = runTest {
        db.albumSnapshotDao().replaceSnapshot(
            entries = listOf(
                AlbumSnapshotDirectoryEntity("/dir/a", mediaCount = 10, latestCapturedAtMs = 5000L, coverThumbnailPath = null, coverFilePath = null, snapshotVersion = 1L),
                AlbumSnapshotDirectoryEntity("/dir/b", mediaCount = 20, latestCapturedAtMs = 6000L, coverThumbnailPath = null, coverFilePath = null, snapshotVersion = 1L),
            ),
            version = 1L,
            updatedAtMs = 6000L,
        )
        val dao = db.mediaEngagementDao()
        dao.recordExposureBatch(listOf("/dir/a/1.jpg" to "/dir/a", "/dir/a/2.jpg" to "/dir/a"), nowMs = 1000L)
        dao.recordOpenVisit("/dir/a/1.jpg", "/dir/a", dwellDeltaMs = 2000L, videoWatchRatio = 0f, zoomed = false, nowMs = 1500L)

        val summaries = dao.getDirectoryEngagementSummaries().associateBy { it.directoryPath }
        assertEquals(2, summaries.size)
        assertEquals(2L, summaries.getValue("/dir/a").totalExposures)
        assertEquals(1L, summaries.getValue("/dir/a").totalOpens)
        assertEquals(0L, summaries.getValue("/dir/b").totalExposures)
        assertEquals(20, summaries.getValue("/dir/b").mediaCount)
    }

    @Test
    fun pruneOldestExposureOnly_neverDeletesOpenedOrDislikedRows() = runTest {
        val dao = db.mediaEngagementDao()
        dao.recordExposureBatch(
            listOf(
                "/d/exp1.jpg" to "/d",
                "/d/exp2.jpg" to "/d",
            ),
            nowMs = 100L,
        )
        dao.recordExposureBatch(listOf("/d/exp3.jpg" to "/d"), nowMs = 300L)
        dao.recordOpenVisit("/d/opened.jpg", "/d", dwellDeltaMs = 1000L, videoWatchRatio = 0f, zoomed = false, nowMs = 50L)
        dao.setDisliked("/d/disliked.jpg", "/d", dislikedAtMs = 60L)

        val deleted = dao.pruneOldestExposureOnly(targetMaxRows = 3)
        assertEquals(2, deleted)
        val remaining = dao.getByFilePaths(
            listOf("/d/exp1.jpg", "/d/exp2.jpg", "/d/exp3.jpg", "/d/opened.jpg", "/d/disliked.jpg"),
        ).map { it.filePath }.toSet()
        assertEquals(setOf("/d/exp3.jpg", "/d/opened.jpg", "/d/disliked.jpg"), remaining)
    }

    @Test
    fun clearAll_and_deleteByFilePaths_cleanState() = runTest {
        val dao = db.mediaEngagementDao()
        dao.recordExposureBatch(listOf("/a/1.jpg" to "/a", "/b/2.jpg" to "/b"), nowMs = 1000L)
        dao.deleteByFilePaths(listOf("/a/1.jpg"))
        assertEquals(1, dao.countAll())
        dao.clearAll()
        assertEquals(0, dao.countAll())
    }

    @Test
    fun migration38To39_createsTableAndQualityIndices() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "mig_38_39_${System.nanoTime()}.db"
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(38) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """CREATE TABLE IF NOT EXISTS media_items (
                                filePath TEXT NOT NULL PRIMARY KEY,
                                mediaType TEXT NOT NULL,
                                isOnline INTEGER NOT NULL DEFAULT 1,
                                isTrashed INTEGER NOT NULL DEFAULT 0,
                                qualityScore REAL NOT NULL DEFAULT 0.0
                            )""".trimIndent(),
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        )
        try {
            val rawDb = helper.writableDatabase
            AppDatabase.MIGRATION_38_39.migrate(rawDb)

            rawDb.query("SELECT name FROM sqlite_master WHERE type='table' AND name='media_engagement_signals'").use {
                assertTrue(it.moveToFirst())
            }
            val indexNames = mutableSetOf<String>()
            rawDb.query("SELECT name FROM sqlite_master WHERE type='index'").use { cursor ->
                while (cursor.moveToNext()) indexNames += cursor.getString(0)
            }
            assertTrue("index_media_engagement_lastOpenedAtMs" in indexNames)
            assertTrue("index_media_engagement_lastExposedAtMs" in indexNames)
            assertTrue("index_media_engagement_dislikedAtMs" in indexNames)
            assertTrue("index_media_engagement_parentPath" in indexNames)
            assertTrue("index_media_items_mediaType_isOnline_isTrashed_qualityScore" in indexNames)
            assertTrue("index_media_items_isOnline_isTrashed_qualityScore" in indexNames)
            assertNotNull(indexNames)
        } finally {
            helper.close()
            context.deleteDatabase(dbName)
        }
    }
}
