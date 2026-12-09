package com.renyxin.localalbum.data.backup

import android.app.Application
import android.database.Cursor
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.FtsTextCodec
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotMetaEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import com.renyxin.localalbum.data.db.entity.indexedMediaFtsOf
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class DatabaseImporterHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var sourceDb: AppDatabase
    private lateinit var targetDb: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        sourceDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        targetDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        sourceDb.close()
        targetDb.close()
    }

    @Test
    fun `legacy v1 JSON and v3 ZIP round trips preserve 3+ char CJK FTS bigram adjacency without double encoding`() = runTest {
        val cjkEntity = sampleMedia(
            filePath = "/相册/北京旅行/北京旅行照片.jpg",
            fileName = "北京旅行照片.jpg",
            parentPath = "/相册/北京旅行",
            ocrText = "今天天气很好",
        )
        val sourceFts = indexedMediaFtsOf(cjkEntity)
        sourceDb.mediaDao().insertAll(listOf(cjkEntity))
        sourceDb.mediaDao().insertFtsAll(listOf(sourceFts))

        // 1. Legacy v1 JSON round-trip (staging path)
        val exporter = DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb)
        val legacyJson = exporter.exportToJson("TestDevice")
        val v1Result = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
            .importFromJson(legacyJson)
        assertTrue(v1Result.success)
        val restoredV1Fts = targetDb.mediaDao().getAllFtsEntries().single()
        assertEquals(sourceFts.fileName, restoredV1Fts.fileName)
        assertEquals(sourceFts.parentPath, restoredV1Fts.parentPath)
        assertEquals(sourceFts.ocrText, restoredV1Fts.ocrText)
        assertTrue(restoredV1Fts.ocrText!!.contains("今天 天天 天气 气很 很好"))
        assertFalse(restoredV1Fts.ocrText!!.contains("今 天 今天  天 天 天天"))

        // 2. v3 ZIP round-trip (real staging path)
        val zipFile = tempFolder.newFile("cjk_v3.zip")
        val exportResult = exporter.exportToFile(zipFile, "TestDevice")
        assertTrue(exportResult.success)

        val v3Target = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Application>(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val v3Result = DatabaseImporter(v3Target.mediaDao(), v3Target.faceDao(), v3Target.embeddingDao(), v3Target)
                .importFromFile(zipFile)
            assertTrue(v3Result.success)
            val restoredV3Fts = v3Target.mediaDao().getAllFtsEntries().single()
            assertEquals(sourceFts.fileName, restoredV3Fts.fileName)
            assertEquals(sourceFts.parentPath, restoredV3Fts.parentPath)
            assertEquals(sourceFts.ocrText, restoredV3Fts.ocrText)

            // 3. v3 ZIP round-trip (Fake-DAO / database == null path)
            val noStagingTarget = Room.inMemoryDatabaseBuilder(
                ApplicationProvider.getApplicationContext<Application>(),
                AppDatabase::class.java,
            ).allowMainThreadQueries().build()
            try {
                val noStagingResult = DatabaseImporter(
                    noStagingTarget.mediaDao(),
                    noStagingTarget.faceDao(),
                    noStagingTarget.embeddingDao(),
                    database = null,
                ).importFromFile(zipFile)
                assertTrue(noStagingResult.success)
                val restoredNoStagingFts = noStagingTarget.mediaDao().getAllFtsEntries().single()
                assertEquals(sourceFts.fileName, restoredNoStagingFts.fileName)
                assertEquals(sourceFts.parentPath, restoredNoStagingFts.parentPath)
                assertEquals(sourceFts.ocrText, restoredNoStagingFts.ocrText)
            } finally {
                noStagingTarget.close()
            }
        } finally {
            v3Target.close()
        }
    }

    @Test
    fun `v3 ZIP omitting optional fts ndjson rebuilds media_items_fts across multiple pages above 250 rows`() = runTest {
        val count = 300
        val entities = (1..count).map { i ->
            sampleMedia(
                filePath = "/photos/batch_${i.toString().padStart(4, '0')}.jpg",
                fileName = if (i == 1) "插画封面_今天天气.jpg" else "photo_$i.jpg",
                parentPath = "/photos",
                ocrText = if (i == 1) "今天天气很好" else "note $i",
                mediaDomain = if (i == 1) "illustration" else "photo",
                aigcModel = if (i == 1) "SDXL" else null,
            )
        }
        sourceDb.mediaDao().insertAll(entities)
        sourceDb.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    faceId = 1L,
                    filePath = entities.first().filePath,
                    clusterId = "c1",
                    personName = "林晓明",
                    embedding = "0.1,0.2",
                    boxLeft = 0.1f,
                    boxTop = 0.1f,
                    boxRight = 0.5f,
                    boxBottom = 0.5f,
                ),
            ),
        )
        val tagId = sourceDb.userTagDao().insertTag(UserTagEntity(name = "二次元", normalizedName = "二次元"))
        sourceDb.userTagDao().insertRefs(listOf(MediaTagRefEntity(entities.first().filePath, tagId, createdAtMs = 100L)))

        val fullZip = tempFolder.newFile("with_fts.zip")
        val exportResult = DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb)
            .exportToFile(fullZip, "TestDevice")
        assertTrue(exportResult.success)

        // Strip fts.ndjson from ZIP and manifest (valid v3 backup because fts.ndjson has required = false)
        val withoutFtsZip = tempFolder.newFile("without_fts.zip")
        stripEntryFromZip(fullZip, withoutFtsZip, "fts.ndjson")

        val importer = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
        val validation = importer.validateFile(withoutFtsZip)
        assertNull("Expected stripped fts.ndjson backup to validate cleanly: ${validation.second}", validation.second)

        val result = importer.importFromFile(withoutFtsZip)
        assertTrue("Import failed: ${result.errorMessage}", result.success)
        assertEquals(count, result.mediaCount)
        assertEquals(count, result.ftsCount)
        assertEquals(count, targetDb.mediaDao().getFtsCount())

        val firstFts = targetDb.mediaDao().getAllFtsEntries().single { it.filePath == entities.first().filePath }
        val ocrText = firstFts.ocrText.orEmpty()
        assertTrue("Expected CJK bigrams in rebuilt FTS: $ocrText", ocrText.contains("今天 天天 天气"))
        assertTrue("Expected domain alias 插画 in rebuilt FTS: $ocrText", ocrText.contains("插画"))
        assertTrue("Expected aigc marker in rebuilt FTS: $ocrText", ocrText.contains("aigc"))
        assertTrue("Expected person name in rebuilt FTS: $ocrText", ocrText.contains("林晓"))
        assertTrue("Expected user tag in rebuilt FTS: $ocrText", ocrText.contains("二次"))
    }

    @Test
    fun `restore clears device-local faces thumbnailPath media thumbnailPath and stale album_snapshot tables`() = runTest {
        val path = "/photos/portrait.jpg"
        sourceDb.mediaDao().insertAll(
            listOf(sampleMedia(path, thumbnailPath = "/data/user/0/old/cache/thumb.webp")),
        )
        sourceDb.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    faceId = 10L,
                    filePath = path,
                    clusterId = "cluster-1",
                    personName = "Alice",
                    embedding = "0.1,0.2,0.3",
                    boxLeft = 0.1f,
                    boxTop = 0.2f,
                    boxRight = 0.6f,
                    boxBottom = 0.7f,
                    thumbnailPath = "/data/user/0/old/cache/face_thumbs/face_0123456789abcdef_0.jpg",
                ),
            ),
        )

        // Seed stale album snapshots on target DB before import
        targetDb.albumSnapshotDao().replaceSnapshot(
            entries = listOf(
                AlbumSnapshotDirectoryEntity(
                    directoryPath = "/stale/folder",
                    mediaCount = 1,
                    latestCapturedAtMs = 100L,
                    coverThumbnailPath = "/data/user/0/stale/thumb.webp",
                    coverFilePath = "/stale/folder/old.jpg",
                    snapshotVersion = 99L,
                ),
            ),
            version = 99L,
            updatedAtMs = 999L,
        )
        assertEquals(1, targetDb.albumSnapshotDao().getDirectories().size)
        assertNotNull(targetDb.albumSnapshotDao().getMeta())

        val zipFile = tempFolder.newFile("clear_local.zip")
        val exporter = DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb)
        assertTrue(exporter.exportToFile(zipFile, "Src").success)

        val importer = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
        val v3Res = importer.importFromFile(zipFile)
        assertTrue(v3Res.success)

        assertNull(targetDb.mediaDao().getByFilePathLight(path)?.thumbnailPath)
        val restoredFace = targetDb.faceDao().getByFilePath(path).single()
        assertNull("faces.thumbnailPath must be cleared on restore", restoredFace.thumbnailPath)
        assertEquals("Alice", restoredFace.personName)
        assertEquals("cluster-1", restoredFace.clusterId)
        assertTrue("album_snapshot_directories must be cleared atomically", targetDb.albumSnapshotDao().getDirectories().isEmpty())
        assertNull("album_snapshot_meta must be cleared atomically", targetDb.albumSnapshotDao().getMeta())

        // Also verify legacy v1 JSON staging restore clears album_snapshot_* and faces.thumbnailPath
        targetDb.albumSnapshotDao().replaceSnapshot(
            entries = listOf(
                AlbumSnapshotDirectoryEntity(
                    directoryPath = "/stale2",
                    mediaCount = 1,
                    latestCapturedAtMs = 100L,
                    coverThumbnailPath = null,
                    coverFilePath = "/stale2/a.jpg",
                    snapshotVersion = 100L,
                ),
            ),
            version = 100L,
            updatedAtMs = 1000L,
        )
        val v1Json = exporter.exportToJson("Src")
        assertTrue(importer.importFromJson(v1Json).success)
        assertNull(targetDb.faceDao().getByFilePath(path).single().thumbnailPath)
        assertTrue(targetDb.albumSnapshotDao().getDirectories().isEmpty())
        assertNull(targetDb.albumSnapshotDao().getMeta())
    }

    @Test
    fun `switch helpers cache PRAGMA table_info once per table clear album_snapshot and null faces thumbnailPath`() {
        val mockSqlite = mock(SupportSQLiteDatabase::class.java)
        val mockCursor = mock(Cursor::class.java)
        `when`(mockSqlite.query("PRAGMA table_info(`custom_albums`)")).thenReturn(mockCursor)
        `when`(mockCursor.getColumnIndexOrThrow("name")).thenReturn(0)
        `when`(mockCursor.moveToNext()).thenReturn(true, true, false)
        `when`(mockCursor.getString(0)).thenReturn("albumId", "name")

        val importer = DatabaseImporter(targetDb.mediaDao())
        val table = BackupContract.byEntry.getValue("custom_albums.ndjson")
        val cache = HashMap<String, List<String>>()

        repeat(5) { idx ->
            val cols = cache.getOrPut(table.table) { importer.loadTableColumns(mockSqlite, table.table) }
            importer.insertJsonRowWithColumns(
                db = mockSqlite,
                table = table,
                obj = JSONObject().put("albumId", idx + 1L).put("name", "Album $idx"),
                cachedColumns = cols,
            )
        }

        verify(mockSqlite, times(1)).query("PRAGMA table_info(`custom_albums`)")
        verify(mockSqlite, times(5)).execSQL(anyString(), any(Array<Any>::class.java) ?: emptyArray())

        importer.clearExcludedTransientTables(mockSqlite)
        verify(mockSqlite, times(1)).execSQL("DELETE FROM album_snapshot_directories")
        verify(mockSqlite, times(1)).execSQL("DELETE FROM album_snapshot_meta")

        importer.publishImportedBaselineAndRequireValidation(mockSqlite, now = 1234L)
        verify(mockSqlite, times(1)).execSQL("UPDATE media_items SET thumbnailPath = NULL")
        verify(mockSqlite, times(1)).execSQL("UPDATE faces SET thumbnailPath = NULL")
        verify(mockSqlite, times(1)).execSQL("DELETE FROM home_media_snapshot")
    }

    @Test
    fun `v3 ZIP SQ8 embedding BLOB round-trip avoids CSV bloat while legacy v1 populates CSV and tolerates malformed blobs`() = runTest {
        val sq8Bytes = EmbeddingCodec.encodeQuantized(floatArrayOf(0.5f, -0.5f, 0.25f, 0.75f))
        val path = "/photos/vec.jpg"
        sourceDb.mediaDao().insertAll(listOf(sampleMedia(path)))
        sourceDb.embeddingDao().insertEmbedding(
            MediaEmbedding(
                filePath = path,
                embedding = "",
                embeddingBlob = sq8Bytes,
                dimension = 4,
                codecId = EmbeddingCodec.CODEC_ID_SQ8,
                formatVersion = EmbeddingCodec.FORMAT_VERSION,
                modelVersion = 3,
                source = "clip",
            ),
        )

        val zipFile = tempFolder.newFile("sq8_v3.zip")
        val exporter = DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb)
        assertTrue(exporter.exportToFile(zipFile, "Test").success)

        // Inspect embeddings.ndjson: v3 must NOT synthesize bloated CSV into "embedding"
        ZipFile(zipFile).use { zip ->
            val line = zip.getInputStream(zip.getEntry("embeddings.ndjson")).bufferedReader().readLine()
            val obj = JSONObject(line)
            assertEquals("", obj.getString("embedding"))
            assertTrue(obj.getString("embeddingBlob").isNotBlank())
        }

        // Round-trip into targetDb preserves exact SQ8 bytes
        val importer = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
        assertTrue(importer.importFromFile(zipFile).success)
        val restored = targetDb.embeddingDao().getByFilePath(path)
        assertNotNull(restored)
        assertEquals("", restored!!.embedding)
        assertArrayEquals(sq8Bytes, restored.embeddingBlob)

        // Legacy v1 JSON populates CSV fallback AND malformed blob does not crash export
        sourceDb.embeddingDao().insertEmbedding(
            MediaEmbedding(
                filePath = "/photos/bad_blob.jpg",
                embedding = "",
                modelVersion = 3,
                embeddingBlob = byteArrayOf(1, 2, 3), // malformed blob
                dimension = 4,
                codecId = EmbeddingCodec.CODEC_ID_SQ8,
            ),
        )
        val legacyJson = exporter.exportToJson("Test")
        val embeddingsArr = JSONObject(legacyJson).getJSONArray("embeddings")
        val byPath = (0 until embeddingsArr.length())
            .map { embeddingsArr.getJSONObject(it) }
            .associateBy { it.getString("filePath") }
        assertTrue(byPath.getValue(path).getString("embedding").isNotBlank())
        assertEquals("", byPath.getValue("/photos/bad_blob.jpg").getString("embedding"))
    }

    @Test
    fun `validateStreamingZip and importV3 reject malformed manifest JSON manifest ZIP-bomb invalid mediaType and ignore blank lines in counts`() = runTest {
        val importer = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)

        // 1. Malformed manifest JSON -> BackupErrorType.FORMAT
        val badManifestZip = tempFolder.newFile("bad_manifest.zip")
        ZipOutputStream(badManifestZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write("{not valid json".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val (badCounts, badErr) = importer.validateFile(badManifestZip)
        assertNull(badCounts)
        assertTrue("Expected FORMAT error, got: $badErr", badErr?.contains("备份格式无效") == true)

        // 2. Oversized manifest.json (>1 MB compressed deflate bomb) -> ZIP_BOMB without OOM
        val bombZip = tempFolder.newFile("bomb_manifest.zip")
        ZipOutputStream(bombZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            val chunk = " ".repeat(64 * 1024).toByteArray(Charsets.UTF_8)
            repeat(20) { zos.write(chunk) } // 1.28 MB uncompressed
            zos.closeEntry()
        }
        val (bombCounts, bombErr) = importer.validateFile(bombZip)
        assertNull(bombCounts)
        assertTrue("Expected ZIP_BOMB error, got: $bombErr", bombErr?.contains("安全上限") == true)

        // 3. Invalid mediaType enum with valid manifest SHA-256 -> rejected cleanly
        val invalidEnumZip = tempFolder.newFile("invalid_enum.zip")
        val badMediaLine = JSONObject()
            .put("filePath", "/p/bad.jpg")
            .put("fileName", "bad.jpg")
            .put("mediaType", "NOT_A_REAL_TYPE")
            .put("capturedAtMs", 1000L)
            .put("modifiedAtMs", 1000L)
            .put("indexedAtMs", 1000L)
            .put("parentPath", "/p")
            .put("fileSize", 10L)
            .toString() + "\n"
        writeMinimalV3Zip(invalidEnumZip, mediaContent = badMediaLine)
        val enumResult = importer.importFromFile(invalidEnumZip)
        assertFalse(enumResult.success)
        assertTrue("Expected ENUM_VALUE error, got: ${enumResult.errorMessage}", enumResult.errorMessage?.contains("未知枚举值") == true)

        // 4. Blank lines between valid NDJSON rows do not inflate ImportResult.mediaCount
        val blankLinesZip = tempFolder.newFile("blank_lines.zip")
        val row1 = JSONObject()
            .put("filePath", "/p/one.jpg")
            .put("fileName", "one.jpg")
            .put("mediaType", "IMAGE")
            .put("capturedAtMs", 1000L)
            .put("modifiedAtMs", 1000L)
            .put("indexedAtMs", 1000L)
            .put("parentPath", "/p")
            .put("fileSize", 10L)
            .put("isFavorite", false)
            .put("isTrashed", false)
            .put("width", 100)
            .put("height", 100)
            .put("mimeType", "image/jpeg")
            .put("durationMs", 0L)
            .put("orientation", 0)
            .put("perceptualHash", 0L)
            .put("qualityScore", 0.0)
            .put("deletedAtMs", 0L)
            .put("isCorrupted", false)
            .put("scanGeneration", 0L)
            .toString()
        writeMinimalV3Zip(blankLinesZip, mediaContent = "\n$row1\n\n")
        val blankRes = importer.importFromFile(blankLinesZip)
        assertTrue("Import with blank lines failed: ${blankRes.errorMessage}", blankRes.success)
        assertEquals(1, blankRes.mediaCount)
    }

    @Test
    fun `pre-v32 missing FTS parentPath is backfilled with CJK FtsTextCodec encoding`() = runTest {
        val path = "/相册/北京旅行/photo.jpg"
        val legacyJson = JSONObject().apply {
            put("version", 1)
            put("mediaItems", JSONArray().put(
                JSONObject()
                    .put("filePath", path)
                    .put("fileName", "photo.jpg")
                    .put("mediaType", "IMAGE")
                    .put("capturedAtMs", 1000L)
                    .put("modifiedAtMs", 1000L)
                    .put("parentPath", "/相册/北京旅行"),
            ))
            put("faces", JSONArray())
            put("embeddings", JSONArray())
            // Pre-v32 FTS entry has NO parentPath field
            put("ftsEntries", JSONArray().put(
                JSONObject()
                    .put("filePath", path)
                    .put("fileName", "photo.jpg")
                    .put("ocrText", "hello"),
            ))
        }.toString()

        val importer = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
        val res = importer.importFromJson(legacyJson)
        assertTrue(res.success)
        val restored = targetDb.mediaDao().getAllFtsEntries().single()
        assertEquals(FtsTextCodec.indexable("/相册/北京旅行"), restored.parentPath)
    }

    private fun stripEntryFromZip(source: File, target: File, removedEntry: String) {
        ZipFile(source).use { inZip ->
            val manifest = JSONObject(inZip.getInputStream(inZip.getEntry("manifest.json")).bufferedReader().readText())
            val oldTables = manifest.getJSONArray("tables")
            val newTables = JSONArray()
            for (i in 0 until oldTables.length()) {
                val t = oldTables.getJSONObject(i)
                if (t.getString("entry") != removedEntry) newTables.put(t)
            }
            manifest.put("tables", newTables)
            manifest.getJSONObject("entries").remove(removedEntry)
            manifest.getJSONObject("counts").put("fts", 0)

            ZipOutputStream(target.outputStream().buffered()).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                inZip.entries().asSequence().forEach { entry ->
                    if (entry.name == "manifest.json" || entry.name == removedEntry) return@forEach
                    zos.putNextEntry(ZipEntry(entry.name))
                    inZip.getInputStream(entry).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
    }

    private fun writeMinimalV3Zip(target: File, mediaContent: String) {
        val entriesData = linkedMapOf(
            "media.ndjson" to mediaContent.toByteArray(Charsets.UTF_8),
            "faces.ndjson" to ByteArray(0),
            "embeddings.ndjson" to ByteArray(0),
        )
        val tablesJson = JSONArray().apply {
            listOf("media.ndjson", "faces.ndjson", "embeddings.ndjson").forEach { entryName ->
                val t = BackupContract.byEntry.getValue(entryName)
                put(
                    JSONObject()
                        .put("entry", t.entry)
                        .put("table", t.table)
                        .put("required", t.required)
                        .put("capability", t.capability),
                )
            }
        }
        val entriesMeta = JSONObject()
        entriesData.forEach { (name, bytes) ->
            val lines = countNewlines(bytes)
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(Locale.US, it) }
            entriesMeta.put(
                name,
                JSONObject().put("lines", lines).put("bytes", bytes.size.toLong()).put("sha256", hash),
            )
        }
        val manifest = JSONObject()
            .put("version", BackupContract.VERSION)
            .put("format", BackupContract.FORMAT)
            .put("profile", "core-test")
            .put("capabilities", JSONArray(listOf(BackupContract.CAP_CORE, BackupContract.CAP_EMBEDDING_SPACES)))
            .put("tables", tablesJson)
            .put("entries", entriesMeta)
            .put("counts", JSONObject().put("media", 1).put("faces", 0).put("embeddings", 0).put("fts", 0))

        ZipOutputStream(target.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            entriesData.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun countNewlines(bytes: ByteArray): Int {
        var lines = 0
        var lineBytes = 0
        for (b in bytes) {
            if (b == '\n'.code.toByte()) {
                lines++
                lineBytes = 0
            } else {
                lineBytes++
            }
        }
        if (lineBytes > 0) lines++
        return lines
    }

    private fun sampleMedia(
        filePath: String,
        fileName: String = filePath.substringAfterLast('/'),
        parentPath: String = filePath.substringBeforeLast('/', ""),
        ocrText: String? = null,
        thumbnailPath: String? = null,
        mediaDomain: String? = null,
        aigcModel: String? = null,
    ): MediaEntity = MediaEntity(
        filePath = filePath,
        fileName = fileName,
        mediaType = MediaType.IMAGE,
        capturedAtMs = 1_719_129_600_000L,
        modifiedAtMs = 1_719_129_600_000L,
        indexedAtMs = 1_719_129_600_000L,
        parentPath = parentPath,
        fileSize = 1024L,
        width = 1920,
        height = 1080,
        mimeType = "image/jpeg",
        ocrText = ocrText,
        thumbnailPath = thumbnailPath,
        mediaDomain = mediaDomain,
        aigcModel = aigcModel,
    )

    @Test
    fun `insertJsonRowWithColumns reports exact lineNumber when row has no matching table columns`() {
        val importer = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
        val table = BackupContract.byEntry.getValue("user_tags.ndjson")
        var caught: BackupException? = null
        try {
            importer.insertJsonRowWithColumns(
                db = targetDb.openHelper.writableDatabase,
                table = table,
                obj = JSONObject().put("unknown_col", "x"),
                cachedColumns = listOf("tagId", "name"),
                lineNumber = 42L,
            )
        } catch (e: BackupException) {
            caught = e
        }
        assertNotNull(caught)
        assertEquals(BackupErrorType.FIELD_TYPE, caught!!.backupError.type)
        assertEquals(42L, caught.backupError.line)
        assertEquals("user_tags.ndjson", caught.backupError.entry)
    }

    @Test
    fun `v3ZipRoundTrip_multiSpaceEmbeddingsStraddlingExportPageBoundary_preservesAllSpacesAndV37Fields`() = runTest {
        val mediaList = (1..260).map { i ->
            val path = "/photos/ms_${i.toString().padStart(4, '0')}.jpg"
            if (i == 250) {
                sampleMedia(path).copy(
                    libraryId = "lib-t7",
                    relativePath = "DCIM/ms_0250.jpg",
                    mediaKey = "mk-250",
                    isOnline = true,
                    syncTier = "PC_HIGH",
                    contentFingerprint = "fp-250",
                )
            } else {
                sampleMedia(path)
            }
        }
        sourceDb.mediaDao().insertAll(mediaList)
        sourceDb.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    faceId = 10L,
                    filePath = "/photos/ms_0250.jpg",
                    clusterId = "c-250",
                    personName = "Alice",
                    embedding = "0.1,0.2",
                    boxLeft = 0.1f,
                    boxTop = 0.2f,
                    boxRight = 0.4f,
                    boxBottom = 0.5f,
                    faceKey = "fk-250",
                    clusterUuid = "clu-250",
                ),
            ),
        )

        val spaceAlpha = "imported:semantic:siglip2_base"
        val spaceBeta = "semantic:builtin:eva02"
        val blobAlpha = EmbeddingCodec.encodeQuantized(floatArrayOf(0.8f, 0.2f, 0.1f, 0.3f))
        val blobBeta = EmbeddingCodec.encodeQuantized(floatArrayOf(0.1f, 0.9f, 0.4f, 0.2f))

        // Row 1 on ms_0001 (1 row), rows 2..499 on ms_0002..ms_0250 (249*2 = 498 rows),
        // then ms_0251 has row 500 (spaceAlpha) and row 501 (spaceBeta) straddling EXPORT_PAGE_SIZE=500.
        val embeddings = buildList {
            add(
                MediaEmbedding(
                    filePath = "/photos/ms_0001.jpg",
                    embedding = "",
                    modelVersion = 2,
                    embeddingBlob = blobBeta,
                    providerId = "builtin",
                    modelId = "eva02",
                    dimension = 4,
                    spaceId = spaceBeta,
                    codecId = EmbeddingCodec.CODEC_ID_SQ8,
                    mediaKey = "mk-1",
                    syncTier = "LOCAL",
                ),
            )
            for (i in 2..260) {
                val path = "/photos/ms_${i.toString().padStart(4, '0')}.jpg"
                add(
                    MediaEmbedding(
                        filePath = path,
                        embedding = "",
                        modelVersion = 2,
                        embeddingBlob = blobAlpha,
                        providerId = "imported",
                        modelId = "siglip2",
                        dimension = 4,
                        spaceId = spaceAlpha,
                        codecId = EmbeddingCodec.CODEC_ID_SQ8,
                        mediaKey = "mk-$i",
                        syncTier = "PC_HIGH",
                    ),
                )
                add(
                    MediaEmbedding(
                        filePath = path,
                        embedding = "",
                        modelVersion = 2,
                        embeddingBlob = blobBeta,
                        providerId = "builtin",
                        modelId = "eva02",
                        dimension = 4,
                        spaceId = spaceBeta,
                        codecId = EmbeddingCodec.CODEC_ID_SQ8,
                        mediaKey = "mk-$i",
                        syncTier = "LOCAL",
                    ),
                )
            }
        }
        sourceDb.embeddingDao().insertEmbeddings(embeddings)
        assertEquals(1 + 259 * 2, embeddings.size)

        val zipFile = tempFolder.newFile("multispace_v37.zip")
        val exporter = DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb)
        val exportResult = exporter.exportToFile(zipFile, "TestDevice")
        assertTrue("Export failed: ${exportResult.errorMessage}", exportResult.success)
        assertEquals(embeddings.size, exportResult.embeddingCount)

        val importer = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
        val importResult = importer.importFromFile(zipFile)
        assertTrue("Import failed: ${importResult.errorMessage}", importResult.success)
        assertEquals(embeddings.size, importResult.embeddingCount)
        assertEquals(embeddings.size, targetDb.embeddingDao().getPagedAfterComposite(null, null, 1000).size)
        // 2 embeddings belong to /photos/ms_0250.jpg (libraryId = "lib-t7"), forced offline on restore
        assertEquals(embeddings.size - 2, targetDb.embeddingDao().getCount())

        val boundaryPath = "/photos/ms_0251.jpg"
        val restoredAlpha = targetDb.embeddingDao().getByFilePathInSpace(boundaryPath, spaceAlpha)
        val restoredBeta = targetDb.embeddingDao().getByFilePathInSpace(boundaryPath, spaceBeta)
        assertNotNull("Expected spaceAlpha on boundary path", restoredAlpha)
        assertNotNull("Expected spaceBeta on boundary path (must not drop across 500-row boundary)", restoredBeta)
        assertEquals("mk-251", restoredAlpha!!.mediaKey)
        assertEquals("PC_HIGH", restoredAlpha.syncTier)
        assertEquals("LOCAL", restoredBeta!!.syncTier)

        val restoredExt = targetDb.mediaDao().getByFilePathLight("/photos/ms_0250.jpg")
        assertNotNull(restoredExt)
        assertEquals("lib-t7", restoredExt!!.libraryId)
        assertEquals("DCIM/ms_0250.jpg", restoredExt.relativePath)
        assertEquals("mk-250", restoredExt.mediaKey)
        assertEquals("PC_HIGH", restoredExt.syncTier)
        assertEquals("fp-250", restoredExt.contentFingerprint)
        assertFalse("Restored external media must be forced offline until mounted", restoredExt.isOnline)

        val restoredFace = targetDb.faceDao().getByFilePath("/photos/ms_0250.jpg").single()
        assertEquals("fk-250", restoredFace.faceKey)
        assertEquals("clu-250", restoredFace.clusterUuid)
    }

    @Test
    fun `insertJsonRowWithColumns_preV37MinimalBackupRows_succeedWithoutNotNullConstraintFailures`() = runTest {
        val importer = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
        val db = targetDb.openHelper.writableDatabase

        importer.insertJsonRowWithColumns(
            db = db,
            table = BackupContract.byEntry.getValue("media.ndjson"),
            obj = JSONObject()
                .put("filePath", "/legacy/a.jpg")
                .put("fileName", "a.jpg")
                .put("mediaType", "IMAGE")
                .put("capturedAtMs", 1000L)
                .put("modifiedAtMs", 1000L)
                .put("indexedAtMs", 1000L)
                .put("parentPath", "/legacy")
                .put("fileSize", 100L)
                .put("isFavorite", false)
                .put("isTrashed", false)
                .put("width", 100)
                .put("height", 100)
                .put("mimeType", "image/jpeg")
                .put("durationMs", 0L)
                .put("orientation", 0)
                .put("deletedAtMs", 0L),
        )
        importer.insertJsonRowWithColumns(
            db = db,
            table = BackupContract.byEntry.getValue("embeddings.ndjson"),
            obj = JSONObject()
                .put("filePath", "/legacy/a.jpg")
                .put("embedding", "0.1,0.2")
                .put("modelVersion", 1)
                .put("generatedAtMs", 1000L)
                .put("source", "concept")
                .put("providerId", "legacy")
                .put("modelId", "legacy")
                .put("dimension", 2)
                .put("spaceId", "semantic:legacy:v24")
                .put("generation", 1L)
                .put("codecId", "float32-le")
                .put("formatVersion", 1),
        )
        importer.insertJsonRowWithColumns(
            db = db,
            table = BackupContract.byEntry.getValue("custom_albums.ndjson"),
            obj = JSONObject()
                .put("albumId", 1L)
                .put("name", "Legacy Album")
                .put("sortOrder", 0)
                .put("createdAtMs", 1000L)
                .put("updatedAtMs", 1000L),
        )
        importer.insertJsonRowWithColumns(
            db = db,
            table = BackupContract.byEntry.getValue("custom_albums.ndjson"),
            obj = JSONObject()
                .put("albumId", 2L)
                .put("name", "Legacy Album 2")
                .put("sortOrder", 1)
                .put("createdAtMs", 1000L)
                .put("updatedAtMs", 1000L),
        )
        importer.insertJsonRowWithColumns(
            db = db,
            table = BackupContract.byEntry.getValue("user_tags.ndjson"),
            obj = JSONObject()
                .put("tagId", 1L)
                .put("name", "Travel")
                .put("normalizedName", "travel")
                .put("pinned", false)
                .put("createdAtMs", 1000L)
                .put("updatedAtMs", 1000L),
        )
        importer.insertJsonRowWithColumns(
            db = db,
            table = BackupContract.byEntry.getValue("user_tags.ndjson"),
            obj = JSONObject()
                .put("tagId", 2L)
                .put("name", "Food")
                .put("normalizedName", "food")
                .put("pinned", false)
                .put("createdAtMs", 1000L)
                .put("updatedAtMs", 1000L),
        )

        val restoredMedia = targetDb.mediaDao().getByFilePathLight("/legacy/a.jpg")
        assertNotNull(restoredMedia)
        assertTrue(restoredMedia!!.isOnline)
        assertEquals("LOCAL", restoredMedia.syncTier)

        val restoredEmbedding = targetDb.embeddingDao().getByFilePathInSpace("/legacy/a.jpg", "semantic:legacy:v24")
        assertNotNull(restoredEmbedding)
        assertEquals("LOCAL", restoredEmbedding!!.syncTier)

        val albums = targetDb.customAlbumDao().getAllAlbums()
        assertEquals(2, albums.size)
        assertFalse(albums[0].isDeleted)
        assertEquals("", albums[0].albumUuid)

        val tags = targetDb.userTagDao().getTagsWithCounts()
        assertEquals(2, tags.size)
    }

    @Test
    fun `v3ZipRoundTrip_preservesV37OrganizationAndSegmentTables_andLegacyJsonForcesExternalOffline`() = runTest {
        val localPhoto = sampleMedia("/local/photo.jpg")
        val localVideo = sampleMedia("/local/video.mp4").copy(mediaType = MediaType.VIDEO, mimeType = "video/mp4")
        val extPhoto = sampleMedia("ext://lib-t7/ext.jpg", parentPath = "ext://lib-t7").copy(
            libraryId = "lib-t7",
            relativePath = "ext.jpg",
            mediaKey = "mk-ext",
            isOnline = true,
            syncTier = "PC_HIGH",
        )
        sourceDb.mediaDao().insertAll(listOf(localPhoto, localVideo, extPhoto))
        sourceDb.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    faceId = 1L,
                    filePath = localPhoto.filePath,
                    clusterId = "c_1",
                    personName = "Alice",
                    embedding = "0.1,0.2",
                    boxLeft = 0.1f,
                    boxTop = 0.1f,
                    boxRight = 0.5f,
                    boxBottom = 0.5f,
                    faceKey = "fk-1",
                    clusterUuid = "clu-c1",
                ),
            ),
        )
        sourceDb.faceClusterDao().upsertMeta(
            FaceClusterMetaEntity(
                generation = 1L,
                clusterId = "c_1",
                personName = "Alice",
                status = FaceClusterMetaEntity.STATUS_ACTIVE,
                providerScope = "insightface",
                modelScope = "dim512",
                createdAt = 1000L,
                updatedAt = 1000L,
                clusterUuid = "clu-c1",
            ),
        )
        sourceDb.faceClusterTagDao().upsertAll(
            listOf(
                FaceClusterTagEntity("clu-c1", "family", "Family", createdAtMs = 100L, updatedAtMs = 100L, isDeleted = false),
                FaceClusterTagEntity("clu-c1", "oldnick", "OldNick", createdAtMs = 100L, updatedAtMs = 200L, isDeleted = true),
            ),
        )
        val segBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(0.5f, 0.5f, 0.1f, 0.2f))
        sourceDb.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(
                    filePath = localVideo.filePath,
                    spaceId = "imported:semantic:siglip2",
                    segmentIndex = 0,
                    startMs = 0L,
                    endMs = 4000L,
                    embeddingBlob = segBlob,
                    dimension = 4,
                    codecId = EmbeddingCodec.CODEC_ID_SQ8,
                    formatVersion = EmbeddingCodec.FORMAT_VERSION,
                    modelVersion = 2,
                    syncTier = "PC_HIGH",
                ),
            ),
        )
        val activeAlbumId = sourceDb.customAlbumDao().insertAlbum(
            CustomAlbumEntity(albumId = 10L, name = "Trips", albumUuid = "alb-trips", isDeleted = false),
        )
        sourceDb.customAlbumDao().insertAlbum(
            CustomAlbumEntity(albumId = 11L, name = "DeletedAlbum", albumUuid = "alb-del", isDeleted = true),
        )
        sourceDb.customAlbumDao().insertMembers(listOf(CustomAlbumMediaEntity(activeAlbumId, localPhoto.filePath)))
        val activeTagId = sourceDb.userTagDao().insertTag(
            UserTagEntity(tagId = 20L, name = "Nature", normalizedName = "nature", tagUuid = "tag-nature", isDeleted = false),
        )
        sourceDb.userTagDao().insertTag(
            UserTagEntity(tagId = 21L, name = "GoneTag", normalizedName = "gonetag", tagUuid = "tag-gone", isDeleted = true),
        )
        sourceDb.userTagDao().insertRefs(listOf(MediaTagRefEntity(localPhoto.filePath, activeTagId)))

        val exporter = DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb)
        val zipFile = tempFolder.newFile("full_v37_roundtrip.zip")
        val exportResult = exporter.exportToFile(zipFile, "TestDevice")
        assertTrue("Export failed: ${exportResult.errorMessage}", exportResult.success)

        val importer = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
        val zipImport = importer.importFromFile(zipFile)
        assertTrue("ZIP import failed: ${zipImport.errorMessage}", zipImport.success)

        val restoredMeta = targetDb.faceClusterDao().getMeta(1L, "c_1")
        assertNotNull(restoredMeta)
        assertEquals("clu-c1", restoredMeta!!.clusterUuid)

        val activeTags = targetDb.faceClusterTagDao().getActiveForCluster("clu-c1")
        assertEquals(listOf("family"), activeTags.map { it.normalizedTag })
        targetDb.openHelper.readableDatabase.query(
            "SELECT isDeleted FROM face_cluster_tags WHERE clusterUuid = 'clu-c1' AND normalizedTag = 'oldnick'",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
        }

        val restoredSegs = targetDb.videoSegmentEmbeddingDao().getByFilePathInSpace(localVideo.filePath, "imported:semantic:siglip2")
        assertEquals(1, restoredSegs.size)
        assertEquals(0, restoredSegs[0].segmentIndex)
        assertEquals("PC_HIGH", restoredSegs[0].syncTier)
        assertArrayEquals(segBlob, restoredSegs[0].embeddingBlob)

        val restoredAlbums = targetDb.customAlbumDao().getAllAlbums()
        assertEquals(listOf("alb-trips"), restoredAlbums.map { it.albumUuid })
        targetDb.openHelper.readableDatabase.query(
            "SELECT isDeleted FROM custom_albums WHERE albumId = 11",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
        }

        val restoredTags = targetDb.userTagDao().getTagsWithCounts()
        assertEquals(listOf("Nature"), restoredTags.map { it.name })
        targetDb.openHelper.readableDatabase.query(
            "SELECT tagUuid, isDeleted FROM user_tags WHERE tagId = 21",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("tag-gone", c.getString(0))
            assertEquals(1, c.getInt(1))
        }

        // Legacy importFromJson must also force isOnline = false for rows with libraryId != null
        val legacyJson = exporter.exportToJson("LegacyDevice")
        val legacyTarget = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Application>(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val legacyImport = DatabaseImporter(legacyTarget.mediaDao(), legacyTarget.faceDao(), legacyTarget.embeddingDao(), legacyTarget)
                .importFromJson(legacyJson)
            assertTrue("Legacy JSON import failed: ${legacyImport.errorMessage}", legacyImport.success)
            val restoredLegacyLocal = legacyTarget.mediaDao().getByFilePathLight(localPhoto.filePath)
            val restoredLegacyExt = legacyTarget.mediaDao().getByFilePathLight(extPhoto.filePath)
            assertTrue(restoredLegacyLocal!!.isOnline)
            assertFalse("Legacy importFromJson must force libraryId != null media offline", restoredLegacyExt!!.isOnline)
        } finally {
            legacyTarget.close()
        }
    }
}
