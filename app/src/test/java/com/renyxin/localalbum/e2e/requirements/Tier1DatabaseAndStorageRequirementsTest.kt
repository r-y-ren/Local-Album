package com.renyxin.localalbum.e2e.requirements

import android.app.Application
import android.content.ContentProvider
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import android.provider.DocumentsContract
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import coil.ImageLoader
import coil.fetch.SourceResult
import coil.request.Options
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.modelimport.ImportedSlotContract
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.storage.ExternalShareCache
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.PortableMediaCoilFetcher
import com.renyxin.localalbum.core.storage.PortableMediaRequest
import com.renyxin.localalbum.core.storage.PortableSubSamplingImageSource
import com.renyxin.localalbum.core.storage.SafStorageBackend
import com.renyxin.localalbum.core.storage.SeekableStorageDataSource
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbCredentialStore
import com.renyxin.localalbum.core.storage.SmbPoolConfig
import com.renyxin.localalbum.core.storage.SmbStorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.backup.BackupContract
import com.renyxin.localalbum.data.backup.DatabaseExporter
import com.renyxin.localalbum.data.backup.DatabaseImporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import com.renyxin.localalbum.data.db.entity.indexedMediaFtsOf
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

/**
 * Tier 1 Category-Partition Requirement Suite (Shared Dual-Flavor):
 * F4 (5), F5 (5), F6 (5), F14 (5), F15 (5) = 25 tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier1DatabaseAndStorageRequirementsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val harnesses = mutableListOf<SimulatedUserAppHarness>()
    private val databases = mutableListOf<AppDatabase>()

    private fun createHarness(
        config: SimulatedUserAppHarness.HarnessConfig = SimulatedUserAppHarness.HarnessConfig(),
    ): SimulatedUserAppHarness = SimulatedUserAppHarness(config).also { harnesses += it }

    private fun createRoomDb(): AppDatabase {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        return Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also { databases += it }
    }

    @After
    fun tearDown() {
        databases.asReversed().forEach { runCatching { it.close() } }
        databases.clear()
        harnesses.asReversed().forEach { runCatching { it.close() } }
        harnesses.clear()
    }

    // =========================================================================
    // F4: Room v36 -> v37, 37.json & BackupContract Parity (5 Tier 1 tests)
    // =========================================================================

    @Test
    fun f4_tier1_schema37JsonMatchesAppDatabaseAndBackupContractOneToOne() {
        val schema = RequirementsSharedFixtures.loadSchemaV37Json()
        val dbObj = schema.getJSONObject("database")
        assertEquals(37, dbObj.getInt("version"))

        val entities = dbObj.getJSONArray("entities")
        val schemaTables = (0 until entities.length())
            .map { entities.getJSONObject(it).getString("tableName") }
            .toSet()

        listOf(
            "library_volumes",
            "video_segment_embeddings",
            "face_cluster_tags",
            "sync_device_cursors",
            "lan_upgrade_checkpoints",
            "pending_portable_deltas",
        ).forEach { expected ->
            assertTrue("37.json must declare $expected", expected in schemaTables)
        }

        val included = BackupContract.tables.map { it.table }.toSet()
        val excluded = BackupContract.excludedTables.filterNot { ':' in it }.toSet()
        assertEquals(emptySet<String>(), included intersect excluded)
        assertEquals(emptySet<String>(), schemaTables - included - excluded)
        assertEquals(emptySet<String>(), (included + excluded) - schemaTables)
    }

    @Test
    fun f4_tier1_migration36To37Creates6TablesAndBackfillsLegacySpaceAndUuids() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val dbFile = tempFolder.newFile("v36_to_v37.db")
        val migrated = RequirementsSharedFixtures.openAndMigrateV36Database(ctx, dbFile, seedV36Data = true)
        migrated.use { db ->
            val createdTables = buildSet {
                db.query("SELECT name FROM sqlite_master WHERE type='table'").use { c ->
                    while (c.moveToNext()) add(c.getString(0))
                }
            }
            listOf(
                "library_volumes",
                "video_segment_embeddings",
                "face_cluster_tags",
                "sync_device_cursors",
                "lan_upgrade_checkpoints",
                "pending_portable_deltas",
            ).forEach { table ->
                assertTrue("MIGRATION_36_37 must create $table", table in createdTables)
            }

            db.query("SELECT isOnline, syncTier FROM media_items WHERE filePath='/storage/emulated/0/DCIM/v36.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
                assertEquals("LOCAL", c.getString(1))
            }
            db.query("SELECT spaceId, syncTier FROM media_embeddings WHERE filePath='/storage/emulated/0/DCIM/v36.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("semantic:legacy:v24", c.getString(0))
                assertEquals("LOCAL", c.getString(1))
            }
            db.query("SELECT spaceId FROM import_embedding_staging WHERE generation='g1' AND filePath='/storage/emulated/0/DCIM/staged.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("semantic:legacy:v24", c.getString(0))
            }
            db.query("SELECT albumUuid, isDeleted FROM custom_albums WHERE albumId=7").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("alb-7", c.getString(0))
                assertEquals(0, c.getInt(1))
            }
            db.query("SELECT tagUuid, isDeleted FROM user_tags WHERE tagId=9").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("tag-9", c.getString(0))
                assertEquals(0, c.getInt(1))
            }
            db.query("SELECT clusterUuid FROM faces WHERE faceId=1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("clu-c42", c.getString(0))
            }
            db.query("SELECT clusterUuid FROM face_cluster_meta WHERE clusterId='c42'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("clu-c42", c.getString(0))
            }

            // Composite PK (filePath, spaceId) allows second space on same filePath post-migration
            db.execSQL(
                """INSERT INTO media_embeddings(
                    filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                    providerId, modelId, dimension, spaceId, generation, codecId, formatVersion, mediaKey, syncTier
                ) VALUES (
                    '/storage/emulated/0/DCIM/v36.jpg', '0.9,0.1', 2, 2000, 'siglip2', NULL,
                    'pc_scanner', 'siglip2', 2, 'sem:siglip2:v1', 2, 'sq8-v1', 1, 'mk1', 'PC_HIGH'
                )""".trimIndent(),
            )
            db.query("SELECT COUNT(*) FROM media_embeddings WHERE filePath='/storage/emulated/0/DCIM/v36.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(2, c.getInt(0))
            }
        }
    }

    @Test
    fun f4_tier1_importMediaAndFaceStagingMatchCanonicalTablesAndMigrationColumns() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val dbFile = tempFolder.newFile("v36_staging_parity.db")
        val migrated = RequirementsSharedFixtures.openAndMigrateV36Database(ctx, dbFile, seedV36Data = false)
        migrated.use { db ->
            fun columnsOf(table: String): Set<String> = buildSet {
                db.query("PRAGMA table_info(`$table`)").use { c ->
                    val idx = c.getColumnIndexOrThrow("name")
                    while (c.moveToNext()) add(c.getString(idx))
                }
            }
            val mediaCols = columnsOf("media_items")
            val mediaStagingCols = columnsOf("import_media_staging")
            assertEquals(mediaCols + "generation", mediaStagingCols)

            val faceCols = columnsOf("faces")
            val faceStagingCols = columnsOf("import_face_staging")
            assertEquals(faceCols + setOf("stagingId", "generation"), faceStagingCols)
        }
    }

    @Test
    fun f4_tier1_databaseExporterExportsV37MultiSpaceVideoSegmentsAndFaceClusterTags() = runBlocking {
        val sourceDb = createRoomDb()
        val mediaPath = "/storage/emulated/0/DCIM/export_v37.mp4"
        sourceDb.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = mediaPath,
                    fileName = "export_v37.mp4",
                    mediaType = MediaType.VIDEO,
                    capturedAtMs = 5_000L,
                    modifiedAtMs = 5_000L,
                    parentPath = "/storage/emulated/0/DCIM",
                    fileSize = 4096L,
                    durationMs = 12_000L,
                    syncTier = "PC_HIGH",
                ),
            ),
        )
        val blobA = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f, 0f, 0f))
        val blobB = EmbeddingCodec.encodeQuantized(floatArrayOf(0f, 1f, 0f, 0f))
        sourceDb.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(
                    filePath = mediaPath,
                    embedding = "",
                    modelVersion = 1,
                    generatedAtMs = 1_000L,
                    source = "clip",
                    embeddingBlob = blobA,
                    providerId = "builtin:eva02",
                    modelId = "eva02",
                    dimension = 4,
                    spaceId = "semantic:eva02:v1",
                    generation = 1L,
                    codecId = EmbeddingCodec.CODEC_ID_SQ8,
                    formatVersion = 1,
                ),
                MediaEmbedding(
                    filePath = mediaPath,
                    embedding = "",
                    modelVersion = 1,
                    generatedAtMs = 2_000L,
                    source = "siglip2",
                    embeddingBlob = blobB,
                    providerId = "pc_scanner",
                    modelId = "siglip2",
                    dimension = 4,
                    spaceId = "sem:siglip2:v1",
                    generation = 2L,
                    codecId = EmbeddingCodec.CODEC_ID_SQ8,
                    formatVersion = 1,
                ),
            ),
        )
        sourceDb.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(
                    filePath = mediaPath,
                    spaceId = "sem:siglip2:v1",
                    segmentIndex = 0,
                    startMs = 0L,
                    endMs = 6_000L,
                    embeddingBlob = blobB,
                    dimension = 4,
                    syncTier = "PC_HIGH",
                ),
            ),
        )
        sourceDb.faceClusterTagDao().upsert(
            FaceClusterTagEntity(
                clusterUuid = "clu-10",
                normalizedTag = "家人",
                tagName = "家人",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )

        val outZip = tempFolder.newFile("export_v37.zip")
        val res = DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb)
            .exportToFile(outZip, "PixelTest")
        assertTrue(res.success)
        assertEquals(1, res.mediaCount)
        assertEquals(2, res.embeddingCount)

        ZipFile(outZip).use { zip ->
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText())
            assertEquals(3, manifest.getInt("version"))
            assertEquals(37, manifest.getInt("roomSchemaVersion"))
            val embLines = zip.getInputStream(zip.getEntry("embeddings.ndjson")).bufferedReader().readLines().filter { it.isNotBlank() }
            assertEquals(2, embLines.size)
            val segLines = zip.getInputStream(zip.getEntry("video_segment_embeddings.ndjson")).bufferedReader().readLines().filter { it.isNotBlank() }
            assertEquals(1, segLines.size)
            assertTrue(JSONObject(segLines.single()).has("embeddingBlob"))
            val tagLines = zip.getInputStream(zip.getEntry("face_cluster_tags.ndjson")).bufferedReader().readLines().filter { it.isNotBlank() }
            assertEquals(1, tagLines.size)
            assertEquals("家人", JSONObject(tagLines.single()).getString("tagName"))
        }
    }

    @Test
    fun f4_tier1_databaseImporterRestoresV37TablesAndFtsCleanly() = runBlocking {
        val sourceDb = createRoomDb()
        val targetDb = createRoomDb()
        val photo = MediaEntity(
            filePath = "/storage/emulated/0/DCIM/mountain_trip.jpg",
            fileName = "mountain_trip.jpg",
            mediaType = MediaType.IMAGE,
            capturedAtMs = 9_000L,
            modifiedAtMs = 9_000L,
            parentPath = "/storage/emulated/0/DCIM",
            fileSize = 2048L,
            ocrText = "AlpinePeak",
        )
        sourceDb.mediaDao().insertAll(listOf(photo))
        sourceDb.mediaDao().insertFtsAll(listOf(indexedMediaFtsOf(photo)))
        val vec = EmbeddingCodec.encodeQuantized(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f))
        sourceDb.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(
                    filePath = photo.filePath,
                    embedding = "",
                    modelVersion = 1,
                    generatedAtMs = 1_000L,
                    source = "siglip2",
                    embeddingBlob = vec,
                    providerId = "pc",
                    modelId = "siglip2",
                    dimension = 4,
                    spaceId = "sem:siglip2:v1",
                    generation = 1L,
                    codecId = EmbeddingCodec.CODEC_ID_SQ8,
                    formatVersion = 1,
                ),
            ),
        )
        sourceDb.faceClusterTagDao().upsert(
            FaceClusterTagEntity(clusterUuid = "clu-88", normalizedTag = "同学", tagName = "同学"),
        )

        val zipFile = tempFolder.newFile("restore_v37.zip")
        val exportRes = DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb)
            .exportToFile(zipFile, "DeviceA")
        assertTrue(exportRes.success)

        val importRes = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
            .importFromFile(zipFile)
        assertTrue("Import failed: ${importRes.errorMessage}", importRes.success)
        assertEquals(1, importRes.mediaCount)
        assertEquals(1, importRes.embeddingCount)
        assertNotNull(targetDb.mediaDao().getByFilePathLight(photo.filePath))
        assertNotNull(targetDb.embeddingDao().getByFilePathInSpace(photo.filePath, "sem:siglip2:v1"))
        assertEquals(1, targetDb.faceClusterTagDao().getActiveForCluster("clu-88").size)
        assertEquals(1, targetDb.mediaDao().getAllFtsEntries().size)
    }

    // =========================================================================
    // F5: Online-Only & Space-Scoped DAO Isolation (5 Tier 1 tests)
    // =========================================================================

    @Test
    fun f5_tier1_onlineExternalItemsVisibleAcrossTimelineHomeSnapshotSearchAndTrash() = runBlocking {
        val h = createHarness()
        val libId = "nas-f5-online"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val keepRel = "Trips/sunset_beach.jpg"
        val trashRel = "Trips/trashed_clip.mp4"
        val keepExt = MediaLocator.toExternalPath(libId, keepRel)
        val trashExt = MediaLocator.toExternalPath(libId, trashRel)

        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(
                PortableLibraryFixtures.MediaSeed(relPath = keepRel, capturedAtMs = 3_000L),
                PortableLibraryFixtures.MediaSeed(
                    relPath = trashRel,
                    mediaType = "VIDEO",
                    capturedAtMs = 2_000L,
                    isTrashed = true,
                    deletedAtMs = 2_500L,
                ),
            ),
        )
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/f5"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "F5"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
        h.database.homeMediaSnapshotDao().replaceFromCanonical(1L)

        assertEquals(1, h.database.mediaDao().getCount())
        assertEquals(1, h.database.mediaDao().getTrashedCount())
        assertEquals(listOf(keepExt), h.database.mediaDao().search("sunset").map { it.filePath })
        val homePage = h.database.homeMediaSnapshotDao().pagingSource().load(
            PagingSource.LoadParams.Refresh(key = null, loadSize = 20, placeholdersEnabled = false),
        ) as PagingSource.LoadResult.Page
        assertEquals(listOf(keepExt), homePage.data.map { it.filePath })
        assertNotNull(h.database.mediaDao().getByFilePathLight(trashExt))
    }

    @Test
    fun f5_tier1_setVolumeOnlineStateFalseHidesExternalMediaAndExternalOnlyCustomAlbums() = runBlocking {
        val h = createHarness()
        val libId = "nas-f5-offline"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        val rel = "Family/pic.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)

        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(relPath = rel, capturedAtMs = 4_000L)),
            albums = listOf(
                PortableLibraryFixtures.AlbumSeed(
                    albumUuid = "alb-ext-only-f5",
                    name = "Ext Only F5",
                    memberRelPaths = listOf(rel),
                ),
            ),
        )
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.2", share = "share"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "F5-Off"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(1, h.database.customAlbumDao().observeVisibleAlbums().first().size)

        h.database.mediaDao().setVolumeOnlineState(libId, false)
        h.database.libraryVolumeDao().setOnlineState(libId, false)

        assertEquals(0, h.database.mediaDao().getCount())
        assertTrue(h.database.mediaDao().search("pic").isEmpty())
        assertTrue(h.database.customAlbumDao().observeVisibleAlbums().first().isEmpty())
        val homePage = h.database.homeMediaSnapshotDao().pagingSource().load(
            PagingSource.LoadParams.Refresh(key = null, loadSize = 20, placeholdersEnabled = false),
        ) as PagingSource.LoadResult.Page
        assertTrue(homePage.data.isEmpty())
        assertNotNull(h.database.mediaDao().getByFilePathLight(extPath))
    }

    @Test
    fun f5_tier1_mixedLocalAndExternalAlbumRemainsVisibleWithLocalItemsWhenOffline() = runBlocking {
        val h = createHarness()
        val localItem = h.seeder.seedPhoto("DCIM/local_f5.jpg")
        val libId = "nas-f5-mixed"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        val extRel = "Trips/ext_f5.jpg"
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(relPath = extRel)),
            albums = listOf(
                PortableLibraryFixtures.AlbumSeed(
                    albumUuid = "alb-mixed-f5",
                    name = "Mixed F5",
                    memberRelPaths = listOf(extRel),
                ),
            ),
        )
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.3", share = "share"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "F5-Mixed"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
        val album = h.database.customAlbumDao().getAlbumByUuid("alb-mixed-f5")!!
        h.albumRepository.addMediaToCustomAlbum(album.albumId, listOf(localItem.filePath))

        assertEquals(2, h.database.customAlbumDao().observeDirectStats().first().single { it.albumId == album.albumId }.directMediaCount)

        h.database.mediaDao().setVolumeOnlineState(libId, false)
        assertEquals(listOf("Mixed F5"), h.database.customAlbumDao().observeVisibleAlbums().first().map { it.name })
        assertEquals(1, h.database.customAlbumDao().observeDirectStats().first().single { it.albumId == album.albumId }.directMediaCount)
    }

    @Test
    fun f5_tier1_faceClusterDaoEnsureClusterUuidInitializesCluPrefix() = runBlocking {
        val db = createRoomDb()
        db.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    filePath = "/storage/emulated/0/DCIM/face_a.jpg",
                    clusterId = "c77",
                    personName = "Bob",
                    embedding = "1,0,0,0",
                    boxLeft = 0.1f,
                    boxTop = 0.1f,
                    boxRight = 0.5f,
                    boxBottom = 0.5f,
                    detectedAtMs = 1_000L,
                    clusterUuid = null,
                ),
            ),
        )
        val uuid = db.faceClusterDao().ensureClusterUuid("c77", now = 2_000L)
        assertEquals("clu-c77", uuid)
        assertEquals("clu-c77", db.faceClusterDao().latestClusterUuid("c77"))
        val face = db.faceDao().getByFilePaths(listOf("/storage/emulated/0/DCIM/face_a.jpg")).single()
        assertEquals("clu-c77", face.clusterUuid)
    }

    @Test
    fun f5_tier1_embeddingDaoSpaceScopedCrudIsolatesSpaces() = runBlocking {
        val db = createRoomDb()
        val path = "/storage/emulated/0/DCIM/multi_space.jpg"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = path,
                    fileName = "multi_space.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    parentPath = "/storage/emulated/0/DCIM",
                    fileSize = 100L,
                ),
            ),
        )
        val vecA = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f, 0f, 0f))
        val vecB = EmbeddingCodec.encodeQuantized(floatArrayOf(0f, 1f, 0f, 0f))
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(path, "", 1, 1L, "a", vecA, "pa", "ma", 4, "spaceA", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
                MediaEmbedding(path, "", 1, 2L, "b", vecB, "pb", "mb", 4, "spaceB", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
            ),
        )

        assertEquals(listOf("spaceA", "spaceB"), db.embeddingDao().getDistinctSpaces())
        assertEquals(1, db.embeddingDao().getPagedAfterInSpace("spaceA", null, 10).size)
        assertEquals(1, db.embeddingDao().getCountInSpace("spaceB"))

        db.embeddingDao().deleteByFilePathsInSpace(listOf(path), "spaceA")
        assertNull(db.embeddingDao().getByFilePathInSpace(path, "spaceA"))
        assertNotNull(db.embeddingDao().getByFilePathInSpace(path, "spaceB"))
    }

    // =========================================================================
    // F6: Android v2 Manifest, Security & Smoke Validator (5 Tier 1 tests)
    // =========================================================================

    @Test
    fun f6_tier1_v1FullDualEncoderZipAcceptedBySecurityAndSmokeValidators() = runBlocking {
        val zip = ModelImportTestFixtures.createValidSemanticZip(tempFolder.newFile("f6_v1.zip"))
        val staged = ZipModelSecurityValidator().extractAndValidateZipFile(zip, tempFolder.newFolder("stage_f6_v1"))
        val verifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier()
        ModelContractAndSmokeValidator(runtimeVerifier = verifier).validateAndSmokeTest(staged.contentDir, staged.manifest)
        assertEquals(1, staged.manifest.schemaVersion)
        assertNull(staged.manifest.mode)
        assertTrue("visual.onnx" in verifier.recordedInputsByModel)
        assertTrue("text.onnx" in verifier.recordedInputsByModel)
    }

    @Test
    fun f6_tier1_v2TextOnlyCompanionWordPieceVocabTxtAccepted() = runBlocking {
        val zip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("f6_v2_wp.zip"),
            tokenizerType = "wordpiece",
            includeTokenTypeIds = false,
            pooling = "cls",
        )
        val staged = ZipModelSecurityValidator().extractAndValidateZipFile(zip, tempFolder.newFolder("stage_f6_v2_wp"))
        val verifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier()
        ModelContractAndSmokeValidator(runtimeVerifier = verifier).validateAndSmokeTest(staged.contentDir, staged.manifest)
        assertEquals(2, staged.manifest.schemaVersion)
        assertEquals(ModelImportSpec.MODE_TEXT_ONLY_COMPANION, staged.manifest.mode)
        val contract = staged.manifest.contract as ImportedSlotContract.SemanticClipContract
        assertEquals("wordpiece", contract.tokenizerType)
        assertEquals("cls", contract.pooling)
    }

    @Test
    fun f6_tier1_v2SentencePieceSpModelWithSkipEnglishTranslationAccepted() = runBlocking {
        val zip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("f6_v2_sp.zip"),
            tokenizerType = "sentencepiece",
            useSpModelFile = true,
            skipEnglishTranslation = true,
            pooling = "eos",
        )
        val staged = ZipModelSecurityValidator().extractAndValidateZipFile(zip, tempFolder.newFolder("stage_f6_v2_sp"))
        val verifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier()
        ModelContractAndSmokeValidator(runtimeVerifier = verifier).validateAndSmokeTest(staged.contentDir, staged.manifest)
        val contract = staged.manifest.contract as ImportedSlotContract.SemanticClipContract
        assertEquals("sentencepiece", contract.tokenizerType)
        assertTrue(contract.skipEnglishTranslation)
        assertEquals("spiece.model", staged.manifest.files["spModel"])
    }

    @Test
    fun f6_tier1_v2TokenizerJsonTwoInputBindingsAccepted() = runBlocking {
        val zip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("f6_v2_tokjson.zip"),
            tokenizerType = "sentencepiece",
            useSpModelFile = false,
            includeTokenTypeIds = false,
            pooling = "mean",
        )
        val staged = ZipModelSecurityValidator().extractAndValidateZipFile(zip, tempFolder.newFolder("stage_f6_v2_tokjson"))
        val verifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier()
        ModelContractAndSmokeValidator(runtimeVerifier = verifier).validateAndSmokeTest(staged.contentDir, staged.manifest)
        assertEquals("tokenizer.json", staged.manifest.files["tokenizerJson"])
        assertEquals(setOf("input_ids", "attention_mask"), verifier.recordedInputsByModel.getValue("text_model.onnx").keys)
    }

    @Test
    fun f6_tier1_v2ThreeInputBindingsWithTokenTypeIdsSmokeCheckAccepted() = runBlocking {
        val zip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("f6_v2_3in.zip"),
            tokenizerType = "wordpiece",
            includeTokenTypeIds = true,
            outputRank = 3,
            pooling = "first_output",
        )
        val staged = ZipModelSecurityValidator().extractAndValidateZipFile(zip, tempFolder.newFolder("stage_f6_v2_3in"))
        val verifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier()
        ModelContractAndSmokeValidator(runtimeVerifier = verifier).validateAndSmokeTest(staged.contentDir, staged.manifest)
        assertEquals(
            setOf("input_ids", "attention_mask", "token_type_ids"),
            verifier.recordedInputsByModel.getValue("text_model.onnx").keys,
        )
    }

    // =========================================================================
    // F14: smbj, MediaLocator, SmbCredentialStore & StorageBackend (5 Tier 1 tests)
    // =========================================================================

    @Test
    fun f14_tier1_mediaLocatorExternalPathRoundTripAndDeterministicKeys() {
        val ext = MediaLocator.toExternalPath("t7-main", "DCIM//2026/photo.jpg")
        assertEquals("ext://t7-main/DCIM/2026/photo.jpg", ext)
        assertEquals(MediaLocator.ExternalPathParts("t7-main", "DCIM/2026/photo.jpg"), MediaLocator.parseExternalPath(ext))

        val payload = "sample-head-data".toByteArray(StandardCharsets.UTF_8)
        val fp = MediaLocator.computeFingerprintHead(payload)
        val mk = MediaLocator.computeMediaKey("t7-main", "DCIM/2026/photo.jpg", payload.size.toLong(), fp)
        val fk = MediaLocator.computeFaceKey(mk, 0.1f, 0.2f, 0.6f, 0.8f)

        assertEquals(RequirementsSharedFixtures.independentMediaKey("t7-main", "DCIM/2026/photo.jpg", payload), mk)
        assertEquals(RequirementsSharedFixtures.independentFaceKey(mk, 0.1f, 0.2f, 0.6f, 0.8f), fk)
        assertEquals(RequirementsSharedFixtures.independentThumbRelPath("grid", mk), MediaLocator.thumbRelPath("grid", mk))
        assertEquals(RequirementsSharedFixtures.independentThumbRelPath("faces", fk), MediaLocator.thumbRelPath("faces", fk))
    }

    @Test
    fun f14_tier1_localStorageBackendCrudAtomicWriteAppendAndStat() = runBlocking {
        val root = tempFolder.newFolder("local_backend_f14")
        val backend = LocalStorageBackend("lib-local-f14", root, initialWritable = true)

        assertTrue(backend.probeWritable())
        backend.writeAtomic(".localalbum/library.json") { it.write("""{"libraryId":"lib-local-f14"}""".toByteArray()) }
        assertTrue(backend.exists(".localalbum/library.json"))
        val stat = backend.stat(".localalbum/library.json")
        assertNotNull(stat)
        assertFalse(stat!!.isDirectory)

        backend.appendLine(".localalbum/deltas/dev1.ndjson", """{"opId":"1"}""")
        backend.appendLine(".localalbum/deltas/dev1.ndjson", """{"opId":"2"}""")
        val lines = backend.openInputStream(".localalbum/deltas/dev1.ndjson").bufferedReader().readLines()
        assertEquals(2, lines.size)

        val bytes = ByteArray(128) { it.toByte() }
        backend.writeAtomic("media/clip.bin") { it.write(bytes) }
        backend.openRandomAccess("media/clip.bin").use { reader ->
            val buf = ByteArray(16)
            assertEquals(16, reader.readAt(32L, buf, 0, 16))
            assertArrayEquals(bytes.copyOfRange(32, 48), buf)
        }
        assertTrue(backend.deleteFile("media/clip.bin"))
        assertFalse(backend.exists("media/clip.bin"))
    }

    @Test
    fun f14_tier1_safStorageBackendStreamRandomAccessAndAtomicWrite() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val safRoot = tempFolder.newFolder("saf_root_f14")
        org.robolectric.Shadows.shadowOf(ctx).grantPermissions(android.Manifest.permission.MANAGE_DOCUMENTS)
        val grantedCtx = object : android.content.ContextWrapper(ctx) {
            override fun checkCallingOrSelfUriPermission(uri: android.net.Uri?, modeFlags: Int): Int =
                if (uri?.authority == RequirementsSharedFixtures.TempDirDocumentsProvider.AUTHORITY) {
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                } else {
                    super.checkCallingOrSelfUriPermission(uri, modeFlags)
                }

            override fun checkCallingUriPermission(uri: android.net.Uri?, modeFlags: Int): Int =
                if (uri?.authority == RequirementsSharedFixtures.TempDirDocumentsProvider.AUTHORITY) {
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                } else {
                    super.checkCallingUriPermission(uri, modeFlags)
                }

            override fun checkCallingOrSelfPermission(permission: String): Int =
                if (permission == android.Manifest.permission.MANAGE_DOCUMENTS) {
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                } else {
                    super.checkCallingOrSelfPermission(permission)
                }

            override fun checkCallingPermission(permission: String): Int =
                if (permission == android.Manifest.permission.MANAGE_DOCUMENTS) {
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                } else {
                    super.checkCallingPermission(permission)
                }
        }
        val provider = RequirementsSharedFixtures.TempDirDocumentsProvider()
        val info = ProviderInfo().apply {
            authority = RequirementsSharedFixtures.TempDirDocumentsProvider.AUTHORITY
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
            exported = true
            grantUriPermissions = true
        }
        ShadowContentResolver.registerProviderInternal(
            RequirementsSharedFixtures.TempDirDocumentsProvider.AUTHORITY,
            provider.asRobolectricContentProvider(grantedCtx, info),
        )
        val treeUri = RequirementsSharedFixtures.TempDirDocumentsProvider.configureRoot("f14_rw", safRoot, readOnly = false)
        val safBackend = SafStorageBackend(grantedCtx, "lib-saf-f14", treeUri, initialWritable = false)
        assertTrue(safBackend.probeWritable())

        val content = ByteArray(512) { (it * 7).toByte() }
        safBackend.writeAtomic("DCIM/saf_photo.bin") { it.write(content) }
        assertTrue(safBackend.exists("DCIM/saf_photo.bin"))
        assertEquals(512L, safBackend.stat("DCIM/saf_photo.bin")!!.byteSize)

        safBackend.openRandomAccess("DCIM/saf_photo.bin").use { reader ->
            val slice = ByteArray(32)
            assertEquals(32, reader.readAt(128L, slice, 0, 32))
            assertArrayEquals(content.copyOfRange(128, 160), slice)
        }
        assertTrue(safBackend.listFiles("DCIM").any { it.name == "saf_photo.bin" })
        assertTrue(safBackend.deleteFile("DCIM/saf_photo.bin"))
    }

    @Test
    fun f14_tier1_smbStorageBackendAndSmbConnectionPoolReuseSession() = runBlocking {
        val factory = RequirementsSharedFixtures.RecordingSmbSessionFactory()
        val pool = SmbConnectionPool(
            config = SmbPoolConfig(maxSessionsPerShare = 2, idleTtlMs = 60_000L, retryBackoffMs = listOf(1L)),
            sessionFactory = factory,
            sleeper = {},
        )
        try {
            val vol = LibraryVolumeEntity(
                libraryId = "lib-smb-f14",
                alias = "NAS",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.10",
                smbShare = "Photos",
            )
            val backend = SmbStorageBackend(vol, pool)
            backend.writeAtomic("a.txt") { it.write("hello-smb".toByteArray()) }
            val text1 = backend.openInputStream("a.txt").bufferedReader().use { it.readText() }
            val text2 = backend.openInputStream("a.txt").bufferedReader().use { it.readText() }
            assertEquals("hello-smb", text1)
            assertEquals("hello-smb", text2)
            assertEquals("Pool must reuse idle SMB session across sequential operations", 1, factory.openedCount.get())
        } finally {
            pool.close()
        }
    }

    @Test
    fun f14_tier1_smbCredentialStoreAesGcmEncryptDecryptAndDelete() {
        val dir = tempFolder.newFolder("creds_f14")
        val store = SmbCredentialStore(dir, SmbCredentialStore.InMemoryAeadCipherDelegate())
        store.putSecret("nas-cred-1", "Pass#2026!".toCharArray())
        assertTrue(store.hasSecret("nas-cred-1"))
        val encryptedText = dir.listFiles()!!.single().readBytes().toString(StandardCharsets.UTF_8)
        assertFalse(encryptedText.contains("Pass#2026!"))
        assertEquals("Pass#2026!", String(store.getSecret("nas-cred-1")!!))
        assertTrue(store.deleteSecret("nas-cred-1"))
        assertFalse(store.hasSecret("nas-cred-1"))
        assertNull(store.getSecret("nas-cred-1"))
    }

    // =========================================================================
    // F15: Streaming Media & Fail-Closed Purge (5 Tier 1 tests)
    // =========================================================================

    @Test
    fun f15_tier1_seekableStorageDataSourceSequentialAndRandomSeekReads() = runBlocking {
        val payload = ByteArray(700_000) { (it % 239).toByte() }
        val backend = FakeStorageBackend("stream-lib", StorageChannel.SMB)
        backend.putBytes("videos/sample#1.mp4", payload)
        val registry = StorageBackendRegistry().apply { register(backend) }
        val extPath = MediaLocator.toExternalPath("stream-lib", "videos/sample#1.mp4")

        val ds = SeekableStorageDataSource(registry)
        val spec = DataSpec.Builder()
            .setUri(SeekableStorageDataSource.toMedia3Uri(extPath))
            .setKey(extPath)
            .setPosition(300_000L)
            .setLength(4096L)
            .build()
        assertEquals(4096L, ds.open(spec))
        val out = ByteArray(4096)
        var readTotal = 0
        while (readTotal < out.size) {
            val n = ds.read(out, readTotal, out.size - readTotal)
            assertTrue(n > 0)
            readTotal += n
        }
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(8), 0, 8))
        assertArrayEquals(payload.copyOfRange(300_000, 304_096), out)
        ds.close()
    }

    @Test
    fun f15_tier1_portableMediaCoilFetcherPrefersWebpThumbThenFallsBackToOriginalStream() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val backend = FakeStorageBackend("coil-f15", StorageChannel.SAF)
        val originalBytes = ByteArray(256) { 0x2A }
        val mk = MediaLocator.computeMediaKey(
            "coil-f15",
            "DCIM/pic.jpg",
            originalBytes.size.toLong(),
            MediaLocator.computeFingerprintHead(originalBytes),
        )
        backend.putBytes("DCIM/pic.jpg", originalBytes)
        val thumbRel = MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, mk)
        backend.putBytes(thumbRel, PortableLibraryFixtures.minimalPngBytes())

        val registry = StorageBackendRegistry().apply { register(backend) }
        val loader = ImageLoader.Builder(ctx).build()
        val factory = PortableMediaCoilFetcher.Factory(ctx, registry) { mk }

        val thumbRes = factory.create(
            PortableMediaRequest("ext://coil-f15/DCIM/pic.jpg", ThumbnailIdentity.SIZE_GRID),
            Options(ctx),
            loader,
        )!!.fetch() as SourceResult
        assertEquals("image/webp", thumbRes.mimeType)
        thumbRes.source.close()

        backend.delete(thumbRel)
        val origRes = factory.create(
            PortableMediaRequest("ext://coil-f15/DCIM/pic.jpg", ThumbnailIdentity.SIZE_GRID),
            Options(ctx),
            loader,
        )!!.fetch() as SourceResult
        assertEquals("image/jpeg", origRes.mimeType)
        origRes.source.close()
    }

    @Test
    fun f15_tier1_portableSubSamplingImageSourceProvidesRegionDecoderAndClosesCleanly() = runBlocking {
        val backend = FakeStorageBackend("sub-f15", StorageChannel.SAF)
        val pngBytes = ByteArrayOutputStream().use { baos ->
            val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
            bmp.recycle()
            baos.toByteArray()
        }
        backend.putBytes("photos/hi.png", pngBytes)
        val registry = StorageBackendRegistry().apply { register(backend) }
        val shareCache = ExternalShareCache(tempFolder.newFolder("share_sub"), registry)

        var closedCount = 0
        val source = PortableSubSamplingImageSource(
            extPath = "ext://sub-f15/photos/hi.png",
            backendRegistry = registry,
            shareCache = shareCache,
            onClose = { closedCount++ },
        )
        val decoder = source.decoder()
        assertNotNull(decoder)
        assertEquals(1, shareCache.cachedFileCount())
        source.close()
        source.close()
        assertEquals(1, closedCount)
    }

    @Test
    fun f15_tier1_externalShareCacheStoresAndServesBoundedCacheFile() = runBlocking {
        val backend = FakeStorageBackend("share-f15", StorageChannel.SMB)
        val payload = "share-content-2026".toByteArray(StandardCharsets.UTF_8)
        backend.putBytes("DCIM/share.jpg", payload)
        val registry = StorageBackendRegistry().apply { register(backend) }
        val cacheDir = tempFolder.newFolder("ext_share_f15")
        val cache = ExternalShareCache(cacheDir = cacheDir, backendRegistry = registry)

        val cached = cache.getOrFetch("ext://share-f15/DCIM/share.jpg")
        assertNotNull(cached)
        assertTrue(cached!!.startsWith(cacheDir))
        assertArrayEquals(payload, cached.readBytes())
        assertEquals(payload.size.toLong(), cache.currentTotalBytes())
    }

    @Test
    fun f15_tier1_trashPermanentDeletePartitionsLocalVsExternalPurge() = runBlocking {
        val h = createHarness()
        val localTrash = h.seeder.seedPhoto("DCIM/local_trash_f15.jpg", isTrashed = true, deletedAtMs = 1_000L)
        val libId = "trash-f15"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val extRel = "Trips/ext_trash_f15.jpg"
        val extPath = MediaLocator.toExternalPath(libId, extRel)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(relPath = extRel, isTrashed = true, deletedAtMs = 1_000L)),
        )
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/f15"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "TrashF15"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)

        val result = h.albumRepository.permanentlyDelete(listOf(localTrash.filePath, extPath))
        assertEquals(2, result.requested)
        assertEquals(2, result.completed)
        assertFalse(File(localTrash.filePath).exists())
        assertFalse(backend.exists(extRel))
        assertNull(h.database.mediaDao().getByFilePathLight(localTrash.filePath))
        assertNull(h.database.mediaDao().getByFilePathLight(extPath))
    }
}
