package com.renyxin.localalbum.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration34To35Test {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate34To35PrunesRedundantIndexesAndCreatesCompositeIndexes() {
        val dbName = "migration_34_35_test"
        helper.createDatabase(dbName, 34).close()

        val db = helper.runMigrationsAndValidate(dbName, 35, true, AppDatabase.MIGRATION_34_35)
        db.use {
            val mediaIndexes = indexNames(it, "media_items")
            assertTrue(mediaIndexes.contains("index_media_items_mediaDomain_isTrashed_capturedAtMs"))
            assertFalse(mediaIndexes.contains("index_media_items_parentPath"))
            assertFalse(mediaIndexes.contains("index_media_items_isFavorite"))
            assertFalse(mediaIndexes.contains("index_media_items_isTrashed"))
            assertFalse(mediaIndexes.contains("index_media_items_mediaType"))
            assertFalse(mediaIndexes.contains("index_media_items_sceneType"))
            assertFalse(mediaIndexes.contains("index_media_items_isCorrupted"))
            assertFalse(mediaIndexes.contains("index_media_items_mediaDomain"))

            val faceIndexes = indexNames(it, "faces")
            assertTrue(faceIndexes.contains("index_faces_filePath_clusterId"))
            assertFalse(faceIndexes.contains("index_faces_filePath"))
        }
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
