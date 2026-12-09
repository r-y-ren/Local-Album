package com.renyxin.localalbum.e2e.requirements

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.portable.ColdArchiveMigrator
import com.renyxin.localalbum.core.portable.MountSignal
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.portable.StorageBackendFactory
import com.renyxin.localalbum.core.portable.TcpProbe
import com.renyxin.localalbum.core.portable.VolumeMountMonitor
import com.renyxin.localalbum.core.portable.VolumeSyncOutcome
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SeekableStorageDataSource
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.data.backup.DatabaseExporter
import com.renyxin.localalbum.data.backup.DatabaseImporter
import com.renyxin.localalbum.data.backup.PortableArchiveExporter
import com.renyxin.localalbum.data.backup.PortableArchiveImporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.repo.PhysicalFileDeletion
import com.renyxin.localalbum.data.worker.TrashCleanupWorker
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.edition.EditionUiContribution
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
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
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Tier 4 Real-World Multi-Feature End-to-End Workload Suite (Shared Dual-Flavor — 7 tests):
 * S4-02, S4-03, S4-06, S4-07, S4-08, S4-09, S4-10.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier4SharedWorkloadsRequirementsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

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
    fun s4_02_dualChannelReadOnlySmbAndWritableUsbSafDisconnectIsolationAndFastReconnect() = runBlocking {
        val libId = "s4-02-dual"
        val smbBackend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        val safBackend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val extRel = "Trips/mountain_nas.jpg"
        val extPath = MediaLocator.toExternalPath(libId, extRel)

        PortableLibraryFixtures.populateLibrary(
            backend = smbBackend,
            alias = "Studio NAS",
            snapshotVersion = "v_s402_1",
            media = listOf(PortableLibraryFixtures.MediaSeed(extRel, capturedAtMs = 5_000L)),
            albums = listOf(PortableLibraryFixtures.AlbumSeed("alb-s402", "NAS Only Album", memberRelPaths = listOf(extRel))),
        )
        // Mirror identical library files onto SAF channel sharing same libraryId
        smbBackend.files.forEach { (k, v) -> safBackend.putBytes(k, v) }

        var smbReachable = true
        var safAttached = false
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                volumeMountMonitorDebounceMs = 60L,
                tcpProbe = TcpProbe { _, _, _ -> smbReachable },
                safAvailabilityChecker = { safAttached },
                volumeBackendFactory = StorageBackendFactory { vol, ch ->
                    when {
                        vol.libraryId != libId -> null
                        ch == StorageChannel.SMB && smbReachable -> smbBackend
                        ch == StorageChannel.SAF && safAttached -> safBackend
                        else -> null
                    }
                },
            ),
        )

        // 1. Mount guest RO SMB with Keystore secret
        val credKey = "smb_cred_s402"
        h.smbCredentialStore.putSecret(credKey, "guest-pass".toCharArray())
        val smbCand = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.42", share = "media", username = "guest", password = "guest-pass")
        h.portableLibraryProbe.claimOrMergeVolume(smbBackend, smbCand, PortableLibraryProbe.LibraryMetadata(libId, "Studio NAS"), smbCredentialKey = credKey)
        h.volumeMountMonitor.triggerProbeNow(libId, StorageChannel.SMB)
        assertEquals(StorageChannel.SMB, h.storageBackendRegistry.activeChannel(libId))
        assertTrue(h.database.libraryVolumeDao().getById(libId)!!.smbReadOnly)

        // 2. Plug writable USB SAF sharing libraryId -> upgrades active channel to SAF & preserves smbReadOnly=true
        safAttached = true
        val safCand = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/s402-usb")
        val merged = h.portableLibraryProbe.claimOrMergeVolume(safBackend, safCand, PortableLibraryProbe.LibraryMetadata(libId, "Studio NAS"))
        assertTrue(merged.smbReadOnly)
        assertFalse(merged.safReadOnly)
        assertEquals(StorageChannel.SAF, h.storageBackendRegistry.activeChannel(libId))

        // 3. Unplug USB while SMB drops -> 60ms debounce disconnect -> isOnline=0, album hidden, zero purges
        safAttached = false
        smbReachable = false
        h.volumeMountMonitor.submitSignal(MountSignal.Disconnect(libId, StorageChannel.SAF))
        h.volumeMountMonitor.submitSignal(MountSignal.Disconnect(libId, StorageChannel.SMB))
        val offDeadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < offDeadline && h.database.libraryVolumeDao().getById(libId)?.isOnline == true) {
            delay(20L)
        }
        assertFalse(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        assertNotNull(h.database.mediaDao().getByFilePathLight(extPath))
        assertTrue(h.database.customAlbumDao().observeVisibleAlbums().first().isEmpty())

        // 4. Fast reconnect unchanged snapshot
        smbReachable = true
        val volBeforeRe = h.database.libraryVolumeDao().getById(libId)!!
        assertEquals(VolumeSyncOutcome.FastReconnected, h.portableSnapshotSyncEngine.mountAndSync(volBeforeRe, smbBackend))
        assertTrue(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        assertEquals(1, h.database.customAlbumDao().observeVisibleAlbums().first().size)
    }

    @Test
    fun s4_03_offlineMultiDeviceConcurrentEditsCycleResolutionAndSnapshotConvergence() = runBlocking {
        val h = createHarness()
        val libId = "s4-03-concurrent"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "DCIM/concurrent.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        val fixture = PortableLibraryFixtures.populateLibrary(
            backend = backend,
            snapshotVersion = "v_s403_1",
            media = listOf(PortableLibraryFixtures.MediaSeed(rel, isFavorite = false)),
            albums = listOf(
                PortableLibraryFixtures.AlbumSeed("alb-1", "Album1", createdAtMs = 10L, updatedAtMs = 10L),
                PortableLibraryFixtures.AlbumSeed("alb-2", "Album2", createdAtMs = 10L, updatedAtMs = 10L),
            ),
        )
        val mk = fixture.mediaKeysByRelPath.getValue(rel)
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/s403"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "S403"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        // Phone A goes offline and queues favorite + Album2 -> Album1 move
        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SAF)
        h.albumRepository.toggleFavorite(extPath)
        val alb1 = h.database.customAlbumDao().getAlbumByUuid("alb-1")!!
        val alb2 = h.database.customAlbumDao().getAlbumByUuid("alb-2")!!
        h.albumRepository.moveCustomAlbum(alb2.albumId, alb1.albumId)
        assertTrue(h.database.pendingPortableDeltaDao().countForLibrary(libId) >= 2)

        // Meanwhile Phone B online writes Album1 -> Album2 and older favorite=false
        PortableLibraryFixtures.writeDeviceDeltas(
            backend = backend,
            deviceId = "phone-b",
            ops = listOf(
                PortableDeltaCodec.favoriteOp("op-b-fav", "phone-b", 100L, extPath, mk, false),
                PortableDeltaCodec.albumMoveOp("op-b-move", "phone-b", 200L, "alb-1", "alb-2"),
            ),
        )

        // Phone A reconnects -> flushes pending deltas -> replays -> breaks cycle deterministically
        h.storageBackendRegistry.register(backend)
        val synced = h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(VolumeSyncOutcome.Synced, synced)
        assertEquals(0, h.database.pendingPortableDeltaDao().countForLibrary(libId))
        assertTrue(h.database.mediaDao().getByFilePathLight(extPath)!!.isFavorite)

        val alb1After = h.database.customAlbumDao().getAlbumByUuid("alb-1")!!
        val alb2After = h.database.customAlbumDao().getAlbumByUuid("alb-2")!!
        assertFalse("Album hierarchy must remain acyclic", alb1After.parentId == alb2After.albumId && alb2After.parentId == alb1After.albumId)

        // Simulate PC compaction swapping manifest.current.json and pruning old deltas
        val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
        backend.delete("${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson")
        backend.delete("${VolumeMountMonitor.DELTAS_DIR_REL}/phone-b.ndjson")
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            snapshotVersion = "v_s403_compacted",
            media = listOf(PortableLibraryFixtures.MediaSeed(rel, isFavorite = true)),
        )
        val afterCompact = h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(VolumeSyncOutcome.Synced, afterCompact)
        assertTrue(h.database.mediaDao().getByFilePathLight(extPath)!!.isFavorite)
    }

    @Test
    fun s4_06_dualEndCoexistenceToColdArchiveMigrationWithUiBadgesAndScopeFilters() {
        val h = createHarness()
        val libId = "s4-06-t7"
        val t7Backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = false)
        val sharedBytes = "s406-dual-backup-bytes".toByteArray(StandardCharsets.UTF_8)
        val localDir = File(h.mediaFactory.tempRoot, "s406_phone").apply { mkdirs() }
        val localDualFile = File(localDir, "dual_photo.jpg").apply { writeBytes(sharedBytes) }
        val localOnlyFile = File(localDir, "phone_only_s406.jpg").apply { writeBytes("phone-only-s406".toByteArray()) }

        val localDualEntity = MediaEntity(
            filePath = localDualFile.absolutePath,
            fileName = localDualFile.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 4_000_000L,
            modifiedAtMs = 4_000_000L,
            parentPath = localDir.absolutePath,
            fileSize = sharedBytes.size.toLong(),
            fingerprintHead = MediaLocator.computeFingerprintHead(sharedBytes),
        )
        val localOnlyEntity = MediaEntity(
            filePath = localOnlyFile.absolutePath,
            fileName = localOnlyFile.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 3_000_000L,
            modifiedAtMs = 3_000_000L,
            parentPath = localDir.absolutePath,
            fileSize = localOnlyFile.length(),
            fingerprintHead = MediaLocator.computeFingerprintHead(localOnlyFile.readBytes()),
        )
        val extDualRel = "Backup/dual_photo.jpg"
        val extDualPath = MediaLocator.toExternalPath(libId, extDualRel)

        runBlocking {
            h.database.mediaDao().insertAll(listOf(localDualEntity, localOnlyEntity))
            h.database.homeMediaSnapshotDao().replaceFromCanonical(1L)
            h.database.lanUpgradeCheckpointDao().upsert(LanUpgradeCheckpointEntity(localOnlyFile.absolutePath, "s1", "IMAGE", 1, "COMPLETED", 1L))

            PortableLibraryFixtures.populateLibrary(
                backend = t7Backend,
                media = listOf(PortableLibraryFixtures.MediaSeed(extDualRel, bytes = sharedBytes, capturedAtMs = 4_000_000L)),
            )
            val vol = h.portableLibraryProbe.claimOrMergeVolume(
                backend = t7Backend,
                candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/s406"),
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "T7-406"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(vol, t7Backend)
            assertEquals(setOf(localDualEntity.filePath, extDualPath), h.albumRepository.findDualBackedUpPaths(listOf(localDualEntity.filePath, localOnlyEntity.filePath, extDualPath)))
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("source_scope_all"), useUnmergedTree = true).assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("source_scope_local"), useUnmergedTree = true).performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("source_scope_external"), useUnmergedTree = true).performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue(composeRule.onAllNodesWithText("phone_only_s406.jpg").fetchSemanticsNodes(false).isEmpty())
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("source_scope_all"), useUnmergedTree = true).performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilCondition(composeRule = composeRule, description = "dual badge") {
            composeRule.onAllNodesWithText("已双端备份", useUnmergedTree = true).fetchSemanticsNodes(false).isNotEmpty()
        }

        runBlocking {
            // Read-only cold archive fails closed
            val roRes = h.albumRepository.coldArchiveToVolume(
                localPaths = listOf(localOnlyFile.absolutePath),
                targetLibraryId = libId,
                targetSubdir = "Cold406",
                cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
            )
            assertFalse(roRes.success)
            assertTrue(roRes.deniedReadOnly)

            // Writable T7 with active scan.lease.json succeeds, cleans checkpoints & purges local DB
            t7Backend.writableState = true
            PortableLibraryFixtures.writeScanLease(t7Backend, ownerName = "ActivePC")
            val rwRes = h.albumRepository.coldArchiveToVolume(
                localPaths = listOf(localOnlyFile.absolutePath),
                targetLibraryId = libId,
                targetSubdir = "Cold406",
                cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
            )
            assertTrue(rwRes.success)
            assertFalse(localOnlyFile.exists())
            assertNull(h.database.lanUpgradeCheckpointDao().get(localOnlyFile.absolutePath))
            assertNull(h.database.mediaDao().getByFilePathLight(localOnlyFile.absolutePath))
            assertNotNull(h.database.mediaDao().getByFilePathLight(rwRes.migratedExtPaths.single()))
        }
    }

    @Test
    fun s4_07_shardedStreamingExportOver500RowsAndNonDestructiveMerge() = runBlocking {
        val h = createHarness()
        val srcDir = "/storage/emulated/0/PhoneA"
        val media = (0 until 260).map { i ->
            MediaEntity("$srcDir/img_%03d.jpg".format(i), "img_%03d.jpg".format(i), MediaType.IMAGE, 1_000L + i, 1_000L + i, parentPath = srcDir, fileSize = 128L)
        }
        h.database.mediaDao().insertAll(media)
        val blob = EmbeddingCodec.encodeQuantized(FloatArray(32) { 0.1f })
        val embs = media.flatMap { m ->
            listOf(
                MediaEmbedding(m.filePath, "", 1, 1L, "s1", blob, "p1", "m1", 32, "space_1", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
                MediaEmbedding(m.filePath, "", 1, 2L, "s2", blob, "p2", "m2", 32, "space_2", 1L, EmbeddingCodec.CODEC_ID_SQ8, 1),
            )
        }
        h.database.embeddingDao().insertEmbeddings(embs)

        h.context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        val zipOut = ByteArrayOutputStream()
        val exportRes = PortableArchiveExporter(h.database, isLite = false).exportStreaming(
            outputStream = zipOut,
            scope = PortableArchiveExporter.ExportScope.Directories(setOf(srcDir)),
            includeOriginals = false,
            maxShardBytes = 4096L,
        )
        assertTrue(exportRes.success)
        assertEquals(260, exportRes.mediaCount)
        assertEquals(520, exportRes.embeddingCount)
        assertEquals(0, h.context.cacheDir.listFiles()?.size ?: 0)

        var shardCount = 0
        ZipInputStream(ByteArrayInputStream(zipOut.toByteArray())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name.contains("/embeddings_")) shardCount++
                zis.closeEntry()
            }
        }
        assertTrue(shardCount >= 2)

        val phoneBDb = createRoomDb()
        phoneBDb.mediaDao().insertAll(listOf(MediaEntity("/storage/emulated/0/ExistingB/keep.jpg", "keep.jpg", MediaType.IMAGE, 1L, 1L, parentPath = "/storage/emulated/0/ExistingB", fileSize = 10L)))
        val mergeRes = PortableArchiveImporter(phoneBDb, isLite = false).mergeFromStream(
            inputStream = ByteArrayInputStream(zipOut.toByteArray()),
            rootMapping = mapOf(srcDir to "/storage/emulated/0/RestoredB"),
        )
        assertTrue(mergeRes.success)
        assertNotNull(phoneBDb.mediaDao().getByFilePathLight("/storage/emulated/0/ExistingB/keep.jpg"))
        assertNotNull(phoneBDb.mediaDao().getByFilePathLight("/storage/emulated/0/RestoredB/img_259.jpg"))
        assertNotNull(phoneBDb.embeddingDao().getByFilePathInSpace("/storage/emulated/0/RestoredB/img_259.jpg", "space_2"))
    }

    @Test
    fun s4_08_androidLiteFullPortableNasJourneyAndStrictComplianceIsolation() {
        val h = createHarness()
        val libId = "s4-08-nas"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val photoRel = "Trips/pic.jpg"
        val videoRel = "Trips/clip.mp4"
        val extPhoto = MediaLocator.toExternalPath(libId, photoRel)
        val extVideo = MediaLocator.toExternalPath(libId, videoRel)
        val videoPayload = ByteArray(300_000) { (it % 251).toByte() }

        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(
                PortableLibraryFixtures.MediaSeed(photoRel, ocrText = "LITE_FORBIDDEN_OCR", aiLabels = listOf("forbidden_ai"), faceClusterId = "c1"),
                PortableLibraryFixtures.MediaSeed(videoRel, bytes = videoPayload, mediaType = "VIDEO", durationMs = 25_000L),
            ),
            faces = listOf(PortableLibraryFixtures.FaceSeed(photoRel, "c1", personName = "SecretName")),
            embeddings = listOf(PortableLibraryFixtures.EmbeddingSeed(photoRel, "sem:siglip2:v1", floatArrayOf(1f, 0f, 0f, 0f))),
            featureStore = listOf(PortableLibraryFixtures.FeatureStoreSeed(videoRel, dataJson = JSONArray().put(JSONObject().put("timestampMs", 5_000L).put("kind", "vlm").put("label", "Clip")).toString())),
            albums = listOf(PortableLibraryFixtures.AlbumSeed("alb-s408", "Vacation", memberRelPaths = listOf(photoRel))),
        )

        runBlocking {
            val vol = h.portableLibraryProbe.claimOrMergeVolume(
                backend = backend,
                candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/s408"),
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "NAS-408"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

            // Stream 4K video seek works on both flavors
            val ds = SeekableStorageDataSource(h.storageBackendRegistry)
            val uri = SeekableStorageDataSource.toMedia3Uri(extVideo)
            ds.open(androidx.media3.datasource.DataSpec.Builder().setUri(uri).setKey(extVideo).setPosition(262_144L).setLength(64L).build())
            val buf = ByteArray(64)
            assertEquals(64, ds.read(buf, 0, 64))
            ds.close()

            // Custom album sync via deltas works on both flavors
            val alb = h.database.customAlbumDao().getAlbumByUuid("alb-s408")!!
            h.albumRepository.renameCustomAlbum(alb.albumId, "Vacation2026")
            val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
            assertTrue(PortableDeltaCodec.parseNdjson(backend.getText("${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson").orEmpty()).any { it.opType == PortableDeltaCodec.OP_ALBUM_UPSERT })

            val markers = EditionUiContribution.loadVideoMarkers(h.albumViewModel, extVideo)
            if (!h.isFullEdition) {
                assertTrue(markers.isEmpty())
                assertEquals(0, h.database.faceDao().getCount())
                assertEquals(0, h.database.embeddingDao().getCount())
                assertTrue(h.database.featureStoreDao().getAll().isEmpty())
                val synced = h.database.mediaDao().getByFilePathLight(extPhoto)!!
                assertNull(synced.ocrText)
                assertNull(synced.aiLabels)
                assertFalse(h.albumRepository.runPortableMobileFallback(libId).success)
            } else {
                assertEquals(1, markers.size)
            }
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        if (!h.isFullEdition) {
            // In lite, FaceSwap remains available interactively while Plugin Manager / People / LAN Upgrade are strictly absent
            ComposeE2eUtils.waitUntilText(composeRule, "换脸").assertIsDisplayed()
            assertTrue(composeRule.onAllNodesWithText("AI 插件管理").fetchSemanticsNodes(false).isEmpty())
            assertTrue(composeRule.onAllNodesWithText("人物相册").fetchSemanticsNodes(false).isEmpty())
            assertTrue(composeRule.onAllNodesWithText("局域网电脑全量 AI 升级", substring = true).fetchSemanticsNodes(false).isEmpty())
        } else {
            ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
        }
    }

    @Test
    fun s4_09_blankPhoneDisasterRecoveryMigration36To37RestoreAndT7Remount() = runBlocking {
        // 1. Upgrade legacy v36 SQLite DB via MIGRATION_36_37
        val v36File = tempFolder.newFile("s409_v36.db")
        val migrated = RequirementsSharedFixtures.openAndMigrateV36Database(
            ApplicationProvider.getApplicationContext(),
            v36File,
            seedV36Data = true,
        )
        migrated.use { db ->
            db.query("SELECT spaceId FROM media_embeddings WHERE filePath='/storage/emulated/0/DCIM/v36.jpg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("semantic:legacy:v24", c.getString(0))
            }
        }

        // 2. Phone A exports v37 backup containing local + ext:// item
        val h1 = createHarness()
        val libId = "t7-s409"
        val t7Backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val extRel = "Trips/recovery.jpg"
        val extPath = MediaLocator.toExternalPath(libId, extRel)
        h1.seeder.seedPhoto("DCIM/local_s409.jpg")
        PortableLibraryFixtures.populateLibrary(t7Backend, media = listOf(PortableLibraryFixtures.MediaSeed(extRel)))
        val vol1 = h1.portableLibraryProbe.claimOrMergeVolume(t7Backend, PortableLibraryProbe.ProbeCandidate.Saf("content://tree/s409"), PortableLibraryProbe.LibraryMetadata(libId, "T7-409"))
        h1.portableSnapshotSyncEngine.mountAndSync(vol1, t7Backend)

        val backupZip = tempFolder.newFile("s409_backup.zip")
        assertTrue(h1.databaseExporter.exportToFile(backupZip, "PhoneA").success)

        // 3. Blank Phone B restores backup -> external rows forced isOnline=0
        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = false)
        harnesses.clear()
        harnesses += h2
        assertTrue(h2.databaseImporter.importFromFile(backupZip).success)
        assertFalse(h2.database.mediaDao().getByFilePathLight(extPath)!!.isOnline)
        assertTrue(h2.database.libraryVolumeDao().getAll().isEmpty())

        // 4. T7 plug-in re-claims libraryId and restores online visibility
        val vol2 = h2.portableLibraryProbe.claimOrMergeVolume(t7Backend, PortableLibraryProbe.ProbeCandidate.Saf("content://tree/s409"), PortableLibraryProbe.LibraryMetadata(libId, "T7-409"))
        h2.portableSnapshotSyncEngine.mountAndSync(vol2, t7Backend)
        assertTrue(h2.database.mediaDao().getByFilePathLight(extPath)!!.isOnline)
    }

    @Test
    fun s4_10_trashPartitioning30DayLocalCleanupAndFailClosedExternalPurge() = runBlocking {
        val h = createHarness()
        val nowMs = 20_000_000_000L
        val oldDeletedMs = nowMs - TimeUnit.DAYS.toMillis(35)

        val localExpired = h.seeder.seedPhoto("DCIM/s410_local_exp.jpg", isTrashed = true, deletedAtMs = oldDeletedMs)
        val smbLib = "s410-smb"
        val smbBackend = FakeStorageBackend(smbLib, StorageChannel.SMB, writable = false)
        val smbTrashRel = "NAS/smb_trash.jpg"
        val smbTrashPath = MediaLocator.toExternalPath(smbLib, smbTrashRel)
        PortableLibraryFixtures.populateLibrary(smbBackend, media = listOf(PortableLibraryFixtures.MediaSeed(smbTrashRel, isTrashed = true, deletedAtMs = oldDeletedMs)))
        val smbVol = h.portableLibraryProbe.claimOrMergeVolume(smbBackend, PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.45", share = "nas"), PortableLibraryProbe.LibraryMetadata(smbLib, "SMB-410"))
        h.portableSnapshotSyncEngine.mountAndSync(smbVol, smbBackend)

        val usbLib = "s410-usb"
        val usbBackend = FakeStorageBackend(usbLib, StorageChannel.SAF, writable = true)
        val usbTrashRel = "USB/usb_trash.jpg"
        val usbTrashPath = MediaLocator.toExternalPath(usbLib, usbTrashRel)
        val usbFixture = PortableLibraryFixtures.populateLibrary(usbBackend, media = listOf(PortableLibraryFixtures.MediaSeed(usbTrashRel, isTrashed = true, deletedAtMs = oldDeletedMs)))
        val usbVol = h.portableLibraryProbe.claimOrMergeVolume(usbBackend, PortableLibraryProbe.ProbeCandidate.Saf("content://tree/s410-usb"), PortableLibraryProbe.LibraryMetadata(usbLib, "USB-410"))
        h.portableSnapshotSyncEngine.mountAndSync(usbVol, usbBackend)

        // 1. 30-day TrashCleanupWorker purges ONLY local expired trash
        val worker = TestListenableWorkerBuilder<TrashCleanupWorker>(h.context).build()
        worker.runCleanup(h.albumRepository, nowMs = nowMs)
        assertNull(h.database.mediaDao().getByFilePathLight(localExpired.filePath))
        assertNotNull(h.database.mediaDao().getByFilePathLight(smbTrashPath))
        assertNotNull(h.database.mediaDao().getByFilePathLight(usbTrashPath))

        // 2. PhysicalFileDeletion fails closed on ext://
        assertEquals("EXTERNAL_UNSUPPORTED", PhysicalFileDeletion.delete(listOf(usbTrashPath)).items.single().errorCode)

        // 3. Read-only SMB permanent delete fails closed
        assertEquals(0, h.albumRepository.permanentlyDelete(listOf(smbTrashPath)).completed)
        assertTrue(smbBackend.exists(smbTrashRel))

        // 4. Writable USB permanent delete removes file, thumbs, DB row & emits OP_PURGE delta
        assertEquals(1, h.albumRepository.permanentlyDelete(listOf(usbTrashPath)).completed)
        assertFalse(usbBackend.exists(usbTrashRel))
        assertFalse(usbBackend.exists(MediaLocator.thumbRelPath("grid", usbFixture.mediaKeysByRelPath.getValue(usbTrashRel))))
        assertNull(h.database.mediaDao().getByFilePathLight(usbTrashPath))
        val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
        assertTrue(PortableDeltaCodec.parseNdjson(usbBackend.getText("${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson").orEmpty()).any { it.opType == PortableDeltaCodec.OP_PURGE })
    }
}
