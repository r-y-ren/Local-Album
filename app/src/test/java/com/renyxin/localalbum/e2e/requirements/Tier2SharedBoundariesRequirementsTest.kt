package com.renyxin.localalbum.e2e.requirements

import android.app.Application
import android.content.ContentProvider
import android.content.pm.ProviderInfo
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.index.ScanRootPolicy
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelManifestParser
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportException
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.portable.ColdArchiveMigrator
import com.renyxin.localalbum.core.portable.ExternalTrashPurgePort
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.portable.VolumeMountMonitor
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.storage.ExternalShareCache
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SafStorageBackend
import com.renyxin.localalbum.core.storage.SeekableMediaReader
import com.renyxin.localalbum.core.storage.SeekableStorageDataSource
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbPoolConfig
import com.renyxin.localalbum.core.storage.SmbShareKey
import com.renyxin.localalbum.core.storage.SmbStorageBackend
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.core.storage.StorageEntry
import com.renyxin.localalbum.core.storage.StorageFileStat
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.backup.BackupContract
import com.renyxin.localalbum.data.backup.DatabaseExporter
import com.renyxin.localalbum.data.backup.DatabaseImporter
import com.renyxin.localalbum.data.backup.PortableArchiveExporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.PendingPortableDeltaEntity
import com.renyxin.localalbum.data.db.entity.SyncDeviceCursorEntity
import com.renyxin.localalbum.data.repo.PhysicalFileDeletion
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.ui.Screen
import com.renyxin.localalbum.ui.resolveEditionScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Tier 2 Boundary Value Analysis & Robustness Suite (Shared Dual-Flavor):
 * F4 (5), F5 (5), F6 (5), F14 (5), F15 (5), F16 (5), F17-shared (4), F18 (5), F19 (5), F23-shared (3), F24 (5) = 52 tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier2SharedBoundariesRequirementsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val harnesses = mutableListOf<SimulatedUserAppHarness>()
    private val databases = mutableListOf<AppDatabase>()
    private val scopes = mutableListOf<CoroutineScope>()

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
        scopes.asReversed().forEach { runCatching { it.cancel() } }
        scopes.clear()
        harnesses.asReversed().forEach { runCatching { it.close() } }
        harnesses.clear()
    }

    // =========================================================================
    // F4 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f4_tier2_preV37MinimalNdjsonBackupRestoresWithoutConstraintError() = runBlocking {
        val targetDb = createRoomDb()
        val minimalZip = RequirementsSharedFixtures.createPreV37MinimalBackupZip(tempFolder.newFile("pre_v37.zip"))
        val res = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb)
            .importFromFile(minimalZip)
        assertTrue("Pre-v37 minimal backup must restore cleanly: ${res.errorMessage}", res.success)
        val media = targetDb.mediaDao().getByFilePathLight("/storage/emulated/0/DCIM/old_phone.jpg")
        assertNotNull(media)
        assertTrue(media!!.isOnline)
        assertEquals("LOCAL", media.syncTier)
        assertNotNull(
            targetDb.embeddingDao().getByFilePathInSpace(
                "/storage/emulated/0/DCIM/old_phone.jpg",
                "semantic:legacy:v24",
            ),
        )
    }

    @Test
    fun f4_tier2_over500MultiSpaceEmbeddingsExport100PercentViaCompositeKeyset() = runBlocking {
        val db = createRoomDb()
        val mediaList = (0 until 300).map { i ->
            MediaEntity(
                filePath = "/storage/emulated/0/DCIM/item_%03d.jpg".format(i),
                fileName = "item_%03d.jpg".format(i),
                mediaType = MediaType.IMAGE,
                capturedAtMs = 1_000L + i,
                modifiedAtMs = 1_000L + i,
                parentPath = "/storage/emulated/0/DCIM",
                fileSize = 512L,
            )
        }
        db.mediaDao().insertAll(mediaList)
        val blob = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f, 0f, 0f))
        val embList = mediaList.flatMap { m ->
            listOf(
                MediaEmbedding(m.filePath, "", 1, 1L, "a", blob, "pa", "ma", 4, "space_alpha", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
                MediaEmbedding(m.filePath, "", 1, 2L, "b", blob, "pb", "mb", 4, "space_beta", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
            )
        }
        db.embeddingDao().insertEmbeddings(embList)

        val outZip = tempFolder.newFile("export_600_embs.zip")
        val exportRes = DatabaseExporter(db.mediaDao(), db.faceDao(), db.embeddingDao(), db).exportToFile(outZip, "Dev")
        assertTrue(exportRes.success)
        assertEquals(600, exportRes.embeddingCount)

        ZipFile(outZip).use { zip ->
            val lines = zip.getInputStream(zip.getEntry("embeddings.ndjson")).bufferedReader().readLines().filter { it.isNotBlank() }
            assertEquals(600, lines.size)
        }
    }

    @Test
    fun f4_tier2_v3RestoreForcesExternalMediaOfflineAndExcludesFromHomeSnapshot() = runBlocking {
        val sourceDb = createRoomDb()
        val targetDb = createRoomDb()
        val local = MediaEntity("/storage/emulated/0/DCIM/loc.jpg", "loc.jpg", MediaType.IMAGE, 2_000L, 2_000L, parentPath = "/storage/emulated/0/DCIM", fileSize = 100L)
        val external = MediaEntity("ext://t7/Trips/ext.jpg", "ext.jpg", MediaType.IMAGE, 3_000L, 3_000L, parentPath = "ext://t7/Trips", fileSize = 100L, libraryId = "t7", relativePath = "Trips/ext.jpg", isOnline = true)
        sourceDb.mediaDao().insertAll(listOf(local, external))

        val zipFile = tempFolder.newFile("ext_restore_v3.zip")
        assertTrue(DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb).exportToFile(zipFile).success)

        val importRes = DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb).importFromFile(zipFile)
        assertTrue(importRes.success)
        assertTrue(targetDb.mediaDao().getByFilePathLight(local.filePath)!!.isOnline)
        assertFalse(targetDb.mediaDao().getByFilePathLight(external.filePath)!!.isOnline)

        val homePage = targetDb.homeMediaSnapshotDao().pagingSource().load(
            PagingSource.LoadParams.Refresh(null, 50, false),
        ) as PagingSource.LoadResult.Page
        assertEquals(listOf(local.filePath), homePage.data.map { it.filePath })
    }

    @Test
    fun f4_tier2_v3RestoreResetsTransientSyncAndCheckpointTables() = runBlocking {
        val sourceDb = createRoomDb()
        val targetDb = createRoomDb()
        sourceDb.mediaDao().insertAll(listOf(MediaEntity("/storage/emulated/0/DCIM/s.jpg", "s.jpg", MediaType.IMAGE, 1L, 1L, parentPath = "/storage/emulated/0/DCIM", fileSize = 10L)))

        // Pre-populate transient tables in targetDb before restore
        targetDb.libraryVolumeDao().upsert(LibraryVolumeEntity("old-vol", "Old", LibraryVolumeEntity.TRANSPORT_SMB, smbHost = "1.2.3.4", smbShare = "s", isOnline = true))
        targetDb.syncDeviceCursorDao().upsert(SyncDeviceCursorEntity("old-vol", "dev1", 128L, "op-1", 1L))
        targetDb.lanUpgradeCheckpointDao().upsert(LanUpgradeCheckpointEntity("/storage/emulated/0/DCIM/s.jpg", "sess1", "VIDEO", 1, "UPLOADING", 1L))
        targetDb.pendingPortableDeltaDao().insert(PendingPortableDeltaEntity(libraryId = "old-vol", opId = "op-p", opType = PortableDeltaCodec.OP_FAVORITE, payloadJson = "{}", createdAtMs = 1L))

        val zipFile = tempFolder.newFile("transient_reset.zip")
        assertTrue(DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb).exportToFile(zipFile).success)
        assertTrue(DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb).importFromFile(zipFile).success)

        assertTrue(targetDb.libraryVolumeDao().getAll().isEmpty())
        assertTrue(targetDb.syncDeviceCursorDao().getForLibrary("old-vol").isEmpty())
        assertNull(targetDb.lanUpgradeCheckpointDao().get("/storage/emulated/0/DCIM/s.jpg"))
        assertEquals(0, targetDb.pendingPortableDeltaDao().countForLibrary("old-vol"))
    }

    @Test
    fun f4_tier2_videoSegmentEmbeddingsBlobColumnDeclaredInBackupContract() {
        val schema = RequirementsSharedFixtures.loadSchemaV37Json()
        val entities = schema.getJSONObject("database").getJSONArray("entities")
        val blobColumnsByTable = buildMap<String, Set<String>> {
            for (i in 0 until entities.length()) {
                val ent = entities.getJSONObject(i)
                val fields = ent.getJSONArray("fields")
                val blobs = buildSet {
                    for (j in 0 until fields.length()) {
                        val f = fields.getJSONObject(j)
                        if (f.optString("affinity") == "BLOB") add(f.getString("columnName"))
                    }
                }
                put(ent.getString("tableName"), blobs)
            }
        }
        assertEquals(setOf("embeddingBlob"), BackupContract.byEntry.getValue("video_segment_embeddings.ndjson").blobColumns)
        BackupContract.tables.forEach { table ->
            assertEquals("BLOB mismatch on ${table.table}", blobColumnsByTable[table.table] ?: emptySet<String>(), table.blobColumns)
        }
    }

    // =========================================================================
    // F5 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f5_tier2_getPathsOutsideGenerationNeverReturnsExternalLibraryRows() = runBlocking {
        val db = createRoomDb()
        db.mediaDao().insertAll(
            listOf(
                MediaEntity("/storage/emulated/0/DCIM/orphan.jpg", "orphan.jpg", MediaType.IMAGE, 1L, 1L, parentPath = "/storage/emulated/0/DCIM", fileSize = 10L, scanGeneration = 1L),
                MediaEntity("ext://t7/DCIM/ext.jpg", "ext.jpg", MediaType.IMAGE, 1L, 1L, parentPath = "ext://t7/DCIM", fileSize = 10L, libraryId = "t7", relativePath = "DCIM/ext.jpg", scanGeneration = 1L),
            ),
        )
        val orphans = db.mediaDao().getPathsOutsideGeneration(generation = 99L, limit = 50)
        assertEquals(listOf("/storage/emulated/0/DCIM/orphan.jpg"), orphans)
    }

    @Test
    fun f5_tier2_getExpiredTrashPathsAfterNeverReturnsExternalLibraryRows() = runBlocking {
        val db = createRoomDb()
        db.mediaDao().insertAll(
            listOf(
                MediaEntity("/storage/emulated/0/DCIM/loc_exp.jpg", "loc_exp.jpg", MediaType.IMAGE, 1L, 1L, parentPath = "/storage/emulated/0/DCIM", fileSize = 10L, isTrashed = true, deletedAtMs = 100L),
                MediaEntity("ext://t7/DCIM/ext_exp.jpg", "ext_exp.jpg", MediaType.IMAGE, 1L, 1L, parentPath = "ext://t7/DCIM", fileSize = 10L, isTrashed = true, deletedAtMs = 100L, libraryId = "t7", relativePath = "DCIM/ext_exp.jpg"),
            ),
        )
        val expired = db.mediaDao().getExpiredTrashPathsAfter(before = 5_000L, afterPath = "", limit = 50)
        assertEquals(listOf("/storage/emulated/0/DCIM/loc_exp.jpg"), expired)
    }

    @Test
    fun f5_tier2_deletedCustomAlbumRemainsHiddenEvenWhenMembersOnline() = runBlocking {
        val db = createRoomDb()
        val p = "/storage/emulated/0/DCIM/online.jpg"
        db.mediaDao().insertAll(listOf(MediaEntity(p, "online.jpg", MediaType.IMAGE, 1L, 1L, parentPath = "/storage/emulated/0/DCIM", fileSize = 10L, isOnline = true)))
        val id = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "Tombstoned", albumUuid = "alb-del", isDeleted = true, createdAtMs = 1L, updatedAtMs = 1L))
        db.customAlbumDao().insertMembers(listOf(com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity(albumId = id, filePath = p, addedAtMs = 1L)))
        assertTrue(db.customAlbumDao().observeVisibleAlbums().first().isEmpty())
    }

    @Test
    fun f5_tier2_deleteByFilePathsInSpaceALeavesSpaceBIntact() = runBlocking {
        val db = createRoomDb()
        val p = "/storage/emulated/0/DCIM/a.jpg"
        val blob = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f, 0f, 0f))
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(p, "", 1, 1L, "a", blob, "pa", "ma", 4, "spaceA", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
                MediaEmbedding(p, "", 1, 2L, "b", blob, "pb", "mb", 4, "spaceB", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
            ),
        )
        db.embeddingDao().deleteByFilePathsInSpace(listOf(p), "spaceA")
        assertNull(db.embeddingDao().getByFilePathInSpace(p, "spaceA"))
        assertNotNull(db.embeddingDao().getByFilePathInSpace(p, "spaceB"))
    }

    @Test
    fun f5_tier2_homeMediaSnapshotDaoExcludesOfflineRows() = runBlocking {
        val db = createRoomDb()
        db.mediaDao().insertAll(
            listOf(
                MediaEntity("/storage/emulated/0/DCIM/on.jpg", "on.jpg", MediaType.IMAGE, 2L, 2L, parentPath = "/storage/emulated/0/DCIM", fileSize = 10L, isOnline = true),
                MediaEntity("ext://t7/DCIM/off.jpg", "off.jpg", MediaType.IMAGE, 3L, 3L, parentPath = "ext://t7/DCIM", fileSize = 10L, libraryId = "t7", isOnline = false),
            ),
        )
        db.homeMediaSnapshotDao().replaceFromCanonical(1L)
        val page = db.homeMediaSnapshotDao().pagingSource().load(
            PagingSource.LoadParams.Refresh(null, 50, false),
        ) as PagingSource.LoadResult.Page
        assertEquals(listOf("/storage/emulated/0/DCIM/on.jpg"), page.data.map { it.filePath })
    }

    // =========================================================================
    // F6 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f6_tier2_v1MissingVisualModelRejected() {
        val noVisual = JSONObject(ModelImportTestFixtures.semanticManifestJson()).apply {
            getJSONObject("files").remove("visualModel")
        }.toString()
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            ImportedModelManifestParser.parse(noVisual)
        }
    }

    @Test
    fun f6_tier2_v2TextModelZeroOrFourInputsRejected(): Unit = runBlocking {
        val validator = ZipModelSecurityValidator()
        val verifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier()
        val smoke = ModelContractAndSmokeValidator(runtimeVerifier = verifier)

        // 0 inputs
        val zeroInOnnx = ModelImportTestFixtures.buildMinimalOnnxProtoBytes(
            nodes = listOf(
                ModelImportTestFixtures.OnnxNodeDef(
                    opType = "Constant",
                    inputs = emptyList(),
                    outputs = listOf("last_hidden_state"),
                ),
            ),
            inputs = emptyList(),
            outputs = listOf(
                ModelImportTestFixtures.OnnxTensorDef(
                    name = "last_hidden_state",
                    elemType = ModelImportTestFixtures.OnnxElemType.FLOAT,
                    dims = listOf(ModelImportTestFixtures.OnnxDim.Symbolic("batch_size"), ModelImportTestFixtures.OnnxDim.Fixed(768L)),
                ),
            ),
        )
        val zip0 = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("f6_0in.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(attentionMaskName = null).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to zeroInOnnx,
                "tokenizer.json" to ModelImportTestFixtures.minimalTokenizerJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val stage0 = validator.extractAndValidateZipFile(zip0, tempFolder.newFolder("st_0in"))
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            runBlocking { smoke.validateAndSmokeTest(stage0.contentDir, stage0.manifest) }
        }

        // 4 inputs
        val fourInOnnx = ModelImportTestFixtures.buildMultiInputTextOnnxBytes(
            inputSpecs = listOf(
                "input_ids" to ModelImportTestFixtures.OnnxElemType.INT64,
                "attention_mask" to ModelImportTestFixtures.OnnxElemType.INT64,
                "token_type_ids" to ModelImportTestFixtures.OnnxElemType.INT64,
                "position_ids" to ModelImportTestFixtures.OnnxElemType.INT64,
            ),
        )
        val zip4 = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("f6_4in.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(tokenTypeIdsName = "token_type_ids").toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to fourInOnnx,
                "tokenizer.json" to ModelImportTestFixtures.minimalTokenizerJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val stage4 = validator.extractAndValidateZipFile(zip4, tempFolder.newFolder("st_4in"))
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            runBlocking { smoke.validateAndSmokeTest(stage4.contentDir, stage4.manifest) }
        }
        Unit
    }

    @Test
    fun f6_tier2_v2MissingDeclaredAttentionMaskOrTokenTypeIdsRejected(): Unit = runBlocking {
        val oneInOnnx = ModelImportTestFixtures.buildMultiInputTextOnnxBytes(
            inputSpecs = listOf("input_ids" to ModelImportTestFixtures.OnnxElemType.INT64),
        )
        val zipMissingMask = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("f6_missing_mask.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(attentionMaskName = "attention_mask").toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to oneInOnnx,
                "tokenizer.json" to ModelImportTestFixtures.minimalTokenizerJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val stageMask = ZipModelSecurityValidator().extractAndValidateZipFile(zipMissingMask, tempFolder.newFolder("st_mmask"))
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            runBlocking {
                ModelContractAndSmokeValidator(runtimeVerifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier())
                    .validateAndSmokeTest(stageMask.contentDir, stageMask.manifest)
            }
        }

        val twoInOnnx = ModelImportTestFixtures.buildMultiInputTextOnnxBytes(
            inputSpecs = listOf(
                "input_ids" to ModelImportTestFixtures.OnnxElemType.INT64,
                "attention_mask" to ModelImportTestFixtures.OnnxElemType.INT64,
            ),
        )
        val zipMissingTt = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("f6_missing_tt.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(tokenTypeIdsName = "token_type_ids").toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to twoInOnnx,
                "tokenizer.json" to ModelImportTestFixtures.minimalTokenizerJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val stageTt = ZipModelSecurityValidator().extractAndValidateZipFile(zipMissingTt, tempFolder.newFolder("st_mtt"))
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            runBlocking {
                ModelContractAndSmokeValidator(runtimeVerifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier())
                    .validateAndSmokeTest(stageTt.contentDir, stageTt.manifest)
            }
        }
        Unit
    }

    @Test
    fun f6_tier2_corruptSpModelInvalidUtf8VocabAndOver32MiBTextAssetRejected(): Unit = runBlocking {
        val validator = ZipModelSecurityValidator()
        val smoke = ModelContractAndSmokeValidator(runtimeVerifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier())

        val badSpZip = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("f6_bad_sp.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    filesOverride = mapOf("textModel" to "text_model.onnx", "spModel" to "spiece.model"),
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "spiece.model" to byteArrayOf(0x00, 0x7F),
            ),
        )
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            runBlocking {
                val badSpStaged = validator.extractAndValidateZipFile(badSpZip, tempFolder.newFolder("st_bad_sp"))
                smoke.validateAndSmokeTest(badSpStaged.contentDir, badSpStaged.manifest)
            }
        }

        val badUtf8Zip = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("f6_bad_utf8.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    tokenizerType = "wordpiece",
                    filesOverride = mapOf("textModel" to "text_model.onnx", "vocabTxt" to "vocab.txt"),
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "vocab.txt" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()),
            ),
        )
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            runBlocking {
                val badUtf8Staged = validator.extractAndValidateZipFile(badUtf8Zip, tempFolder.newFolder("st_bad_utf8"))
                smoke.validateAndSmokeTest(badUtf8Staged.contentDir, badUtf8Staged.manifest)
            }
        }

        val hugeVocab = ByteArray(33 * 1024 * 1024) { 'a'.code.toByte() }
        val oversizeZip = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("f6_oversize_txt.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    tokenizerType = "wordpiece",
                    filesOverride = mapOf("textModel" to "text_model.onnx", "vocabTxt" to "vocab.txt"),
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "vocab.txt" to hugeVocab,
            ),
        )
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            runBlocking { validator.extractAndValidateZipFile(oversizeZip, tempFolder.newFolder("st_oversize")) }
        }
        Unit
    }

    @Test
    fun f6_tier2_zipSlipSymlinkAndZipBombRejectedBeforeStagingCommit() {
        val validator = ZipModelSecurityValidator()
        val slip = ModelImportTestFixtures.createZipSlipPackage(tempFolder.newFile("f6_slip.zip"))
        val symlink = ModelImportTestFixtures.createSymlinkZipPackage(tempFolder.newFile("f6_symlink.zip"))
        val bomb = ModelImportTestFixtures.createZipBombPackage(tempFolder.newFile("f6_bomb.zip"), uncompressedBytes = 16 * 1024 * 1024)

        listOf(slip, symlink, bomb).forEachIndexed { idx, file ->
            val targetDir = tempFolder.newFolder("st_sec_$idx")
            RequirementsSharedFixtures.assertThrows<ModelImportException> {
                runBlocking { validator.extractAndValidateZipFile(file, targetDir) }
            }
        }
    }

    // =========================================================================
    // F14 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f14_tier2_mediaLocatorRejectsBackslashTraversalAndNulBytes() {
        listOf("a\\b.jpg", "../secret.jpg", "a/../b.jpg", "", "   ", "a\u0000b.jpg").forEach { bad ->
            RequirementsSharedFixtures.assertThrows<IllegalArgumentException> {
                MediaLocator.normalizeRelativePath(bad)
            }
        }
        assertNull(MediaLocator.parseExternalPath("ext://lib/../evil.jpg"))
        assertNull(MediaLocator.parseExternalPath("ext://lib/a\\b.jpg"))
        assertNull(MediaLocator.parseExternalPath("ext://lib/a\u0000b.jpg"))
    }

    @Test
    fun f14_tier2_smbConnectionPoolEnforcesMax2SessionsAnd60sIdleTtl() = runBlocking {
        val defaults = SmbPoolConfig()
        assertEquals(2, defaults.maxSessionsPerShare)
        assertEquals(60_000L, defaults.idleTtlMs)

        var nowMs = 1_000L
        val factory = RequirementsSharedFixtures.RecordingSmbSessionFactory()
        val pool = SmbConnectionPool(config = defaults, sessionFactory = factory, clockMs = { nowMs }, sleeper = {})
        try {
            val ep = SmbShareKey("nas.local", 445, "Media")
            val l1 = pool.acquireLease(ep)
            val l2 = pool.acquireLease(ep)
            assertEquals(2, factory.maxActive.get())

            val started = CompletableDeferred<Unit>()
            val third = async {
                started.complete(Unit)
                pool.acquireLease(ep)
            }
            started.await()
            yield()
            assertFalse(third.isCompleted)

            l1.release()
            val l3 = third.await()
            assertEquals(2, factory.openedCount.get())
            l2.release()
            l3.release()
            assertEquals(2, pool.idleSessionCount(ep))

            nowMs += 60_000L
            assertEquals(2, pool.evictExpiredIdle())
            assertEquals(0, pool.idleSessionCount(ep))
            assertTrue(factory.sessions.all { it.closed })
        } finally {
            pool.close()
        }
        Unit
    }

    @Test
    fun f14_tier2_readOnlySafAndSmbIsolateReadOnlyFlagsAndThrowSecurityExceptionOnWrite(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val safDir = tempFolder.newFolder("saf_ro_t2")
        val provider = RequirementsSharedFixtures.TempDirDocumentsProvider()
        val info = ProviderInfo().apply {
            authority = RequirementsSharedFixtures.TempDirDocumentsProvider.AUTHORITY
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
            exported = true
            grantUriPermissions = true
        }
        provider.attachInfo(ctx, info)
        ShadowContentResolver.registerProviderInternal(
            RequirementsSharedFixtures.TempDirDocumentsProvider.AUTHORITY,
            provider as ContentProvider,
        )
        val safUri = RequirementsSharedFixtures.TempDirDocumentsProvider.configureRoot("f14_ro", safDir, readOnly = true)
        var volume = LibraryVolumeEntity(
            libraryId = "dual-ro-f14",
            alias = "RO",
            transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
            safTreeUri = safUri.toString(),
            smbHost = "192.168.1.9",
            smbShare = "Photos",
            safReadOnly = false,
            smbReadOnly = false,
        )
        val safBackend = SafStorageBackend(ctx, volume.libraryId, safUri, initialWritable = true) { ro ->
            volume = volume.copy(safReadOnly = ro)
        }
        assertFalse(safBackend.probeWritable())
        assertTrue(volume.safReadOnly)
        assertFalse(volume.smbReadOnly)
        RequirementsSharedFixtures.assertThrows<SecurityException> {
            runBlocking { safBackend.writeAtomic("test.txt") { it.write(byteArrayOf(1)) } }
        }

        val fakeSession = RequirementsSharedFixtures.RecordingSmbShareSession().apply { writable = false }
        val pool = SmbConnectionPool(config = SmbPoolConfig(retryBackoffMs = listOf(1L)), sessionFactory = RequirementsSharedFixtures.RecordingSmbSessionFactory(fakeSession), sleeper = {})
        try {
            volume = volume.copy(safReadOnly = false, smbReadOnly = false)
            val smbBackend = SmbStorageBackend(volume, pool, onReadOnlyChanged = { ro -> volume = volume.copy(smbReadOnly = ro) })
            assertFalse(smbBackend.probeWritable())
            assertTrue(volume.smbReadOnly)
            assertFalse(volume.safReadOnly)
            RequirementsSharedFixtures.assertThrows<SecurityException> {
                runBlocking { smbBackend.deleteFile("x.txt") }
            }
        } finally {
            pool.close()
        }
        Unit
    }

    @Test
    fun f14_tier2_exhaustedSmbRetriesInvokeOnTransportFailureAndMarkOffline() = runBlocking {
        val h = createHarness()
        val sleeps = mutableListOf<Long>()
        val factory = RequirementsSharedFixtures.RecordingSmbSessionFactory().apply { failRemaining = 10 }
        val pool = SmbConnectionPool(
            config = SmbPoolConfig(retryBackoffMs = listOf(200L, 500L, 1500L)),
            sessionFactory = factory,
            sleeper = { sleeps += it },
        )
        try {
            val libId = "smb-retry-f14"
            val vol = LibraryVolumeEntity(
                libraryId = libId,
                alias = "NAS-Retry",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.44",
                smbShare = "Share",
                isOnline = true,
            )
            h.database.libraryVolumeDao().upsert(vol)
            val failedLibs = mutableListOf<String>()
            val backend = SmbStorageBackend(
                volume = vol,
                pool = pool,
                onTransportFailure = { id, _ ->
                    failedLibs += id
                    h.database.libraryVolumeDao().setOnlineState(id, false)
                },
            )
            RequirementsSharedFixtures.assertThrows<IOException> {
                runBlocking { backend.exists(".localalbum/library.json") }
            }
            assertEquals(listOf(200L, 500L, 1500L), sleeps)
            assertEquals(listOf(libId), failedLibs)
            assertFalse(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        } finally {
            pool.close()
        }
        Unit
    }

    @Test
    fun f14_tier2_plaintextSmbPasswordNeverPersistedInRoomOrDataStore() = runBlocking {
        val h = createHarness()
        val secretPw = "UltraSecretSmbPassword_9988!"
        val libId = "smb-secret-iso"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.writeLibraryJson(backend, libraryId = libId, alias = "SecretNAS")
        val credKey = "smb_cred_iso_1"
        h.smbCredentialStore.putSecret(credKey, secretPw.toCharArray())
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.99", share = "media", username = "nasuser", password = secretPw),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "SecretNAS"),
            smbCredentialKey = credKey,
        )
        h.externalVolumePreferencesStore.setAutoMountSmbOnWifi(true)
        val vol = h.database.libraryVolumeDao().getById(libId)!!
        assertFalse(vol.toString().contains(secretPw))
        assertTrue(h.externalVolumePrefsFile.exists())
        assertFalse(h.externalVolumePrefsFile.readBytes().toString(StandardCharsets.UTF_8).contains(secretPw))
        if (h.settingsPrefsFile.exists()) {
            assertFalse(h.settingsPrefsFile.readBytes().toString(StandardCharsets.UTF_8).contains(secretPw))
        }
    }

    // =========================================================================
    // F15 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f15_tier2_seekableStorageDataSourceCachesAtMost4BlocksOnRandomSeek() = runBlocking {
        val payload = ByteArray(2 * 1024 * 1024) { (it and 0xFF).toByte() }
        val backend = FakeStorageBackend("cache4-f15", StorageChannel.SMB)
        backend.putBytes("video.mp4", payload)
        val registry = StorageBackendRegistry().apply { register(backend) }
        val extPath = MediaLocator.toExternalPath("cache4-f15", "video.mp4")
        val uri = SeekableStorageDataSource.toMedia3Uri(extPath)

        val ds = SeekableStorageDataSource(registry)
        val buf = ByteArray(256)
        ds.open(DataSpec.Builder().setUri(uri).setKey(extPath).setPosition(1_500_000L).setLength(256L).build())
        assertEquals(256, ds.read(buf, 0, 256))
        assertEquals(1, ds.cachedBlockCount)

        for (b in 0 until 6) {
            ds.close()
            ds.open(
                DataSpec.Builder()
                    .setUri(uri)
                    .setKey(extPath)
                    .setPosition(b.toLong() * SeekableStorageDataSource.BLOCK_SIZE)
                    .setLength(256L)
                    .build(),
            )
            assertEquals(256, ds.read(buf, 0, 256))
            assertTrue(ds.cachedBlockCount <= SeekableStorageDataSource.MAX_CACHED_BLOCKS)
        }
        ds.close()
    }

    @Test
    fun f15_tier2_seekableStorageDataSourceCloseClosesRemoteReaderOnMidReadCancel() {
        val closedCount = AtomicInteger(0)
        val payload = ByteArray(600_000) { 3 }
        val backend = object : StorageBackend {
            override val libraryId = "close-f15"
            override val channel = StorageChannel.SMB
            override val isWritable = false
            override suspend fun exists(relPath: String) = true
            override suspend fun stat(relPath: String) = StorageFileStat(relPath, false, payload.size.toLong(), 1L)
            override suspend fun listFiles(relDir: String) = emptyList<StorageEntry>()
            override suspend fun openInputStream(relPath: String): InputStream = ByteArrayInputStream(payload)
            override suspend fun openRandomAccess(relPath: String) = object : SeekableMediaReader {
                override val length = payload.size.toLong()
                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    if (offset >= payload.size) return -1
                    val avail = minOf(length, payload.size - offset.toInt())
                    System.arraycopy(payload, offset.toInt(), buffer, destOffset, avail)
                    return avail
                }
                override fun close() {
                    closedCount.incrementAndGet()
                }
            }
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = Unit
            override suspend fun appendLine(relPath: String, line: String) = Unit
            override suspend fun deleteFile(relPath: String) = false
            override suspend fun probeWritable() = false
        }
        val registry = StorageBackendRegistry().apply { register(backend) }
        val extPath = "ext://close-f15/clip.mp4"
        val ds = SeekableStorageDataSource(registry)
        ds.open(DataSpec.Builder().setUri(SeekableStorageDataSource.toMedia3Uri(extPath)).setKey(extPath).setPosition(0L).build())
        ds.read(ByteArray(1024), 0, 1024)
        ds.close()
        assertEquals(1, closedCount.get())
        assertEquals(0, ds.cachedBlockCount)
    }

    @Test
    fun f15_tier2_externalShareCacheEnforces256MiBLruEviction() = runBlocking {
        assertEquals(256L * 1024L * 1024L, ExternalShareCache.DEFAULT_MAX_BYTES)
        val backend = FakeStorageBackend("lru-f15", StorageChannel.SMB)
        backend.putBytes("a.jpg", ByteArray(400) { 1 })
        backend.putBytes("b.jpg", ByteArray(400) { 2 })
        backend.putBytes("c.jpg", ByteArray(400) { 3 })
        val registry = StorageBackendRegistry().apply { register(backend) }
        val cache = ExternalShareCache(tempFolder.newFolder("lru_share"), registry, maxBytes = 900L)

        val fA = cache.getOrFetch("ext://lru-f15/a.jpg")!!
        val fB = cache.getOrFetch("ext://lru-f15/b.jpg")!!
        cache.getOrFetch("ext://lru-f15/a.jpg") // touch A -> B becomes LRU
        val fC = cache.getOrFetch("ext://lru-f15/c.jpg")!!

        assertTrue(cache.currentTotalBytes() <= 900L)
        assertEquals(2, cache.cachedFileCount())
        assertTrue(fA.exists())
        assertFalse(fB.exists())
        assertTrue(fC.exists())
    }

    @Test
    fun f15_tier2_physicalFileDeletionFailsClosedOnExternalPaths() {
        val extPath = "ext://t7/DCIM/never_delete.jpg"
        val result = PhysicalFileDeletion.delete(listOf(extPath))
        assertTrue(result.deletedOrMissing.isEmpty())
        assertEquals(listOf(extPath), result.failed)
        val item = result.items.single()
        assertEquals(PhysicalFileDeletion.Outcome.FAILED, item.outcome)
        assertEquals("EXTERNAL_UNSUPPORTED", item.errorCode)
    }

    @Test
    fun f15_tier2_thumbnailIdentityAndScanRootPolicyPreserveExternalAndUriSchemes() {
        val extUri = "ext://nas1/2026/A#1%20B.jpg"
        assertEquals(extUri, ThumbnailIdentity.canonicalizePath(extUri))
        val normalized = ScanRootPolicy.normalize(
            listOf(
                "  ext://nas1/root  ",
                "smb://192.168.1.10/photos",
                "content://com.android.externalstorage.documents/tree/T7%3ADCIM",
                "ext://nas1/root",
            ),
        )
        assertEquals(
            listOf(
                "ext://nas1/root",
                "smb://192.168.1.10/photos",
                "content://com.android.externalstorage.documents/tree/T7%3ADCIM",
            ),
            normalized,
        )
    }

    // =========================================================================
    // F16 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f16_tier2_rapidMountEventsWithin500msDebounceCoalesceUnderMutex() = runBlocking {
        assertEquals(500L, VolumeMountMonitor.DEFAULT_DEBOUNCE_MS)
        val h = createHarness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val libId = "debounce-f16"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.populateLibrary(backend, media = listOf(PortableLibraryFixtures.MediaSeed("a.jpg")))
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.50", share = "media"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "Debounce"),
        )
        h.database.libraryVolumeDao().setOnlineState(libId, false)
        h.storageBackendRegistry.unregister(libId)

        val mountExecutions = AtomicInteger(0)
        val monitor = VolumeMountMonitor(
            context = h.context,
            database = h.database,
            prefsStore = h.externalVolumePreferencesStore,
            storageBackendRegistry = h.storageBackendRegistry,
            monitorScope = scope,
            wifiConnectedChecker = { true },
            tcpProbe = { _, _, _ -> true },
            backendFactory = { _, _ ->
                mountExecutions.incrementAndGet()
                backend
            },
            debounceMs = 80L,
        )
        try {
            repeat(5) {
                monitor.submitSignal(com.renyxin.localalbum.core.portable.MountSignal.ProbeAndMount(libId, StorageChannel.SMB))
            }
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline && h.database.libraryVolumeDao().getById(libId)?.isOnline != true) {
                delay(15L)
            }
            delay(150L)
            assertEquals(1, mountExecutions.get())
        } finally {
            monitor.close()
        }
    }

    @Test
    fun f16_tier2_foregroundOnStartWithin30sCooldownSkipsDuplicateProbe() = runBlocking {
        assertEquals(30_000L, VolumeMountMonitor.DEFAULT_FOREGROUND_COOLDOWN_MS)
        val h = createHarness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val libId = "cooldown-f16"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.populateLibrary(backend, media = listOf(PortableLibraryFixtures.MediaSeed("a.jpg")))
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.51", share = "media"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "Cooldown"),
        )
        h.database.libraryVolumeDao().setOnlineState(libId, false)
        h.storageBackendRegistry.unregister(libId)

        var nowMs = 50_000L
        val probes = AtomicInteger(0)
        val monitor = VolumeMountMonitor(
            context = h.context,
            database = h.database,
            prefsStore = h.externalVolumePreferencesStore,
            storageBackendRegistry = h.storageBackendRegistry,
            monitorScope = scope,
            wifiConnectedChecker = { true },
            tcpProbe = { _, _, _ ->
                probes.incrementAndGet()
                true
            },
            backendFactory = { _, _ -> backend },
            clockMs = { nowMs },
            debounceMs = 15L,
            foregroundCooldownMs = 30_000L,
        )
        try {
            monitor.onStart(ProcessLifecycleOwner.get())
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline && probes.get() < 1) delay(15L)
            assertEquals(1, probes.get())

            nowMs += 10_000L // within 30s cooldown
            monitor.onStart(ProcessLifecycleOwner.get())
            delay(100L)
            assertEquals("Duplicate foreground probe within 30s cooldown must be skipped", 1, probes.get())
        } finally {
            monitor.close()
        }
    }

    @Test
    fun f16_tier2_disconnectFlipsOfflineWithZeroMediaDeletionPurge() = runBlocking {
        val libId = "disc-f16"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        val rel = "Photos/keep_row.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        PortableLibraryFixtures.populateLibrary(backend, media = listOf(PortableLibraryFixtures.MediaSeed(rel)))
        val h = createHarness()
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.52", share = "media"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "Disc"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SMB)
        assertFalse(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        val media = h.database.mediaDao().getByFilePathLight(extPath)
        assertNotNull("Disconnect must preserve external MediaEntity rows", media)
        assertFalse(media!!.isOnline)
    }

    @Test
    fun f16_tier2_clearThumbsOnDisconnectFlagControlsExternalCacheEviction() = runBlocking {
        val h = createHarness()
        val libId = "clear-cache-f16"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "Photos/cached.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        PortableLibraryFixtures.populateLibrary(backend, media = listOf(PortableLibraryFixtures.MediaSeed(rel)))
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/clear-f16"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "ClearFlag"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)
        h.externalShareCache.getOrFetch(extPath)
        assertEquals(1, h.externalShareCache.cachedFileCount())

        // Disconnect with clearThumbsOnDisconnect = false preserves cache
        h.albumRepository.setVolumeClearThumbsOnDisconnect(libId, false)
        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SAF)
        assertEquals(1, h.externalShareCache.cachedFileCount())

        // Re-register & disconnect with clearThumbsOnDisconnect = true evicts cache
        h.storageBackendRegistry.register(backend)
        h.database.libraryVolumeDao().setOnlineState(libId, true)
        h.albumRepository.setVolumeClearThumbsOnDisconnect(libId, true)
        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SAF)
        assertEquals(0, h.externalShareCache.cachedFileCount())
    }

    @Test
    fun f16_tier2_externalVolumePreferencesStorePersistsOutsideAuditedSettingsSlice() = runBlocking {
        val h = createHarness()
        h.externalVolumePreferencesStore.setAutoMountSmbOnWifi(false)
        h.externalVolumePreferencesStore.setClearThumbsOnDisconnectDefault(true)
        val snap = h.externalVolumePreferencesStore.currentSnapshot()
        assertFalse(snap.autoMountSmbOnWifi)
        assertTrue(snap.clearThumbsOnDisconnectDefault)
        assertEquals("local_album_external_volumes", h.externalVolumePreferencesStore.let { com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore.DATASTORE_NAME })

        val root = RequirementsSharedFixtures.findProjectRoot()
        val containerSrc = File(root, "app/src/main/java/com/renyxin/localalbum/AppContainer.kt").readText()
        val mediaSourceIdx = containerSrc.indexOf("private val mediaSource")
        val extPrefsIdx = containerSrc.indexOf("ExternalVolumePreferencesStore")
        assertTrue(mediaSourceIdx in 0 until extPrefsIdx)
    }

    // =========================================================================
    // F17-shared Boundaries (4 tests)
    // =========================================================================

    @Test
    fun f17_tier2_probeRejectsNestedSubdirAndAncestorLibraryRoot() = runBlocking {
        val h = createHarness()
        val existingBackend = FakeStorageBackend("parent-lib", StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.writeLibraryJson(existingBackend, libraryId = "parent-lib", alias = "Parent")
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = existingBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.88", share = "studio", subdir = "photos"),
            metadata = PortableLibraryProbe.LibraryMetadata("parent-lib", "Parent"),
        )

        val nestedSmb = h.portableLibraryProbe.probe(
            FakeStorageBackend("nested-smb", StorageChannel.SMB),
            PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.88", share = "studio", subdir = "photos/2026"),
        )
        assertTrue(nestedSmb is PortableLibraryProbe.ProbeResult.NestedRootRejected)

        val localParent = tempFolder.newFolder("local_parent_f17")
        File(localParent, ".localalbum").mkdirs()
        File(localParent, PortableLibraryProbe.LIBRARY_JSON_REL).writeText("""{"libraryId":"loc-p","alias":"LocP","formatVersion":1,"createdAtMs":1000}""")
        val childDir = File(localParent, "sub").apply { mkdirs() }
        val nestedLocal = h.portableLibraryProbe.probe(
            FakeStorageBackend("nested-loc", StorageChannel.LOCAL),
            PortableLibraryProbe.ProbeCandidate.Local(childDir.absolutePath),
        )
        assertTrue(nestedLocal is PortableLibraryProbe.ProbeResult.NestedRootRejected)
    }

    @Test
    fun f17_tier2_probeTimesOutCleanlyAt2000msBoundary() = runBlocking {
        assertEquals(2_000L, PortableLibraryProbe.DEFAULT_PROBE_TIMEOUT_MS)
        val h = createHarness()
        val slowBackend = FakeStorageBackend("slow-f17", StorageChannel.SMB, existsDelayMs = 600L)
        val res = h.portableLibraryProbe.probe(
            slowBackend,
            PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.200", share = "slow"),
            timeoutMs = 150L,
        )
        assertTrue(res is PortableLibraryProbe.ProbeResult.Timeout)
    }

    @Test
    fun f17_tier2_addingUnindexedDirectoryNeverAutoLaunchesHeavyAi() = runBlocking {
        val h = createHarness()
        val unindexed = FakeStorageBackend("unidx-f17", StorageChannel.SAF, writable = true).apply {
            putBytes("DCIM/raw_pic.jpg", PortableLibraryFixtures.minimalPngBytes())
        }
        val cand = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/unidx-f17")
        val probe = h.portableLibraryProbe.probe(unindexed, cand)
        assertTrue(probe is PortableLibraryProbe.ProbeResult.UnindexedDirectory)
        h.albumRepository.claimOrMergePortableCandidate(cand, unindexed, initializeIfMissing = false)
        assertEquals(0, h.database.embeddingDao().getCount())
        assertEquals(0, h.database.faceDao().getCount())
        assertFalse(unindexed.exists(PortableLibraryProbe.LIBRARY_JSON_REL))
    }

    @Test
    fun f17_tier2_mobileFallbackBlockedOrHiddenInLiteAndDuringActiveLease() = runBlocking {
        val h = createHarness()
        val libId = "lease-block-f17"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(backend, media = listOf(PortableLibraryFixtures.MediaSeed("DCIM/p.jpg")))
        PortableLibraryFixtures.writeScanLease(backend, ownerName = "ActivePC")
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/lease-block"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "LeaseBlock"),
        )
        val outcome = h.albumRepository.runPortableMobileFallback(libId)
        assertFalse(outcome.success)
        if (!h.isFullEdition) {
            assertTrue(outcome.errorMessage!!.contains("不支持"))
        } else {
            assertTrue(outcome.errorMessage!!.contains("PC") || outcome.errorMessage!!.contains("正在"))
        }
    }

    // =========================================================================
    // F18 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f18_tier2_duplicateOpIdReplayIsIdempotent() {
        val op = PortableDeltaCodec.favoriteOp("dup-op-1", "dev1", 500L, "ext://lib/a.jpg", "mk1", true)
        val ndjson = PortableDeltaCodec.encodeOp(op) + "\n" + PortableDeltaCodec.encodeOp(op) + "\n"
        val parsed = PortableDeltaCodec.parseNdjson(ndjson)
        assertEquals(1, parsed.size)
        assertEquals("dup-op-1", parsed.single().opId)
    }

    @Test
    fun f18_tier2_malformedTrailingNdjsonLineSkippedSafely() {
        val validOp = PortableDeltaCodec.favoriteOp("op-valid", "dev1", 100L, "ext://lib/a.jpg", "mk1", true)
        val validLine = PortableDeltaCodec.encodeOp(validOp) + "\n"
        val brokenTail = """{"opId":"partial","deviceId":"dev1","timestampMs":"""
        val bytes = (validLine + brokenTail).toByteArray(StandardCharsets.UTF_8)
        val res = PortableDeltaCodec.parseNdjsonTail(bytes, startOffset = 0L)
        assertTrue(res.truncatedTailIgnored)
        assertEquals(1, res.ops.size)
        assertEquals(validLine.toByteArray(StandardCharsets.UTF_8).size.toLong(), res.consumedBytes)
    }

    @Test
    fun f18_tier2_reconnectOnReadOnlyBackendRetainsPendingDeltasWithoutLoss() = runBlocking {
        val h = createHarness()
        val libId = "ro-pending-f18"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "DCIM/ro_pend.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        PortableLibraryFixtures.populateLibrary(backend, media = listOf(PortableLibraryFixtures.MediaSeed(rel, isFavorite = false)))
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/ro-pend"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "RoPend"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        // Disconnect & perform offline favorite
        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SAF)
        h.albumRepository.toggleFavorite(extPath)
        assertEquals(1, h.database.pendingPortableDeltaDao().countForLibrary(libId))

        // Reconnect as read-only -> pending_portable_deltas retained & local favorite state preserved!
        backend.writableState = false
        h.storageBackendRegistry.register(backend)
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(1, h.database.pendingPortableDeltaDao().countForLibrary(libId))
        assertTrue(h.database.mediaDao().getByFilePathLight(extPath)!!.isFavorite)
    }

    @Test
    fun f18_tier2_readOnlyPurgeExternalTrashReturnsReadOnlyDeniedWithZeroMutations() = runBlocking {
        val h = createHarness()
        val libId = "ro-purge-f18"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        val rel = "Trips/ro_trash.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        PortableLibraryFixtures.populateLibrary(backend, media = listOf(PortableLibraryFixtures.MediaSeed(rel, isTrashed = true, deletedAtMs = 1_000L)))
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.60", share = "s"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "RoPurge"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        val outcome = h.portableSnapshotSyncEngine.purgeExternalTrashItems(listOf(extPath))
        assertTrue(outcome is ExternalTrashPurgePort.PurgeOutcome.ReadOnlyDenied)
        assertTrue(backend.exists(rel))
        assertNotNull(h.database.mediaDao().getByFilePathLight(extPath))
    }

    @Test
    fun f18_tier2_liteModeSkipsAiTablesOcrAiLabelsFeatureStoreAndFaces() = runBlocking {
        val h = createHarness()
        val libId = "lite-gate-f18"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "DCIM/ai_item.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(
                PortableLibraryFixtures.MediaSeed(
                    relPath = rel,
                    ocrText = "SECRET_OCR",
                    aiLabels = listOf("beach", "sun"),
                    sceneType = "coast",
                    faceClusterId = "c-1",
                ),
            ),
            faces = listOf(PortableLibraryFixtures.FaceSeed(rel, "c-1", personName = "Alice")),
            embeddings = listOf(PortableLibraryFixtures.EmbeddingSeed(rel, "sem:siglip2:v1", floatArrayOf(1f, 0f, 0f, 0f))),
            featureStore = listOf(PortableLibraryFixtures.FeatureStoreSeed(rel, dataJson = """[{"timestampMs":1000}]""")),
        )
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/lite-gate"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "LiteGate"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)
        val entity = h.database.mediaDao().getByFilePathLight(extPath)!!
        if (!h.isFullEdition) {
            assertNull(entity.ocrText)
            assertNull(entity.aiLabels)
            assertNull(entity.sceneType)
            assertNull(entity.faceClusterId)
            assertEquals(0, h.database.faceDao().getCount())
            assertEquals(0, h.database.embeddingDao().getCount())
            assertTrue(h.database.featureStoreDao().getAll().isEmpty())
        } else {
            assertEquals("SECRET_OCR", entity.ocrText)
            assertEquals(1, h.database.faceDao().getCount())
            assertEquals(1, h.database.embeddingDao().getCount())
            assertEquals(1, h.database.featureStoreDao().getAll().size)
        }
    }

    // =========================================================================
    // F19 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f19_tier2_portableArchiveExporterShardsOver500RowsAndUnder128MiBLimit() = runBlocking {
        assertEquals(128L * 1024L * 1024L, PortableArchiveExporter.HARD_MAX_SHARD_BYTES)
        val db = createRoomDb()
        val media = (0 until 260).map { i ->
            MediaEntity("/storage/emulated/0/DCIM/s_%03d.jpg".format(i), "s_%03d.jpg".format(i), MediaType.IMAGE, 1_000L + i, 1_000L + i, parentPath = "/storage/emulated/0/DCIM", fileSize = 100L)
        }
        db.mediaDao().insertAll(media)
        val blob = EmbeddingCodec.encodeQuantized(FloatArray(32) { 0.25f })
        val embs = media.flatMap { m ->
            listOf(
                MediaEmbedding(m.filePath, "", 1, 1L, "a", blob, "pa", "ma", 32, "space_1", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
                MediaEmbedding(m.filePath, "", 1, 2L, "b", blob, "pb", "mb", 32, "space_2", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
            )
        }
        db.embeddingDao().insertEmbeddings(embs)

        val out = ByteArrayOutputStream()
        val res = PortableArchiveExporter(db, isLite = false).exportStreaming(out, maxShardBytes = 4096L)
        assertTrue(res.success)
        assertEquals(260, res.mediaCount)
        assertEquals(520, res.embeddingCount)

        val embShards = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name.contains("/embeddings_") && entry.name.endsWith(".ndjson")) {
                    embShards += entry.name
                }
                zis.closeEntry()
            }
        }
        assertTrue("Expected multi-shard embeddings output, got $embShards", embShards.size >= 2)
    }

    @Test
    fun f19_tier2_coldArchiveMigratorFailsClosedOnReadOnlyTarget() = runBlocking {
        val h = createHarness()
        val libId = "cold-ro-f19"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.populateLibrary(backend)
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.70", share = "ro"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "ColdRO"),
        )
        val localFile = File(h.mediaFactory.tempRoot, "keep_ro.jpg").apply { writeBytes("keep".toByteArray()) }
        h.database.mediaDao().insertAll(listOf(MediaEntity(localFile.absolutePath, localFile.name, MediaType.IMAGE, 1L, 1L, parentPath = localFile.parent!!, fileSize = 4L)))

        val res = h.albumRepository.coldArchiveToVolume(
            localPaths = listOf(localFile.absolutePath),
            targetLibraryId = libId,
            targetSubdir = "Cold",
            cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
        )
        assertFalse(res.success)
        assertTrue(res.deniedReadOnly)
        assertTrue(localFile.exists())
        assertNotNull(h.database.mediaDao().getByFilePathLight(localFile.absolutePath))
    }

    @Test
    fun f19_tier2_coldArchiveMigratorProceedsDespiteActiveScanLease() = runBlocking {
        val h = createHarness()
        val libId = "cold-lease-f19"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(backend)
        PortableLibraryFixtures.writeScanLease(backend, ownerName = "BusyPC")
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/cold-lease"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "ColdLease"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        val localFile = File(h.mediaFactory.tempRoot, "lease_ok.jpg").apply { writeBytes("cold-lease-bytes".toByteArray()) }
        h.database.mediaDao().insertAll(listOf(MediaEntity(localFile.absolutePath, localFile.name, MediaType.IMAGE, 1L, 1L, parentPath = localFile.parent!!, fileSize = localFile.length())))

        val res = h.albumRepository.coldArchiveToVolume(
            localPaths = listOf(localFile.absolutePath),
            targetLibraryId = libId,
            targetSubdir = "Cold",
            cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
        )
        assertTrue("Cold archive must proceed even when scan.lease.json is active", res.success)
        assertEquals(1, res.migratedCount)
    }

    @Test
    fun f19_tier2_coldArchiveSha256MismatchAbortsLocalDeletionAndDbPurge() = runBlocking {
        val h = createHarness()
        val libId = "cold-corrupt-f19"
        val backing = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(backing)
        // Wrap backend so readback of Cold/* returns corrupted bytes (simulating silent write corruption)
        val corruptingBackend = object : StorageBackend by backing {
            override suspend fun openInputStream(relPath: String): InputStream {
                val stream = backing.openInputStream(relPath)
                return if (relPath.startsWith("Cold/")) {
                    ByteArrayInputStream("CORRUPTED_BYTES".toByteArray(StandardCharsets.UTF_8))
                } else {
                    stream
                }
            }
        }
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = corruptingBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/cold-corrupt"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "ColdCorrupt"),
        )
        h.storageBackendRegistry.register(corruptingBackend)

        val localFile = File(h.mediaFactory.tempRoot, "corrupt_src.jpg").apply { writeBytes("ORIGINAL_GOOD_BYTES".toByteArray()) }
        h.database.mediaDao().insertAll(listOf(MediaEntity(localFile.absolutePath, localFile.name, MediaType.IMAGE, 1L, 1L, parentPath = localFile.parent!!, fileSize = localFile.length())))

        val res = h.albumRepository.coldArchiveToVolume(
            localPaths = listOf(localFile.absolutePath),
            targetLibraryId = libId,
            targetSubdir = "Cold",
            cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
        )
        assertFalse(res.success)
        assertEquals(0, res.migratedCount)
        assertEquals(listOf(localFile.absolutePath), res.failedPaths)
        assertTrue("Local file must NOT be deleted on SHA-256 verification failure", localFile.exists())
        assertNotNull("Local DB row must NOT be purged on SHA-256 mismatch", h.database.mediaDao().getByFilePathLight(localFile.absolutePath))
    }

    @Test
    fun f19_tier2_legacyV3WipeRestoreRemainsUnaffectedByPortableTables() = runBlocking {
        val sourceDb = createRoomDb()
        val targetDb = createRoomDb()
        val local = MediaEntity("/storage/emulated/0/DCIM/v3_keep.jpg", "v3_keep.jpg", MediaType.IMAGE, 1L, 1L, parentPath = "/storage/emulated/0/DCIM", fileSize = 50L)
        sourceDb.mediaDao().insertAll(listOf(local))
        targetDb.libraryVolumeDao().upsert(LibraryVolumeEntity("wipe-vol", "WipeVol", LibraryVolumeEntity.TRANSPORT_LOCAL, localRootPath = "/tmp/x"))

        val zipFile = tempFolder.newFile("legacy_v3_wipe.zip")
        assertTrue(DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb).exportToFile(zipFile).success)
        assertTrue(DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb).importFromFile(zipFile).success)
        assertNotNull(targetDb.mediaDao().getByFilePathLight(local.filePath))
        assertTrue(targetDb.libraryVolumeDao().getAll().isEmpty())
    }

    // =========================================================================
    // F23-shared Boundaries (3 tests)
    // =========================================================================

    @Test
    fun f23_tier2_pythonParityBoundarySizes4096PlusAndEdgeBboxes() {
        val exact4k = ByteArray(4096) { 'Z'.code.toByte() }
        val over4k = exact4k + ByteArray(8192) { 'Y'.code.toByte() }
        val over128k = exact4k + ByteArray(140_000) { 'X'.code.toByte() }
        assertEquals(MediaLocator.computeFingerprintHead(exact4k), MediaLocator.computeFingerprintHead(over4k))
        assertEquals(MediaLocator.computeFingerprintHead(exact4k), MediaLocator.computeFingerprintHead(over128k))

        val mk = MediaLocator.computeMediaKey("lib-b", "中文/Dir/photo.jpg", 4096L, MediaLocator.computeFingerprintHead(exact4k))
        assertEquals(
            MediaLocator.computeFaceKey(mk, 0.0f, 0.0f, 1.0f, 1.0f),
            MediaLocator.computeFaceKey(mk, -0.5f, 0.0004f, 1.5f, 1.0f),
        )
        assertNotEquals(
            MediaLocator.computeFaceKey(mk, 0.1234f, 0.2f, 0.5f, 0.8f),
            MediaLocator.computeFaceKey(mk, 0.1235f, 0.2f, 0.5f, 0.8f),
        )
    }

    @Test
    fun f23_tier2_fakeStorageBackendInjectedSeekFailurePropagatesCleanly(): Unit = runBlocking {
        val backend = FakeStorageBackend("seek-err-f23", StorageChannel.SMB)
        backend.putBytes("clip.mp4", ByteArray(4096) { 5 })
        backend.readFailureHook = { IOException("Injected seek failure") }
        RequirementsSharedFixtures.assertThrows<IOException> {
            runBlocking { backend.openRandomAccess("clip.mp4") }
        }
        backend.clearFailureHooks()
        backend.openRandomAccess("clip.mp4").use { reader ->
            backend.readFailureHook = { IOException("Mid-seek failure") }
            RequirementsSharedFixtures.assertThrows<IOException> {
                reader.readAt(0L, ByteArray(16), 0, 16)
            }
        }
        Unit
    }

    @Test
    fun f23_tier2_v2AdversarialZipSlipExternalDataAndOversizeFixturesWellFormed() {
        val dir = tempFolder.newFolder("adv_f23")
        val slip = ModelImportTestFixtures.createZipSlipPackage(File(dir, "slip.zip"))
        val ext = ModelImportTestFixtures.createExternalDataZipPackage(File(dir, "ext.zip"))
        ZipFile(slip).use { assertNotNull(it.getEntry("../../evil.onnx")) }
        ZipFile(ext).use {
            val bytes = it.getInputStream(it.getEntry("scene.onnx")).readBytes()
            assertTrue(String(bytes, StandardCharsets.UTF_8).contains("etc/passwd"))
        }
        val hugeVocab = ByteArray(33 * 1024 * 1024) { 'v'.code.toByte() }
        val oversize = ModelImportTestFixtures.writeZipEntries(
            File(dir, "oversize.zip"),
            linkedMapOf("manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson().toByteArray(), "vocab.txt" to hugeVocab),
        )
        assertTrue(oversize.isFile)
    }

    // =========================================================================
    // F24 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f24_tier2_liteFailsClosedOnDirectNavigationToAiPeopleAndPluginRoutes() {
        val features = EditionConfiguration.features
        val targets = listOf(
            Screen.PluginManager,
            Screen.Edition("people-albums"),
            Screen.Edition("analysis-preferences"),
            Screen.Edition("unknown-route"),
        )
        targets.forEach { target ->
            val resolved = resolveEditionScreen(target, features)
            if (features.editionId == "lite") {
                assertSame(Screen.Main, resolved)
            } else if (target == Screen.Edition("unknown-route")) {
                assertSame(Screen.Main, resolved)
            } else {
                assertEquals(target, resolved)
            }
        }
    }

    @Test
    fun f24_tier2_liteIgnoresStalePersistedFullCapabilitySlotPreferences() {
        val h1 = createHarness()
        runBlocking {
            h1.settingsStore.setActiveProviderId("semantic", "imported:semantic:stale")
            h1.settingsStore.setActiveProviderId("ocr", "imported:ocr:stale")
        }
        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harnesses.clear()
        harnesses += h2

        if (!h2.isFullEdition) {
            assertEquals(0, h2.capabilityRegistry.getProviderCount("semantic"))
            assertEquals(0, h2.capabilityRegistry.getProviderCount("ocr"))
            assertNull(h2.capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic"))
            assertNull(h2.capabilityRegistry.getActiveProvider<OcrProvider>("ocr"))
        } else {
            assertEquals(h2.fakeSemanticProvider.providerId, h2.capabilityRegistry.getActiveProviderId("semantic"))
        }
    }

    @Test
    fun f24_tier2_schema37JsonHasZeroUnaccountedTablesVsBackupContract() {
        val schema = RequirementsSharedFixtures.loadSchemaV37Json()
        val entities = schema.getJSONObject("database").getJSONArray("entities")
        val schemaTables = (0 until entities.length()).map { entities.getJSONObject(it).getString("tableName") }.toSet()
        val included = BackupContract.tables.map { it.table }.toSet()
        val excluded = BackupContract.excludedTables.filterNot { ':' in it }.toSet()
        assertEquals(emptySet<String>(), schemaTables - (included + excluded))
        assertEquals(emptySet<String>(), (included + excluded) - schemaTables)
    }

    @Test
    fun f24_tier2_liteRuntimeClassloaderContainsZeroForbiddenClassRoots() {
        val policy = RequirementsSharedFixtures.loadLitePurposePolicyJson()
        val liteDexGuard = policy.getJSONObject("dexGuards").getJSONObject("lite")
        assertEquals("liteRelease", liteDexGuard.getString("variant"))
        val forbiddenArr: JSONArray = liteDexGuard.getJSONArray("forbiddenClassRoots")
        val loader = javaClass.classLoader!!
        val isLite = EditionConfiguration.features.editionId == "lite"
        // In liteRelease, R8 strips PaddleOCRProvider & GLMOcrProvider because main/lite never reference them;
        // in liteDebug (without R8), all full-only and stage classes must still be completely absent.
        val r8StrippedInLiteReleaseOnly = setOf(
            "com.renyxin.localalbum.core.plugin.capability.builtin.PaddleOCRProvider",
            "com.renyxin.localalbum.core.plugin.model.GLMOcrProvider",
        )
        for (i in 0 until forbiddenArr.length()) {
            val className = forbiddenArr.getString(i)
            val present = try {
                Class.forName(className, false, loader)
                true
            } catch (_: ClassNotFoundException) {
                false
            }
            if (isLite && className !in r8StrippedInLiteReleaseOnly) {
                assertFalse("lite runtime must NOT load forbidden class $className", present)
            }
        }
        val root = RequirementsSharedFixtures.findProjectRoot()
        val mainAndLiteKotlin = listOf(File(root, "app/src/main/java"), File(root, "app/src/lite/java"))
            .filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        for (className in r8StrippedInLiteReleaseOnly) {
            val simple = className.substringAfterLast('.')
            val refsOutsideOwnDecl = mainAndLiteKotlin.filter { f ->
                f.name != "$simple.kt" && f.readText().contains(simple)
            }
            assertTrue("main/lite must never reference R8-stripped $className: $refsOutsideOwnDecl", refsOutsideOwnDecl.isEmpty())
        }
        assertEquals(14, forbiddenArr.length())
    }

    @Test
    fun f24_tier2_liteAssetsIsolateFullOnlyEva02AndPpocrDirectories() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val root = RequirementsSharedFixtures.findProjectRoot()
        val mainEvaFiles = File(root, "app/src/main/assets/models/eva02_clip").listFiles().orEmpty()
        val mainPpocrRecFiles = File(root, "app/src/main/assets/models/PP-OCRv5_mobile_rec_infer").listFiles().orEmpty()
        val mainPpocrDetFiles = File(root, "app/src/main/assets/models/PP-OCRv6_small_det_infer").listFiles().orEmpty()
        assertTrue("main/assets/models/eva02_clip must stay empty", mainEvaFiles.isEmpty())
        assertTrue("main/assets/models/PP-OCRv5_mobile_rec_infer must stay empty", mainPpocrRecFiles.isEmpty())
        assertTrue("main/assets/models/PP-OCRv6_small_det_infer must stay empty", mainPpocrDetFiles.isEmpty())
        assertFalse(File(root, "app/src/main/assets/ppocrv5_dict.txt").exists())

        val evaAssets = ctx.assets.list("models/eva02_clip").orEmpty()
        if (EditionConfiguration.features.editionId == "lite") {
            assertTrue("lite merged assets must not ship eva02_clip models", evaAssets.isEmpty())
        } else {
            assertTrue("full merged assets must ship eva02_clip models", evaAssets.isNotEmpty())
        }
    }
}
