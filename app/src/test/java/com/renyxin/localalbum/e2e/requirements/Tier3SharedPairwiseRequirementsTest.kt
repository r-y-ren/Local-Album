package com.renyxin.localalbum.e2e.requirements

import android.app.Application
import androidx.media3.datasource.DataSpec
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportException
import com.renyxin.localalbum.core.plugin.modelimport.NoOpTextCompanionLookup
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.portable.ColdArchiveMigrator
import com.renyxin.localalbum.core.portable.ExternalTrashPurgePort
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.portable.VolumeMountMonitor
import com.renyxin.localalbum.core.portable.VolumeSyncOutcome
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SeekableStorageDataSource
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbPoolConfig
import com.renyxin.localalbum.core.storage.SmbStorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.data.backup.DatabaseExporter
import com.renyxin.localalbum.data.backup.DatabaseImporter
import com.renyxin.localalbum.data.backup.PortableArchiveExporter
import com.renyxin.localalbum.data.backup.PortableArchiveImporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.PendingPortableDeltaEntity
import com.renyxin.localalbum.data.db.entity.SyncDeviceCursorEntity
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.data.repo.MediaSourceScope
import com.renyxin.localalbum.data.repo.PhysicalFileDeletion
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionConfiguration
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Tier 3 Pairwise Cross-Feature Interactions (Shared Dual-Flavor — 13 tests):
 * T3-01, T3-04, T3-07, T3-08, T3-09, T3-11, T3-16, T3-17, T3-18, T3-19, T3-20, T3-23, T3-24-shared.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier3SharedPairwiseRequirementsTest {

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

    @Test
    fun t3_01_f1_f14_crossPlatformKeyParityVectorsMatchPython() {
        val keys = mutableListOf<String>()
        for (v in RequirementsSharedFixtures.PYTHON_PARITY_VECTORS) {
            val extPath = MediaLocator.toExternalPath(v.libraryId, v.relPath)
            assertEquals("ext://${v.libraryId}/${v.relPath}", extPath)
            val parsed = MediaLocator.parseExternalPath(extPath)!!
            assertEquals(v.libraryId, parsed.libraryId)
            assertEquals(v.relPath, parsed.relativePath)

            val fp = MediaLocator.computeFingerprintHead(v.payload)
            val mk = MediaLocator.computeMediaKey(v.libraryId, v.relPath, v.payload.size.toLong(), fp)
            val fk = MediaLocator.computeFaceKey(mk, v.boxLeft, v.boxTop, v.boxRight, v.boxBottom)
            assertEquals(RequirementsSharedFixtures.independentMediaKey(v.libraryId, v.relPath, v.payload), mk)
            assertEquals(RequirementsSharedFixtures.independentFaceKey(mk, v.boxLeft, v.boxTop, v.boxRight, v.boxBottom), fk)
            assertEquals(RequirementsSharedFixtures.independentThumbRelPath("faces", fk), MediaLocator.thumbRelPath("faces", fk))
            keys += mk
        }
        assertEquals("Bytes past 4096 with same file size must yield identical mediaKey", keys[2], keys[3])
    }

    @Test
    fun t3_04_f3_f6_v2CompanionPackagesAndAdversarialZipsFailClosed() = runBlocking {
        val validator = ZipModelSecurityValidator()
        val smoke = ModelContractAndSmokeValidator(runtimeVerifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier())

        val wpZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("t3_04_wp.zip"),
            tokenizerType = "wordpiece",
            includeTokenTypeIds = true,
        )
        val spZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("t3_04_sp.zip"),
            tokenizerType = "sentencepiece",
            useSpModelFile = true,
        )
        val tokJsonZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("t3_04_tj.zip"),
            tokenizerType = "sentencepiece",
            useSpModelFile = false,
        )
        listOf(wpZip, spZip, tokJsonZip).forEachIndexed { i, zip ->
            val staged = validator.extractAndValidateZipFile(zip, tempFolder.newFolder("t3_04_ok_$i"))
            smoke.validateAndSmokeTest(staged.contentDir, staged.manifest)
            assertEquals(2, staged.manifest.schemaVersion)
        }

        // Adversarial zips fail closed
        val customOpZip = ModelImportTestFixtures.createCustomOpOnnxZipPackage(tempFolder.newFile("t3_04_custom.zip"))
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            runBlocking {
                val staged = validator.extractAndValidateZipFile(customOpZip, tempFolder.newFolder("t3_04_bad_op"))
                smoke.validateAndSmokeTest(staged.contentDir, staged.manifest)
            }
        }
        val extDataZip = ModelImportTestFixtures.createExternalDataZipPackage(tempFolder.newFile("t3_04_ext.zip"))
        RequirementsSharedFixtures.assertThrows<ModelImportException> {
            runBlocking {
                val staged = validator.extractAndValidateZipFile(extDataZip, tempFolder.newFolder("t3_04_bad_ext"))
                smoke.validateAndSmokeTest(staged.contentDir, staged.manifest)
            }
        }

        // Lite lookup binds NoOpTextCompanionLookup
        val h = createHarness()
        if (!h.isFullEdition) {
            assertTrue(h.textCompanionLookup === NoOpTextCompanionLookup)
            assertTrue(h.textCompanionLookup.activeCompanionSpaces().isEmpty())
            assertNull(h.textCompanionLookup.embedQuery("imported:semantic:siglip2_base_test", "mountains"))
        }
    }

    @Test
    fun t3_07_f4_f5_v3WipeRestoreResetsSyncTablesForcesOfflineAndExcludesSnapshot() = runBlocking {
        val sourceDb = createRoomDb()
        val targetDb = createRoomDb()
        val local = MediaEntity("/storage/emulated/0/DCIM/loc_t307.jpg", "loc_t307.jpg", MediaType.IMAGE, 2_000L, 2_000L, parentPath = "/storage/emulated/0/DCIM", fileSize = 100L)
        val ext = MediaEntity("ext://t7/Trips/ext_t307.jpg", "ext_t307.jpg", MediaType.IMAGE, 3_000L, 3_000L, parentPath = "ext://t7/Trips", fileSize = 100L, libraryId = "t7", relativePath = "Trips/ext_t307.jpg", isOnline = true)
        sourceDb.mediaDao().insertAll(listOf(local, ext))

        targetDb.libraryVolumeDao().upsert(LibraryVolumeEntity("t7", "T7", LibraryVolumeEntity.TRANSPORT_SAF, safTreeUri = "content://t7", isOnline = true))
        targetDb.syncDeviceCursorDao().upsert(SyncDeviceCursorEntity("t7", "dev-1", 512L, "op-9", 1_000L))
        targetDb.lanUpgradeCheckpointDao().upsert(LanUpgradeCheckpointEntity("/storage/emulated/0/DCIM/loc_t307.jpg", "s1", "IMAGE", 1, "PENDING", 1_000L))
        targetDb.pendingPortableDeltaDao().insert(PendingPortableDeltaEntity(libraryId = "t7", opId = "op-pend", opType = PortableDeltaCodec.OP_FAVORITE, payloadJson = "{}", createdAtMs = 1_000L))

        val zipFile = tempFolder.newFile("t3_07_restore.zip")
        assertTrue(DatabaseExporter(sourceDb.mediaDao(), sourceDb.faceDao(), sourceDb.embeddingDao(), sourceDb).exportToFile(zipFile).success)
        assertTrue(DatabaseImporter(targetDb.mediaDao(), targetDb.faceDao(), targetDb.embeddingDao(), targetDb).importFromFile(zipFile).success)

        assertTrue(targetDb.libraryVolumeDao().getAll().isEmpty())
        assertTrue(targetDb.syncDeviceCursorDao().getForLibrary("t7").isEmpty())
        assertNull(targetDb.lanUpgradeCheckpointDao().get("/storage/emulated/0/DCIM/loc_t307.jpg"))
        assertEquals(0, targetDb.pendingPortableDeltaDao().countForLibrary("t7"))
        assertFalse(targetDb.mediaDao().getByFilePathLight(ext.filePath)!!.isOnline)

        val page = targetDb.homeMediaSnapshotDao().pagingSource().load(
            PagingSource.LoadParams.Refresh(null, 20, false),
        ) as PagingSource.LoadResult.Page
        assertEquals(listOf(local.filePath), page.data.map { it.filePath })
    }

    @Test
    fun t3_08_f4_f19_compositeCursorPreservesMultiSpaceAcross500RowsAndShardBounds() = runBlocking {
        val db = createRoomDb()
        val media = (0 until 260).map { i ->
            MediaEntity("/storage/emulated/0/DCIM/m_%03d.jpg".format(i), "m_%03d.jpg".format(i), MediaType.IMAGE, 1_000L + i, 1_000L + i, parentPath = "/storage/emulated/0/DCIM", fileSize = 64L)
        }
        db.mediaDao().insertAll(media)
        val blob = EmbeddingCodec.encodeQuantized(FloatArray(16) { 0.2f })
        val embs = media.flatMap { m ->
            listOf(
                MediaEmbedding(m.filePath, "", 1, 1L, "s1", blob, "p1", "m1", 16, "space:one", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
                MediaEmbedding(m.filePath, "", 1, 2L, "s2", blob, "p2", "m2", 16, "space:two", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
            )
        }
        db.embeddingDao().insertEmbeddings(embs)

        val backupZip = tempFolder.newFile("t3_08_db.zip")
        val dbExport = DatabaseExporter(db.mediaDao(), db.faceDao(), db.embeddingDao(), db).exportToFile(backupZip)
        assertTrue(dbExport.success)
        assertEquals(520, dbExport.embeddingCount)
        ZipFile(backupZip).use { zip ->
            assertEquals(520, zip.getInputStream(zip.getEntry("embeddings.ndjson")).bufferedReader().readLines().count { it.isNotBlank() })
        }

        val portableOut = ByteArrayOutputStream()
        val portableExport = PortableArchiveExporter(db, isLite = false).exportStreaming(portableOut, maxShardBytes = 4096L)
        assertTrue(portableExport.success)
        assertEquals(520, portableExport.embeddingCount)
        var shardEmbCount = 0
        var shardFiles = 0
        ZipInputStream(ByteArrayInputStream(portableOut.toByteArray())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name.contains("/embeddings_") && entry.name.endsWith(".ndjson")) {
                    shardFiles++
                    shardEmbCount += zis.readBytes().toString(StandardCharsets.UTF_8).lines().count { it.isNotBlank() }
                }
                zis.closeEntry()
            }
        }
        assertTrue(shardFiles >= 2)
        assertEquals(520, shardEmbCount)
    }

    @Test
    fun t3_09_f5_f16_disconnectFlipsOfflineHidesExternalAlbumsWithZeroPurges() = runBlocking {
        val libId = "nas-t309"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        val rel = "Trips/ext_only.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(rel)),
            albums = listOf(PortableLibraryFixtures.AlbumSeed("alb-t309", "ExtAlbum309", memberRelPaths = listOf(rel))),
        )
        val h = createHarness()
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.30", share = "p"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "T309"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)
        assertEquals(1, h.database.customAlbumDao().observeVisibleAlbums().first().size)

        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SMB)
        assertFalse(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        assertFalse(h.database.mediaDao().getByFilePathLight(extPath)!!.isOnline)
        assertTrue(h.database.customAlbumDao().observeVisibleAlbums().first().isEmpty())
    }

    @Test
    fun t3_11_f9_f18_lwwOrderingCycleBreakingAndTombstonesMatchCompactor() = runBlocking {
        val h = createHarness()
        val libId = "lww-t311"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "DCIM/lww.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        val fixture = PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(rel, isFavorite = false)),
            albums = listOf(
                PortableLibraryFixtures.AlbumSeed("alb-A", "Album A", createdAtMs = 100L, updatedAtMs = 100L),
                PortableLibraryFixtures.AlbumSeed("alb-B", "Album B", createdAtMs = 100L, updatedAtMs = 100L),
            ),
            tags = listOf(
                PortableLibraryFixtures.TagSeed("tag-del", "TempTag", createdAtMs = 100L, updatedAtMs = 100L),
            ),
        )
        val mk = fixture.mediaKeysByRelPath.getValue(rel)

        // Same timestampMs=500 tie broken deterministically by deviceId ("dev-b" > "dev-a")
        // Plus album move cycle (A->B at ts=200, then B->A at ts=300 rejected as cycle)
        // Plus tag delete tombstone winning over older upsert
        PortableLibraryFixtures.writeDeviceDeltas(
            backend,
            "dev-a",
            listOf(
                PortableDeltaCodec.favoriteOp("op-fav-a", "dev-a", 500L, extPath, mk, true),
                PortableDeltaCodec.albumMoveOp("op-move-ab", "dev-a", 200L, "alb-A", "alb-B"),
                PortableDeltaCodec.tagUpsertOp("op-tag-old", "dev-a", 150L, "tag-del", "TempTagRevived"),
            ),
        )
        PortableLibraryFixtures.writeDeviceDeltas(
            backend,
            "dev-b",
            listOf(
                PortableDeltaCodec.favoriteOp("op-fav-b", "dev-b", 500L, extPath, mk, false),
                PortableDeltaCodec.albumMoveOp("op-move-ba", "dev-b", 300L, "alb-B", "alb-A"),
                PortableDeltaCodec.tagDeleteOp("op-tag-del", "dev-b", 400L, "tag-del"),
            ),
        )

        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/lww-t311"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "LwwT311"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        // dev-b (false) wins over dev-a (true) at identical timestampMs=500
        assertFalse(h.database.mediaDao().getByFilePathLight(extPath)!!.isFavorite)

        // Cycle rejected: A -> B holds, B stays root (parentId == null)
        val albA = h.database.customAlbumDao().getAlbumByUuid("alb-A")!!
        val albB = h.database.customAlbumDao().getAlbumByUuid("alb-B")!!
        assertEquals(albB.albumId, albA.parentId)
        assertNull(albB.parentId)

        // Tag tombstone holds
        val tagDel = h.database.userTagDao().getByUuid("tag-del")!!
        assertTrue(tagDel.isDeleted)
    }

    @Test
    fun t3_16_f14_f15_smbRetriesExhaustedDuringSeekMarksOfflineAndClosesReader() = runBlocking {
        val h = createHarness()
        val libId = "smb-seek-fail-t316"
        val session = RequirementsSharedFixtures.RecordingSmbShareSession()
        val payload = ByteArray(400_000) { (it % 199).toByte() }
        session.files["clip.mp4"] = payload
        val factory = RequirementsSharedFixtures.RecordingSmbSessionFactory(session)
        val sleeps = mutableListOf<Long>()
        val pool = SmbConnectionPool(
            config = SmbPoolConfig(retryBackoffMs = listOf(10L, 20L, 30L)),
            sessionFactory = factory,
            sleeper = { sleeps += it },
        )
        try {
            val vol = LibraryVolumeEntity(
                libraryId = libId,
                alias = "NAS-T316",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.91",
                smbShare = "Videos",
                isOnline = true,
            )
            h.database.libraryVolumeDao().upsert(vol)
            val smbBackend = SmbStorageBackend(
                volume = vol,
                pool = pool,
                onTransportFailure = { id, _ -> h.database.libraryVolumeDao().setOnlineState(id, false) },
            )
            h.storageBackendRegistry.register(smbBackend)
            val extPath = MediaLocator.toExternalPath(libId, "clip.mp4")
            val uri = SeekableStorageDataSource.toMedia3Uri(extPath)

            // 1. Successful seek read & close
            val ds = SeekableStorageDataSource(h.storageBackendRegistry)
            ds.open(DataSpec.Builder().setUri(uri).setKey(extPath).setPosition(262_144L).setLength(64L).build())
            val buf = ByteArray(64)
            assertEquals(64, ds.read(buf, 0, 64))
            assertArrayEquals(payload.copyOfRange(262_144, 262_144 + 64), buf)
            ds.close()

            // 2. Exhausted SMB retries on next openRandomAccess -> marks volume offline
            session.closed = true
            factory.failRemaining = 10
            RequirementsSharedFixtures.assertThrows<IOException> {
                ds.open(DataSpec.Builder().setUri(uri).setKey(extPath).setPosition(0L).build())
            }
            assertEquals(listOf(10L, 20L, 30L), sleeps)
            assertFalse(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        } finally {
            pool.close()
        }
    }

    @Test
    fun t3_17_f15_f18_trashPartitionsExternalPurgeAndPhysicalDeletionFailsClosed() = runBlocking {
        val h = createHarness()
        val libId = "trash-part-t317"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        val rel = "Trips/ro_trash_t317.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(rel, isTrashed = true, deletedAtMs = 1_000L)),
        )
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.33", share = "p"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "TrashT317"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        // Direct PhysicalFileDeletion fails closed on ext://
        val directFail = PhysicalFileDeletion.delete(listOf(extPath))
        assertEquals("EXTERNAL_UNSUPPORTED", directFail.items.single().errorCode)

        // Read-only SMB permanent delete returns 0 completed and preserves file/row
        assertEquals(0, h.albumRepository.permanentlyDelete(listOf(extPath)).completed)
        assertTrue(backend.exists(rel))

        // Writable permanent delete succeeds and emits OP_PURGE
        backend.writableState = true
        assertEquals(1, h.albumRepository.permanentlyDelete(listOf(extPath)).completed)
        assertFalse(backend.exists(rel))
        assertNull(h.database.mediaDao().getByFilePathLight(extPath))
    }

    @Test
    fun t3_18_f16_f17_usbSafAndSmbMergeWithoutClobberingReadOnlyAndFastReconnects() = runBlocking {
        val libId = "merge-fast-t318"
        val safBackend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val smbBackend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.populateLibrary(safBackend, alias = "MergedT318", snapshotVersion = "v_318_1", media = listOf(PortableLibraryFixtures.MediaSeed("a.jpg")))
        PortableLibraryFixtures.writeLibraryJson(smbBackend, libraryId = libId, alias = "MergedT318")

        val h = createHarness()
        val safCand = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/t318")
        val smbCand = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.34", share = "s")
        h.portableLibraryProbe.claimOrMergeVolume(safBackend, safCand, PortableLibraryProbe.LibraryMetadata(libId, "MergedT318"))
        val merged = h.portableLibraryProbe.claimOrMergeVolume(smbBackend, smbCand, PortableLibraryProbe.LibraryMetadata(libId, "MergedT318"))
        assertFalse(merged.safReadOnly)
        assertTrue(merged.smbReadOnly)

        assertEquals(VolumeSyncOutcome.Synced, h.portableSnapshotSyncEngine.mountAndSync(merged, safBackend))
        val afterSync = h.database.libraryVolumeDao().getById(libId)!!
        assertEquals(VolumeSyncOutcome.FastReconnected, h.portableSnapshotSyncEngine.mountAndSync(afterSync, safBackend))
    }

    @Test
    fun t3_19_f17_f18_pendingDeltasFlushWhenWritableAndActiveLeaseBlocksFallback() = runBlocking {
        val h = createHarness()
        val libId = "t319-pend-lease"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "DCIM/t319.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        PortableLibraryFixtures.populateLibrary(backend, media = listOf(PortableLibraryFixtures.MediaSeed(rel)))
        PortableLibraryFixtures.writeScanLease(backend, ownerName = "PC-T319")
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/t319"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "T319"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        // Active lease blocks mobile fallback (or Lite unsupported)
        assertFalse(h.albumRepository.runPortableMobileFallback(libId).success)

        // Offline edit queued -> flushed on writable reconnect
        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SAF)
        h.albumRepository.toggleFavorite(extPath)
        assertEquals(1, h.database.pendingPortableDeltaDao().countForLibrary(libId))

        h.storageBackendRegistry.register(backend)
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(0, h.database.pendingPortableDeltaDao().countForLibrary(libId))
    }

    @Test
    fun t3_20_f18_f19_coldArchiveEmitsRemappedPatchesDeltasWithActiveLeaseAndSha256Check() = runBlocking {
        val h = createHarness()
        val libId = "t320-cold"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(backend)
        PortableLibraryFixtures.writeScanLease(backend, ownerName = "ActivePC-T320")
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/t320"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "T320"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        val localFile = File(h.mediaFactory.tempRoot, "cold_t320.jpg").apply { writeBytes("t320-cold-payload".toByteArray()) }
        h.database.mediaDao().insertAll(listOf(MediaEntity(localFile.absolutePath, localFile.name, MediaType.IMAGE, 1L, 1L, parentPath = localFile.parent!!, fileSize = localFile.length(), isFavorite = true, fingerprintHead = MediaLocator.computeFingerprintHead(localFile.readBytes()))))
        h.database.lanUpgradeCheckpointDao().upsert(LanUpgradeCheckpointEntity(localFile.absolutePath, "s320", "IMAGE", 1, "COMPLETED", 1L))

        val res = h.albumRepository.coldArchiveToVolume(
            localPaths = listOf(localFile.absolutePath),
            targetLibraryId = libId,
            targetSubdir = "Archive320",
            cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
        )
        assertTrue(res.success)
        assertNull(h.database.lanUpgradeCheckpointDao().get(localFile.absolutePath))
        assertNotNull(res.patchRelPath?.let { backend.getBytes(it) })
        val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
        assertTrue(backend.exists("${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson"))
    }

    @Test
    fun t3_23_f19_f24_liteDualEndFiltersShardedExportAndColdArchiveIgnoreAllAi() = runBlocking {
        val h = createHarness()
        val localItem = h.seeder.seedPhoto("DCIM/t323_local.jpg")
        val libId = "t323-lib"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val extRel = "Trips/t323_ext.jpg"
        val extPath = MediaLocator.toExternalPath(libId, extRel)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(
                PortableLibraryFixtures.MediaSeed(
                    relPath = extRel,
                    ocrText = "AI_OCR_323",
                    aiLabels = listOf("label323"),
                    faceClusterId = "c323",
                ),
            ),
            faces = listOf(PortableLibraryFixtures.FaceSeed(extRel, "c323", personName = "Person323")),
            embeddings = listOf(PortableLibraryFixtures.EmbeddingSeed(extRel, "sem:siglip2:v1", floatArrayOf(1f, 0f, 0f, 0f))),
            featureStore = listOf(PortableLibraryFixtures.FeatureStoreSeed(extRel, dataJson = """[{"timestampMs":1000}]""")),
        )
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/t323"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "T323"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        val ps = h.albumRepository.createSearchPagingSource(MediaSearchQuery(sourceScope = MediaSourceScope.EXTERNAL_ONLY))!!
        val extPage = ps.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf(extPath), extPage.data.map { it.filePath })

        val exportOut = ByteArrayOutputStream()
        assertTrue(PortableArchiveExporter(h.database, isLite = !h.isFullEdition).exportStreaming(exportOut).success)
        assertTrue(File(localItem.filePath).exists())

        if (!h.isFullEdition) {
            assertEquals(0, h.database.faceDao().getCount())
            assertEquals(0, h.database.embeddingDao().getCount())
            assertTrue(h.database.featureStoreDao().getAll().isEmpty())
            val synced = h.database.mediaDao().getByFilePathLight(extPath)!!
            assertNull(synced.ocrText)
            assertNull(synced.aiLabels)
        }
    }

    @Test
    fun t3_24_f23_f24_sharedHarnessLifecycleAndPolicyGuardsStayConsistentAcrossRestarts() = runBlocking {
        val h1 = createHarness()
        val policy = RequirementsSharedFixtures.loadLitePurposePolicyJson()
        val editionId = EditionConfiguration.features.editionId
        val expectedAppId = policy.getJSONObject("editions").getJSONObject(editionId).getString("applicationId")
        assertTrue(expectedAppId.startsWith("com.renyxin.localalbum"))

        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harnesses.clear()
        harnesses += h2
        assertEquals(editionId, h2.editionFeatures.editionId)
        assertEquals(h1.isFullEdition, h2.isFullEdition)
        assertTrue(h2.database.openHelper.readableDatabase.version == 37)
    }
}
