package com.renyxin.localalbum.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration33To34Test {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate33To34AddsDomainAndAigcColumnsAndPreservesExistingRows() {
        val dbName = "migration-33-34-populated-${System.nanoTime()}"
        val filePath = "/storage/emulated/0/DCIM/Camera/IMG_33_34.jpg"
        val stagingGeneration = "gen-33-34"
        helper.createDatabase(dbName, 33).use { db ->
            db.execSQL(
                """
                INSERT INTO media_items (
                    filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                    parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType,
                    durationMs, orientation, sceneType, perceptualHash, ocrText, qualityScore,
                    deletedAtMs, isCorrupted, scanGeneration
                ) VALUES (
                    ?, 'IMG_33_34.jpg', 'IMAGE', 1719129600000, 1719129601000, 1719129602000,
                    '/storage/emulated/0/DCIM/Camera', 4096, 1, 0, 4000, 3000, 'image/jpeg',
                    0, 0, 'landscape', 123456, 'hello ocr', 88.5,
                    0, 0, 7
                )
                """.trimIndent(),
                arrayOf<Any>(filePath),
            )
            db.execSQL(
                """
                INSERT INTO import_media_staging (
                    generation, filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                    parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType,
                    durationMs, orientation, perceptualHash, qualityScore, deletedAtMs, isCorrupted, scanGeneration
                ) VALUES (
                    ?, ?, 'IMG_33_34.jpg', 'IMAGE', 1719129600000, 1719129601000, 1719129602000,
                    '/storage/emulated/0/DCIM/Camera', 4096, 0, 0, 4000, 3000, 'image/jpeg',
                    0, 0, 0, 0.0, 0, 0, 7
                )
                """.trimIndent(),
                arrayOf<Any>(stagingGeneration, filePath),
            )
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 34, true, AppDatabase.MIGRATION_33_34)
        migrated.use { db ->
            val newColumns = listOf("mediaDomain", "aiLabels", "aigcPrompt", "aigcModel")
            assertTrue(columnNames(db, "media_items").containsAll(newColumns))
            assertTrue(columnNames(db, "import_media_staging").containsAll(newColumns))
            assertTrue(indexNames(db, "media_items").contains("index_media_items_mediaDomain"))

            db.query(
                """
                SELECT fileName, sceneType, ocrText, isFavorite, scanGeneration,
                       mediaDomain, aiLabels, aigcPrompt, aigcModel
                FROM media_items WHERE filePath = ?
                """.trimIndent(),
                arrayOf(filePath),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("IMG_33_34.jpg", cursor.getString(0))
                assertEquals("landscape", cursor.getString(1))
                assertEquals("hello ocr", cursor.getString(2))
                assertEquals(1, cursor.getInt(3))
                assertEquals(7L, cursor.getLong(4))
                assertTrue(cursor.isNull(5))
                assertTrue(cursor.isNull(6))
                assertTrue(cursor.isNull(7))
                assertTrue(cursor.isNull(8))
            }

            db.query(
                """
                SELECT generation, filePath, fileName, scanGeneration,
                       mediaDomain, aiLabels, aigcPrompt, aigcModel
                FROM import_media_staging WHERE generation = ? AND filePath = ?
                """.trimIndent(),
                arrayOf(stagingGeneration, filePath),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(stagingGeneration, cursor.getString(0))
                assertEquals(filePath, cursor.getString(1))
                assertEquals("IMG_33_34.jpg", cursor.getString(2))
                assertEquals(7L, cursor.getLong(3))
                assertTrue(cursor.isNull(4))
                assertTrue(cursor.isNull(5))
                assertTrue(cursor.isNull(6))
                assertTrue(cursor.isNull(7))
            }

            db.execSQL(
                "UPDATE media_items SET mediaDomain = ?, aiLabels = ?, aigcPrompt = ?, aigcModel = ? WHERE filePath = ?",
                arrayOf<Any>("illustration", "anime,sunset", "1girl, sunset sky", "SDXL", filePath),
            )
            db.query(
                "SELECT mediaDomain, aiLabels, aigcPrompt, aigcModel FROM media_items WHERE filePath = ?",
                arrayOf(filePath),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("illustration", cursor.getString(0))
                assertEquals("anime,sunset", cursor.getString(1))
                assertEquals("1girl, sunset sky", cursor.getString(2))
                assertEquals("SDXL", cursor.getString(3))
            }
        }
    }

    @Test
    fun migrate33To36FullChainValidatesThroughLatestSchema() {
        val dbName = "migration-33-36-chain-${System.nanoTime()}"
        val filePath = "/storage/emulated/0/DCIM/Camera/IMG_33_36.jpg"
        helper.createDatabase(dbName, 33).use { db ->
            db.execSQL(
                """
                INSERT INTO media_items (
                    filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                    parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType,
                    durationMs, orientation, perceptualHash, qualityScore, deletedAtMs, isCorrupted, scanGeneration
                ) VALUES (
                    ?, 'IMG_33_36.jpg', 'IMAGE', 1719129600000, 1719129601000, 1719129602000,
                    '/storage/emulated/0/DCIM/Camera', 2048, 0, 0, 1920, 1080, 'image/jpeg',
                    0, 0, 0, 0.0, 0, 0, 1
                )
                """.trimIndent(),
                arrayOf<Any>(filePath),
            )
            db.execSQL(
                """
                INSERT INTO import_media_staging (
                    generation, filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                    parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType,
                    durationMs, orientation, perceptualHash, qualityScore, deletedAtMs, isCorrupted, scanGeneration
                ) VALUES (
                    'gen-chain', ?, 'IMG_33_36.jpg', 'IMAGE', 1719129600000, 1719129601000, 1719129602000,
                    '/storage/emulated/0/DCIM/Camera', 2048, 0, 0, 1920, 1080, 'image/jpeg',
                    0, 0, 0, 0.0, 0, 0, 1
                )
                """.trimIndent(),
                arrayOf<Any>(filePath),
            )
        }

        val migrated = helper.runMigrationsAndValidate(
            dbName,
            36,
            true,
            AppDatabase.MIGRATION_33_34,
            AppDatabase.MIGRATION_34_35,
            AppDatabase.MIGRATION_35_36,
        )
        migrated.use { db ->
            val mediaIndexes = indexNames(db, "media_items")
            assertTrue(mediaIndexes.contains("index_media_items_mediaDomain_isTrashed_capturedAtMs"))
            assertFalse(mediaIndexes.contains("index_media_items_mediaDomain"))
            assertTrue(columnNames(db, "custom_albums").contains("coverPath"))
            assertTrue(columnNames(db, "user_tags").contains("normalizedName"))

            db.query("SELECT fileName FROM media_items WHERE filePath = ?", arrayOf(filePath)).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("IMG_33_36.jpg", cursor.getString(0))
            }
        }
    }

    private fun columnNames(db: SupportSQLiteDatabase, table: String): Set<String> {
        val names = linkedSetOf<String>()
        db.query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0) names.add(cursor.getString(nameIdx))
            }
        }
        return names
    }

    private fun indexNames(db: SupportSQLiteDatabase, table: String): Set<String> {
        val names = linkedSetOf<String>()
        db.query("PRAGMA index_list(`$table`)").use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0) names.add(cursor.getString(nameIdx))
            }
        }
        return names
    }
}
