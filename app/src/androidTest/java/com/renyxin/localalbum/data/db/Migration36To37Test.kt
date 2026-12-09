package com.renyxin.localalbum.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration36To37Test {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate36To37PreservesV36RowsBackfillsUuidsAndCreatesPortableTables() {
        val dbName = "migration_36_37_test"
        helper.createDatabase(dbName, 36).apply {
            execSQL(
                """INSERT INTO media_items(
                    filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                    parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType,
                    durationMs, orientation, perceptualHash, qualityScore, deletedAtMs,
                    isCorrupted, scanGeneration
                ) VALUES (
                    '/storage/emulated/0/DCIM/photo.jpg', 'photo.jpg', 'IMAGE', 1000, 1000, 1000,
                    '/storage/emulated/0/DCIM', 2048, 0, 0, 100, 100, 'image/jpeg',
                    0, 0, 0, 0.0, 0, 0, 1
                )""".trimIndent(),
            )
            execSQL(
                """INSERT INTO media_embeddings(
                    filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                    providerId, modelId, dimension, spaceId, generation, codecId, formatVersion
                ) VALUES (
                    '/storage/emulated/0/DCIM/photo.jpg', '0.1,0.2', 1, 1000, 'concept', NULL,
                    'legacy', 'legacy', 2, '', 1, 'float32-le', 1
                ), (
                    '/storage/emulated/0/DCIM/photo2.jpg', '0.2,0.3', 1, 1000, 'custom', NULL,
                    'custom', 'custom', 2, 'semantic:custom:v1', 1, 'float32-le', 1
                )""".trimIndent(),
            )
            execSQL(
                """INSERT INTO custom_albums(albumId, parentId, name, coverPath, sortOrder, createdAtMs, updatedAtMs)
                   VALUES (7, NULL, 'Trips', NULL, 0, 1000, 1000),
                          (12, NULL, 'Family', NULL, 1, 1000, 1000)""".trimIndent(),
            )
            execSQL(
                """INSERT INTO user_tags(tagId, name, normalizedName, colorHex, pinned, createdAtMs, updatedAtMs)
                   VALUES (9, 'Nature', 'nature', NULL, 0, 1000, 1000),
                          (15, 'Portrait', 'portrait', NULL, 1, 1000, 1000)""".trimIndent(),
            )
            execSQL(
                """INSERT INTO faces(faceId, filePath, clusterId, personName, embedding, boxLeft, boxTop, boxRight, boxBottom, thumbnailPath, detectedAtMs)
                   VALUES (1, '/storage/emulated/0/DCIM/photo.jpg', NULL, NULL, '0.1,0.2', 0.1, 0.1, 0.3, 0.3, NULL, 1000),
                          (2, '/storage/emulated/0/DCIM/photo.jpg', '', NULL, '0.1,0.2', 0.2, 0.2, 0.4, 0.4, NULL, 1000),
                          (3, '/storage/emulated/0/DCIM/photo.jpg', 'c42', 'Alice', '0.1,0.2', 0.1, 0.1, 0.5, 0.5, NULL, 1000)""".trimIndent(),
            )
            execSQL(
                """INSERT INTO face_cluster_meta(generation, clusterId, personName, status, providerScope, modelScope, createdAt, updatedAt)
                   VALUES (1, '', NULL, 'ACTIVE', 'insightface', 'dim512', 1000, 1000),
                          (1, 'c42', 'Alice', 'ACTIVE', 'insightface', 'dim512', 1000, 1000)""".trimIndent(),
            )
            execSQL(
                """INSERT INTO import_media_staging(
                    generation, filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                    parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType, durationMs,
                    orientation, perceptualHash, qualityScore, deletedAtMs, isCorrupted, scanGeneration
                ) VALUES (
                    'g1', '/storage/emulated/0/DCIM/staged.jpg', 'staged.jpg', 'IMAGE', 1000, 1000, 1000,
                    '/storage/emulated/0/DCIM', 512, 0, 0, 10, 10, 'image/jpeg', 0,
                    0, 0, 0.0, 0, 0, 1
                )""".trimIndent(),
            )
            execSQL(
                """INSERT INTO import_face_staging(
                    stagingId, generation, faceId, filePath, clusterId, personName, embedding,
                    boxLeft, boxTop, boxRight, boxBottom, thumbnailPath, detectedAtMs
                ) VALUES (1, 'g1', 11, '/storage/emulated/0/DCIM/staged.jpg', 'c42', 'Alice', '0.1,0.2', 0.1, 0.1, 0.5, 0.5, NULL, 1000)""".trimIndent(),
            )
            execSQL(
                """INSERT INTO import_embedding_staging(
                    generation, filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                    providerId, modelId, dimension, spaceId, vectorGeneration, codecId, formatVersion
                ) VALUES (
                    'g1', '/storage/emulated/0/DCIM/staged.jpg', '0.1,0.2', 1, 1000, 'concept', NULL,
                    'legacy', 'legacy', 2, '', 1, 'float32-le', 1
                ), (
                    'g1', '/storage/emulated/0/DCIM/staged2.jpg', '0.2,0.3', 1, 1000, 'custom', NULL,
                    'custom', 'custom', 2, 'semantic:custom:v1', 1, 'float32-le', 1
                )""".trimIndent(),
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(dbName, 37, true, AppDatabase.MIGRATION_36_37)
        db.use { migrated ->
            migrated.query("SELECT isOnline, syncTier FROM media_items WHERE filePath = '/storage/emulated/0/DCIM/photo.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
                assertEquals("LOCAL", c.getString(1))
            }
            migrated.query("SELECT spaceId, syncTier FROM media_embeddings WHERE filePath = '/storage/emulated/0/DCIM/photo.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("semantic:legacy:v24", c.getString(0))
                assertEquals("LOCAL", c.getString(1))
            }
            migrated.query("SELECT spaceId FROM media_embeddings WHERE filePath = '/storage/emulated/0/DCIM/photo2.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("semantic:custom:v1", c.getString(0))
            }
            migrated.query("SELECT spaceId, syncTier FROM import_embedding_staging WHERE generation = 'g1' AND filePath = '/storage/emulated/0/DCIM/staged.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("semantic:legacy:v24", c.getString(0))
                assertEquals("LOCAL", c.getString(1))
            }
            migrated.query("SELECT spaceId FROM import_embedding_staging WHERE generation = 'g1' AND filePath = '/storage/emulated/0/DCIM/staged2.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("semantic:custom:v1", c.getString(0))
            }
            // Post-migration multi-space same-filePath inserts into media_embeddings & import_embedding_staging
            migrated.execSQL(
                """INSERT INTO media_embeddings(
                    filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                    providerId, modelId, dimension, spaceId, generation, codecId, formatVersion, mediaKey, syncTier
                ) VALUES (
                    '/storage/emulated/0/DCIM/photo.jpg', '0.3,0.4', 2, 2000, 'siglip2', NULL,
                    'imported', 'siglip2', 2, 'imported:semantic:siglip2', 2, 'sq8', 1, 'mk-p1', 'PC_HIGH'
                )""".trimIndent(),
            )
            migrated.execSQL(
                """INSERT INTO import_embedding_staging(
                    generation, filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                    providerId, modelId, dimension, spaceId, vectorGeneration, codecId, formatVersion, mediaKey, syncTier
                ) VALUES (
                    'g1', '/storage/emulated/0/DCIM/staged.jpg', '0.3,0.4', 2, 2000, 'siglip2', NULL,
                    'imported', 'siglip2', 2, 'imported:semantic:siglip2', 2, 'sq8', 1, 'mk-s1', 'PC_HIGH'
                )""".trimIndent(),
            )

            // Multi-row custom_albums / user_tags backfill + non-unique default '' index check
            migrated.query("SELECT albumId, albumUuid, isDeleted FROM custom_albums ORDER BY albumId ASC").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(7L, c.getLong(0))
                assertEquals("alb-7", c.getString(1))
                assertEquals(0, c.getInt(2))
                assertTrue(c.moveToNext())
                assertEquals(12L, c.getLong(0))
                assertEquals("alb-12", c.getString(1))
                assertEquals(0, c.getInt(2))
            }
            migrated.query("SELECT tagId, tagUuid, isDeleted FROM user_tags ORDER BY tagId ASC").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(9L, c.getLong(0))
                assertEquals("tag-9", c.getString(1))
                assertEquals(0, c.getInt(2))
                assertTrue(c.moveToNext())
                assertEquals(15L, c.getLong(0))
                assertEquals("tag-15", c.getString(1))
                assertEquals(0, c.getInt(2))
            }
            migrated.execSQL(
                """INSERT INTO custom_albums(albumId, parentId, name, coverPath, sortOrder, createdAtMs, updatedAtMs)
                   VALUES (20, NULL, 'Post1', NULL, 0, 2000, 2000), (21, NULL, 'Post2', NULL, 1, 2000, 2000)""".trimIndent(),
            )
            migrated.execSQL(
                """INSERT INTO user_tags(tagId, name, normalizedName, colorHex, pinned, createdAtMs, updatedAtMs)
                   VALUES (20, 'T1', 't1', NULL, 0, 2000, 2000), (21, 'T2', 't2', NULL, 0, 2000, 2000)""".trimIndent(),
            )

            // faces & face_cluster_meta NULL / '' / 'c42' clusterUuid checks
            migrated.query("SELECT faceId, clusterUuid FROM faces ORDER BY faceId ASC").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1L, c.getLong(0))
                assertTrue(c.isNull(1))
                assertTrue(c.moveToNext())
                assertEquals(2L, c.getLong(0))
                assertTrue(c.isNull(1))
                assertTrue(c.moveToNext())
                assertEquals(3L, c.getLong(0))
                assertEquals("clu-c42", c.getString(1))
            }
            migrated.query("SELECT clusterId, clusterUuid FROM face_cluster_meta ORDER BY clusterId ASC").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("", c.getString(0))
                assertTrue(c.isNull(1))
                assertTrue(c.moveToNext())
                assertEquals("c42", c.getString(0))
                assertEquals("clu-c42", c.getString(1))
            }

            // R2 staging defaults on v36 rows + post-migration populated R2 staging + switchFromStaging SQL round-trip
            migrated.query("SELECT isOnline, syncTier, libraryId, relativePath, mediaKey, contentFingerprint FROM import_media_staging WHERE generation = 'g1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
                assertEquals("LOCAL", c.getString(1))
                assertTrue(c.isNull(2))
                assertTrue(c.isNull(3))
                assertTrue(c.isNull(4))
                assertTrue(c.isNull(5))
            }
            migrated.query("SELECT faceKey, clusterUuid FROM import_face_staging WHERE generation = 'g1'").use { c ->
                assertTrue(c.moveToFirst())
                assertTrue(c.isNull(0))
                assertTrue(c.isNull(1))
            }
            migrated.execSQL(
                """INSERT INTO import_media_staging(
                    generation, filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                    parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType, durationMs,
                    orientation, perceptualHash, qualityScore, deletedAtMs, isCorrupted, scanGeneration,
                    libraryId, relativePath, mediaKey, isOnline, syncTier, contentFingerprint
                ) VALUES (
                    'g_r2', 'ext://lib-t7/DCIM/r2.jpg', 'r2.jpg', 'IMAGE', 2000, 2000, 2000,
                    'ext://lib-t7/DCIM', 4096, 0, 0, 200, 200, 'image/jpeg', 0,
                    0, 0, 0.0, 0, 0, 1,
                    'lib-t7', 'DCIM/r2.jpg', 'mk-r2', 0, 'PC_HIGH', 'fp-r2'
                )""".trimIndent(),
            )
            migrated.execSQL(
                """INSERT INTO import_face_staging(
                    stagingId, generation, faceId, filePath, clusterId, personName, embedding,
                    boxLeft, boxTop, boxRight, boxBottom, thumbnailPath, detectedAtMs, faceKey, clusterUuid
                ) VALUES (
                    2, 'g_r2', 99, 'ext://lib-t7/DCIM/r2.jpg', 'c99', 'Bob', '0.2,0.3',
                    0.1, 0.1, 0.4, 0.4, NULL, 2000, 'fk-r2', 'clu-c99'
                )""".trimIndent(),
            )
            migrated.execSQL("DELETE FROM faces")
            migrated.execSQL("DELETE FROM media_items")
            migrated.execSQL(
                """INSERT INTO media_items(
                    filePath,fileName,mediaType,capturedAtMs,modifiedAtMs,indexedAtMs,parentPath,fileSize,
                    isFavorite,isTrashed,width,height,mimeType,durationMs,latitude,longitude,make,model,
                    aperture,focalLength,iso,exposureTime,orientation,sceneType,thumbnailPath,fingerprintHead,
                    perceptualHash,ocrText,qualityScore,deletedAtMs,isCorrupted,faceClusterId,scanGeneration,
                    mediaDomain,aiLabels,aigcPrompt,aigcModel,libraryId,relativePath,mediaKey,isOnline,syncTier,contentFingerprint
                ) SELECT filePath,fileName,mediaType,capturedAtMs,modifiedAtMs,indexedAtMs,parentPath,fileSize,
                    isFavorite,isTrashed,width,height,mimeType,durationMs,latitude,longitude,make,model,
                    aperture,focalLength,iso,exposureTime,orientation,sceneType,thumbnailPath,fingerprintHead,
                    perceptualHash,ocrText,qualityScore,deletedAtMs,isCorrupted,faceClusterId,scanGeneration,
                    mediaDomain,aiLabels,aigcPrompt,aigcModel,libraryId,relativePath,mediaKey,isOnline,syncTier,contentFingerprint
                  FROM import_media_staging WHERE generation = 'g_r2'""".trimIndent(),
            )
            migrated.execSQL(
                """INSERT INTO faces(faceId,filePath,clusterId,personName,embedding,boxLeft,boxTop,boxRight,boxBottom,thumbnailPath,detectedAtMs,faceKey,clusterUuid)
                   SELECT faceId,filePath,clusterId,personName,embedding,boxLeft,boxTop,boxRight,boxBottom,thumbnailPath,detectedAtMs,faceKey,clusterUuid
                   FROM import_face_staging WHERE generation = 'g_r2'""".trimIndent(),
            )
            migrated.query("SELECT libraryId, relativePath, mediaKey, isOnline, syncTier, contentFingerprint FROM media_items WHERE filePath = 'ext://lib-t7/DCIM/r2.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("lib-t7", c.getString(0))
                assertEquals("DCIM/r2.jpg", c.getString(1))
                assertEquals("mk-r2", c.getString(2))
                assertEquals(0, c.getInt(3))
                assertEquals("PC_HIGH", c.getString(4))
                assertEquals("fp-r2", c.getString(5))
            }
            migrated.query("SELECT faceKey, clusterUuid FROM faces WHERE faceId = 99").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("fk-r2", c.getString(0))
                assertEquals("clu-c99", c.getString(1))
            }

            val tables = tableNames(migrated)
            listOf(
                "library_volumes",
                "video_segment_embeddings",
                "face_cluster_tags",
                "sync_device_cursors",
                "lan_upgrade_checkpoints",
                "pending_portable_deltas",
            ).forEach { expected ->
                assertTrue("Missing table $expected", expected in tables)
            }

            assertTrue(columnNames(migrated, "import_media_staging").containsAll(listOf("libraryId", "relativePath", "mediaKey", "isOnline", "syncTier", "contentFingerprint")))
            assertTrue(columnNames(migrated, "import_face_staging").containsAll(listOf("faceKey", "clusterUuid")))
        }
    }

    private fun tableNames(db: SupportSQLiteDatabase): Set<String> {
        val names = linkedSetOf<String>()
        db.query("SELECT name FROM sqlite_master WHERE type='table'").use { c ->
            while (c.moveToNext()) names += c.getString(0)
        }
        return names
    }

    private fun columnNames(db: SupportSQLiteDatabase, table: String): Set<String> {
        val names = linkedSetOf<String>()
        db.query("PRAGMA table_info(`$table`)").use { c ->
            val idx = c.getColumnIndex("name")
            while (c.moveToNext()) if (idx >= 0) names += c.getString(idx)
        }
        return names
    }
}
