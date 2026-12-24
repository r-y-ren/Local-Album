package com.renyxin.localalbum.data.db

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.data.db.entity.MediaEntity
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
@Config(application = Application::class, sdk = [34])
class MediaDaoQueryPlanAndDualBackupTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun explain(sql: String, args: Array<Any?> = emptyArray()): List<String> {
        val details = mutableListOf<String>()
        db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $sql", args).use { cursor ->
            val detailIdx = cursor.getColumnIndex("detail")
            while (cursor.moveToNext()) {
                details += if (detailIdx >= 0) cursor.getString(detailIdx) else cursor.getString(cursor.columnCount - 1)
            }
        }
        return details
    }

    @Test
    fun findDualBackedUpPaths_usesPrimaryKeyAndFileSizeIndexes_notQualityScore() {
        val sql = """
            SELECT DISTINCT m_local.filePath FROM media_items m_local
            WHERE m_local.filePath IN (?,?)
              AND +m_local.isTrashed = 0 AND +m_local.isOnline = 1
              AND m_local.fileSize > 0
              AND (
                  (m_local.fingerprintHead IS NOT NULL AND m_local.fingerprintHead != '' AND EXISTS (
                      SELECT 1 FROM media_items m_other
                      WHERE m_other.fileSize = m_local.fileSize
                        AND m_other.fingerprintHead = m_local.fingerprintHead
                        AND +m_other.isTrashed = 0 AND +m_other.isOnline = 1
                        AND (m_local.libraryId IS NULL) != (m_other.libraryId IS NULL)
                  ))
                  OR (m_local.contentFingerprint IS NOT NULL AND m_local.contentFingerprint != '' AND EXISTS (
                      SELECT 1 FROM media_items m_other
                      WHERE m_other.fileSize = m_local.fileSize
                        AND +m_other.isTrashed = 0 AND +m_other.isOnline = 1
                        AND (m_local.libraryId IS NULL) != (m_other.libraryId IS NULL)
                        AND m_other.contentFingerprint = m_local.contentFingerprint
                  ))
              )
        """.trimIndent()
        val plan = explain(sql, arrayOf("/a", "/b")).joinToString("\n")
        assertTrue("Expected PK index for m_local, got:\n$plan", plan.contains("sqlite_autoindex_media_items_1"))
        assertTrue(
            "Expected index_media_items_fileSize_fingerprintHead, got:\n$plan",
            plan.contains("index_media_items_fileSize_fingerprintHead"),
        )
        assertTrue(
            "Expected index_media_items_fileSize, got:\n$plan",
            plan.contains("index_media_items_fileSize (fileSize=?)"),
        )
        assertFalse("Must NOT use qualityScore index, got:\n$plan", plan.contains("qualityScore"))
    }

    @Test
    fun directorySummariesAndFavoriteCount_useTargetedIndexes_notQualityScore() {
        val dirSql = """
            SELECT parentPath, COUNT(*) AS mediaCount, MAX(capturedAtMs) AS latestCapturedAtMs,
                   (SELECT m2.thumbnailPath FROM media_items m2
                    WHERE m2.parentPath = m1.parentPath AND m2.isTrashed = 0 AND +m2.isOnline = 1
                    ORDER BY CASE WHEN m2.thumbnailPath IS NOT NULL AND m2.thumbnailPath != '' THEN 0 ELSE 1 END ASC, m2.capturedAtMs DESC, m2.filePath ASC LIMIT 1) AS coverThumbnailPath,
                   (SELECT m2.filePath FROM media_items m2
                    WHERE m2.parentPath = m1.parentPath AND m2.isTrashed = 0 AND +m2.isOnline = 1
                    ORDER BY CASE WHEN m2.thumbnailPath IS NOT NULL AND m2.thumbnailPath != '' THEN 0 ELSE 1 END ASC, m2.capturedAtMs DESC, m2.filePath ASC LIMIT 1) AS coverFilePath
            FROM media_items m1
            WHERE parentPath IN (?,?) AND isTrashed = 0 AND +isOnline = 1
            GROUP BY parentPath
            ORDER BY latestCapturedAtMs DESC
        """.trimIndent()
        val dirPlan = explain(dirSql, arrayOf("/p1", "/p2")).joinToString("\n")
        assertTrue(
            "Expected parentPath composite index in directory summaries, got:\n$dirPlan",
            dirPlan.contains("index_media_items_parentPath_isTrashed_capturedAtMs"),
        )
        assertFalse("Must NOT use qualityScore index, got:\n$dirPlan", dirPlan.contains("qualityScore"))

        val favPlan = explain(
            "SELECT COUNT(*) FROM media_items WHERE isFavorite = 1 AND isTrashed = 0 AND +isOnline = 1",
        ).joinToString("\n")
        assertTrue(
            "Expected isFavorite composite index, got:\n$favPlan",
            favPlan.contains("index_media_items_isFavorite_isTrashed_capturedAtMs"),
        )
        assertFalse("Must NOT use qualityScore index, got:\n$favPlan", favPlan.contains("qualityScore"))
    }

    @Test
    fun findDualBackedUpPaths_matchesHeadAndContentFingerprintsAndExcludesInvalidRows() = runTest {
        val localHead = media("/local/head.jpg", size = 100L, head = "hh1", cfp = null, lib = null)
        val extHead = media("ext://lib/head.jpg", size = 100L, head = "hh1", cfp = null, lib = "lib")
        val localCfp = media("/local/cfp.jpg", size = 200L, head = null, cfp = "cfp1", lib = null)
        val extCfp = media("ext://lib/cfp.jpg", size = 200L, head = null, cfp = "cfp1", lib = "lib")
        val localTrashed = media("/local/trashed.jpg", size = 300L, head = "hh_tr", lib = null, isTrashed = true)
        val extTrashedMatch = media("ext://lib/trashed.jpg", size = 300L, head = "hh_tr", lib = "lib")
        val localOffline = media("/local/offline.jpg", size = 400L, head = "hh_off", lib = null)
        val extOfflineMatch = media("ext://lib/offline.jpg", size = 400L, head = "hh_off", lib = "lib", isOnline = false)
        val localOnlyA = media("/local/same_a.jpg", size = 500L, head = "hh_same", lib = null)
        val localOnlyB = media("/local/same_b.jpg", size = 500L, head = "hh_same", lib = null)
        val zeroSizeLocal = media("/local/zero.jpg", size = 0L, head = "hh_zero", lib = null)
        val zeroSizeExt = media("ext://lib/zero.jpg", size = 0L, head = "hh_zero", lib = "lib")

        val all = listOf(
            localHead, extHead,
            localCfp, extCfp,
            localTrashed, extTrashedMatch,
            localOffline, extOfflineMatch,
            localOnlyA, localOnlyB,
            zeroSizeLocal, zeroSizeExt,
        )
        db.mediaDao().insertAll(all)

        val matched = db.mediaDao().findDualBackedUpPaths(all.map { it.filePath }).toSet()
        assertEquals(
            setOf(localHead.filePath, extHead.filePath, localCfp.filePath, extCfp.filePath),
            matched,
        )
    }

    @Test
    fun getMediaKeysByFilePaths_returnsOnlyNonBlankKeys() = runTest {
        val withKey = media("ext://lib/1.jpg", size = 10L, lib = "lib", mediaKey = "mk_001")
        val blankKey = media("ext://lib/2.jpg", size = 10L, lib = "lib", mediaKey = "")
        val nullKey = media("ext://lib/3.jpg", size = 10L, lib = "lib", mediaKey = null)
        val other = media("ext://lib/4.jpg", size = 10L, lib = "lib", mediaKey = "mk_004")
        db.mediaDao().insertAll(listOf(withKey, blankKey, nullKey, other))

        val rows = db.mediaDao().getMediaKeysByFilePaths(
            listOf(withKey.filePath, blankKey.filePath, nullKey.filePath, "ext://lib/missing.jpg"),
        )
        assertEquals(1, rows.size)
        assertEquals(withKey.filePath, rows[0].filePath)
        assertEquals("mk_001", rows[0].mediaKey)
    }

    private fun media(
        filePath: String,
        size: Long,
        head: String? = null,
        cfp: String? = null,
        lib: String? = null,
        isTrashed: Boolean = false,
        isOnline: Boolean = true,
        mediaKey: String? = null,
    ) = MediaEntity(
        filePath = filePath,
        fileName = filePath.substringAfterLast('/'),
        mediaType = MediaType.IMAGE,
        capturedAtMs = 1_700_000_000_000L,
        modifiedAtMs = 1_700_000_000_000L,
        parentPath = filePath.substringBeforeLast('/'),
        fileSize = size,
        fingerprintHead = head,
        contentFingerprint = cfp,
        libraryId = lib,
        isTrashed = isTrashed,
        isOnline = isOnline,
        mediaKey = mediaKey,
    )
}
