package com.renyxin.localalbum.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration35To36Test {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate35To36CreatesCustomAlbumAndUserTagTablesWithIndexes() {
        val dbName = "migration_35_36_test"
        helper.createDatabase(dbName, 35).close()

        val db = helper.runMigrationsAndValidate(dbName, 36, true, AppDatabase.MIGRATION_35_36)
        db.use {
            assertTrue(indexNames(it, "custom_albums").contains("index_custom_albums_parentId_sortOrder_name"))
            assertTrue(indexNames(it, "custom_album_media").contains("index_custom_album_media_filePath"))
            assertTrue(indexNames(it, "custom_album_media").contains("index_custom_album_media_albumId_addedAtMs"))
            assertTrue(indexNames(it, "user_tags").contains("index_user_tags_normalizedName"))
            assertTrue(indexNames(it, "user_tags").contains("index_user_tags_pinned_name"))
            assertTrue(indexNames(it, "media_tag_refs").contains("index_media_tag_refs_tagId_filePath"))
            assertTrue(indexNames(it, "media_tag_refs").contains("index_media_tag_refs_filePath"))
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
