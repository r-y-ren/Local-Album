package com.renyxin.localalbum.e2e

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.portable.ColdArchiveMigrator
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.portable.StorageBackendFactory
import com.renyxin.localalbum.core.portable.TcpProbe
import com.renyxin.localalbum.core.portable.VolumeSyncOutcome
import com.renyxin.localalbum.core.search.FtsQueryBuilder
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.data.backup.PortableArchiveExporter
import com.renyxin.localalbum.data.backup.PortableArchiveImporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.worker.TrashCleanupWorker
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.components.MediaGridCell
import com.renyxin.localalbum.ui.components.MediaGridCellTestTags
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class PortableVolumeMountAndSyncE2eTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val harnesses = mutableListOf<SimulatedUserAppHarness>()

    private fun createHarness(
        config: SimulatedUserAppHarness.HarnessConfig = SimulatedUserAppHarness.HarnessConfig(),
    ): SimulatedUserAppHarness = SimulatedUserAppHarness(config).also { harnesses += it }

    @After
    fun tearDown() {
        harnesses.asReversed().forEach { runCatching { it.close() } }
        harnesses.clear()
    }

    @Test
    fun probe_unindexedVsExistingLibrary_mergesUsbAndSmbSameLibraryId_andRejectsNestedRoot() = runBlocking {
        val h = createHarness()

        // 1. Unindexed SAF root -> "待电脑识别" with zero .localalbum/ or AI rows
        val unindexedSaf = FakeStorageBackend("probe-unidx", StorageChannel.SAF, writable = true).apply {
            putBytes("DCIM/raw_1.jpg", PortableLibraryFixtures.minimalPngBytes())
        }
        val unidxCand = PortableLibraryProbe.ProbeCandidate.Saf(
            treeUri = "content://com.android.externalstorage.documents/tree/USB1%3ADcim",
            displayName = "USB Stick",
        )
        val unidxProbe = h.portableLibraryProbe.probe(unindexedSaf, unidxCand)
        assertTrue(unidxProbe is PortableLibraryProbe.ProbeResult.UnindexedDirectory)
        assertEquals("待电脑识别", (unidxProbe as PortableLibraryProbe.ProbeResult.UnindexedDirectory).statusLabel)
        assertFalse(unindexedSaf.exists(PortableLibraryProbe.LIBRARY_JSON_REL))
        assertEquals(0, h.database.mediaDao().getCount())
        assertEquals(0, h.database.embeddingDao().getCount())

        // 2. Existing .localalbum/ library on writable USB SAF + read-only SMB sharing same libraryId
        val libId = "shared-t7-studio"
        val usbBackend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(
            backend = usbBackend,
            alias = "T7 Studio",
            snapshotVersion = "v_1000_0001",
            media = listOf(
                PortableLibraryFixtures.MediaSeed(
                    relPath = "Trips/mountain.jpg",
                    capturedAtMs = 1_700_000_100_000L,
                ),
            ),
        )
        PortableLibraryFixtures.writeScanLease(
            backend = usbBackend,
            ownerName = "Workstation-PC",
            processedCount = 1,
            totalCount = 10,
        )

        val safCandidate = PortableLibraryProbe.ProbeCandidate.Saf(
            treeUri = "content://com.android.externalstorage.documents/tree/T7%3ALibrary",
            displayName = "Samsung T7",
        )
        val existingProbe = h.portableLibraryProbe.probe(usbBackend, safCandidate)
        assertTrue(existingProbe is PortableLibraryProbe.ProbeResult.ExistingLibrary)
        val existingInfo = existingProbe as PortableLibraryProbe.ProbeResult.ExistingLibrary
        assertTrue(existingInfo.hasActiveLease)
        assertEquals("Workstation-PC", existingInfo.lease?.ownerName)
        assertNull(existingInfo.existingVolume)

        val claimedSaf = h.albumRepository.claimOrMergePortableCandidate(
            candidate = safCandidate,
            backend = usbBackend,
            metadata = existingInfo.metadata,
        )
        assertEquals(libId, claimedSaf.libraryId)
        assertFalse(claimedSaf.safReadOnly)

        // Probe & merge same libraryId over read-only SMB
        val smbBackend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.writeLibraryJson(smbBackend, libraryId = libId, alias = "T7 Studio")
        val smbCandidate = PortableLibraryProbe.ProbeCandidate.Smb(
            host = "192.168.1.88",
            port = 445,
            share = "studio",
            subdir = "photos",
            username = "nas",
            password = "secret",
        )
        val smbProbe = h.portableLibraryProbe.probe(smbBackend, smbCandidate)
        assertTrue(smbProbe is PortableLibraryProbe.ProbeResult.ExistingLibrary)
        assertNotNull((smbProbe as PortableLibraryProbe.ProbeResult.ExistingLibrary).existingVolume)

        val merged = h.portableLibraryProbe.claimOrMergeVolume(
            backend = smbBackend,
            candidate = smbCandidate,
            metadata = smbProbe.metadata,
            smbCredentialKey = "smb_cred_t7_test",
        )
        val volumes = h.database.libraryVolumeDao().getAll()
        assertEquals(1, volumes.size)
        assertEquals(libId, merged.libraryId)
        assertEquals(safCandidate.treeUri, merged.safTreeUri)
        assertFalse(merged.safReadOnly)
        assertEquals("192.168.1.88", merged.smbHost)
        assertEquals("studio", merged.smbShare)
        assertEquals("photos", merged.smbSubdir)
        assertTrue(merged.smbReadOnly)
        assertEquals(StorageChannel.SAF, h.storageBackendRegistry.activeChannel(libId))

        // 3. Reject nested roots (both SMB nested subdir and Local child under .localalbum/)
        val nestedSmbCandidate = PortableLibraryProbe.ProbeCandidate.Smb(
            host = "192.168.1.88",
            port = 445,
            share = "studio",
            subdir = "photos/2026",
        )
        val nestedSmbProbe = h.portableLibraryProbe.probe(
            FakeStorageBackend("probe-nested-smb", StorageChannel.SMB),
            nestedSmbCandidate,
        )
        assertTrue(nestedSmbProbe is PortableLibraryProbe.ProbeResult.NestedRootRejected)

        val localParent = File(h.mediaFactory.tempRoot, "local_lib_parent").apply { mkdirs() }
        File(localParent, ".localalbum").mkdirs()
        File(localParent, PortableLibraryProbe.LIBRARY_JSON_REL).writeText(
            """{"libraryId":"local-parent-1","alias":"Parent","formatVersion":1,"createdAtMs":1000}""",
        )
        val localChild = File(localParent, "child_sub").apply { mkdirs() }
        val nestedLocalProbe = h.portableLibraryProbe.probe(
            FakeStorageBackend("probe-nested-local", StorageChannel.LOCAL),
            PortableLibraryProbe.ProbeCandidate.Local(localChild.absolutePath),
        )
        assertTrue(nestedLocalProbe is PortableLibraryProbe.ProbeResult.NestedRootRejected)
    }

    @Test
    fun disconnectOnlineLifecycle_customAlbumsIsolation_fastReconnect_30dTrashExclusion_andPurgeGuards() = runBlocking {
        val libId = "nas-lifecycle"
        val smbBackend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        var smbReachable = true

        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                tcpProbe = TcpProbe { _, _, _ -> smbReachable },
                volumeBackendFactory = StorageBackendFactory { vol, ch ->
                    if (vol.libraryId == libId && ch == StorageChannel.SMB && smbReachable) smbBackend else null
                },
            ),
        )

        val nowMs = 10_000_000_000L
        val oldDeletedAtMs = nowMs - TimeUnit.DAYS.toMillis(35)
        val localPhoto = h.seeder.seedPhoto("DCIM/local_keep.jpg")
        val localExpiredTrash = h.seeder.seedPhoto(
            relativePath = "DCIM/local_expired_trash.jpg",
            isTrashed = true,
            deletedAtMs = oldDeletedAtMs,
        )

        val extPhotoRel = "Trips/ext_keep.jpg"
        val extTrashRel = "Trips/ext_trash.jpg"
        val extPhotoPath = MediaLocator.toExternalPath(libId, extPhotoRel)
        val extTrashPath = MediaLocator.toExternalPath(libId, extTrashRel)

        val fixture = PortableLibraryFixtures.populateLibrary(
            backend = smbBackend,
            alias = "NAS Lifecycle",
            snapshotVersion = "v_life_1",
            createdAtMs = 1_000L,
            media = listOf(
                PortableLibraryFixtures.MediaSeed(relPath = extPhotoRel, capturedAtMs = 2_000L),
                PortableLibraryFixtures.MediaSeed(
                    relPath = extTrashRel,
                    capturedAtMs = 1_500L,
                    isTrashed = true,
                    deletedAtMs = oldDeletedAtMs,
                ),
            ),
            albums = listOf(
                PortableLibraryFixtures.AlbumSeed(
                    albumUuid = "alb-ext-only",
                    name = "External Only Album",
                    memberRelPaths = listOf(extPhotoRel),
                ),
                PortableLibraryFixtures.AlbumSeed(
                    albumUuid = "alb-mixed",
                    name = "Mixed Album",
                    memberRelPaths = listOf(extPhotoRel),
                ),
            ),
        )
        val extTrashKey = fixture.mediaKeysByRelPath.getValue(extTrashRel)
        val extTrashGridThumb = MediaLocator.thumbRelPath("grid", extTrashKey)
        val extTrashPreviewThumb = MediaLocator.thumbRelPath("preview", extTrashKey)
        assertTrue(smbBackend.exists(extTrashGridThumb))
        assertTrue(smbBackend.exists(extTrashPreviewThumb))

        // Claim & sync SMB volume via VolumeMountMonitor
        val smbCandidate = PortableLibraryProbe.ProbeCandidate.Smb(
            host = "192.168.1.90",
            share = "photos",
            alias = "NAS Lifecycle",
        )
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = smbBackend,
            candidate = smbCandidate,
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "NAS Lifecycle"),
        )
        h.volumeMountMonitor.triggerProbeNow(libId, StorageChannel.SMB)
        val mixedAlbum = h.database.customAlbumDao().getAlbumByUuid("alb-mixed")!!
        h.albumRepository.addMediaToCustomAlbum(mixedAlbum.albumId, listOf(localPhoto.filePath))

        // Online: both albums visible, mixed album has 2 items
        val onlineAlbums = h.database.customAlbumDao().observeVisibleAlbums().first()
        assertEquals(setOf("External Only Album", "Mixed Album"), onlineAlbums.map { it.name }.toSet())
        assertEquals(
            2,
            h.database.customAlbumDao().observeDirectStats().first()
                .first { it.albumId == mixedAlbum.albumId }.directMediaCount,
        )

        // Disconnect -> flips isOnline = 0, zero purge, external-only album hidden, mixed shows local only
        smbReachable = false
        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SMB)
        assertFalse(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        assertFalse(h.database.mediaDao().getByFilePathLight(extPhotoPath)!!.isOnline)
        assertNotNull("Disconnect must NOT purge external media rows", h.database.mediaDao().getByFilePathLight(extPhotoPath))

        val offlineAlbums = h.database.customAlbumDao().observeVisibleAlbums().first()
        assertEquals(listOf("Mixed Album"), offlineAlbums.map { it.name })
        assertEquals(
            1,
            h.database.customAlbumDao().observeDirectStats().first()
                .first { it.albumId == mixedAlbum.albumId }.directMediaCount,
        )

        // Reconnect unchanged snapshot -> fast reconnect recovers online state cleanly
        smbReachable = true
        h.volumeMountMonitor.triggerProbeNow(libId, StorageChannel.SMB)
        assertTrue(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        assertTrue(h.database.mediaDao().getByFilePathLight(extPhotoPath)!!.isOnline)
        assertEquals(
            VolumeSyncOutcome.FastReconnected,
            h.portableSnapshotSyncEngine.mountAndSync(
                h.database.libraryVolumeDao().getById(libId)!!,
                smbBackend,
            ),
        )
        assertEquals(2, h.database.customAlbumDao().observeVisibleAlbums().first().size)

        // 30-day TrashCleanupWorker purges expired local trash, strictly preserves external trash
        val cleanupWorker = TestListenableWorkerBuilder<TrashCleanupWorker>(h.context).build()
        cleanupWorker.runCleanup(h.albumRepository, nowMs = nowMs)
        assertNull(h.database.mediaDao().getByFilePathLight(localExpiredTrash.filePath))
        assertNotNull("TrashCleanupWorker must preserve external trash", h.database.mediaDao().getByFilePathLight(extTrashPath))

        // Read-only explicit purge fails closed
        val roPurge = h.albumRepository.permanentlyDelete(listOf(extTrashPath))
        assertEquals(0, roPurge.completed)
        assertTrue(smbBackend.exists(extTrashRel))
        assertTrue(smbBackend.exists(extTrashGridThumb))
        assertNotNull(h.database.mediaDao().getByFilePathLight(extTrashPath))

        // Writable explicit purge deletes source, thumbs/, emits OP_PURGE delta, and purges Room row
        smbBackend.writableState = true
        val rwPurge = h.albumRepository.permanentlyDelete(listOf(extTrashPath))
        assertEquals(1, rwPurge.completed)
        assertFalse(smbBackend.exists(extTrashRel))
        assertFalse(smbBackend.exists(extTrashGridThumb))
        assertFalse(smbBackend.exists(extTrashPreviewThumb))
        assertNull(h.database.mediaDao().getByFilePathLight(extTrashPath))
        val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
        val deltaText = smbBackend.getText(".localalbum/deltas/$deviceId.ndjson").orEmpty()
        assertTrue(PortableDeltaCodec.parseNdjson(deltaText).any { it.opType == PortableDeltaCodec.OP_PURGE })
    }

    @Test
    fun multiDevicePatchesAndDeltas_dualEndUiChipsAndBadge_scopedExportMerge_andColdArchive() {
        val h = createHarness()
        val libId = "t7-sync-export"
        val t7Backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)

        // Dual-backed-up local file + local-only file
        val sharedBytes = "dual-backup-identical-content-2026".toByteArray(StandardCharsets.UTF_8)
        val localDir = File(h.mediaFactory.tempRoot, "phone_dcim").apply { mkdirs() }
        val localDualFile = File(localDir, "shared_trip.jpg").apply { writeBytes(sharedBytes) }
        val localOnlyFile = File(localDir, "phone_only.jpg").apply { writeBytes("phone-only-bytes".toByteArray()) }

        val localDualEntity = MediaEntity(
            filePath = localDualFile.absolutePath,
            fileName = localDualFile.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 3_000_000L,
            modifiedAtMs = 3_000_000L,
            parentPath = localDir.absolutePath,
            fileSize = sharedBytes.size.toLong(),
            fingerprintHead = MediaLocator.computeFingerprintHead(sharedBytes.inputStream()),
        )
        val localOnlyEntity = MediaEntity(
            filePath = localOnlyFile.absolutePath,
            fileName = localOnlyFile.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 2_000_000L,
            modifiedAtMs = 2_000_000L,
            parentPath = localDir.absolutePath,
            fileSize = localOnlyFile.length(),
            fingerprintHead = MediaLocator.computeFingerprintHead(localOnlyFile.inputStream()),
        )
        val extDualRel = "Archive/shared_trip.jpg"
        val extPatchRel = "Archive/from_patch.jpg"
        val extDualPath = MediaLocator.toExternalPath(libId, extDualRel)
        val extPatchPath = MediaLocator.toExternalPath(libId, extPatchRel)
        lateinit var fixture: PortableLibraryFixtures.BuiltLibraryFixture

        runBlocking {
            h.database.mediaDao().insertAll(listOf(localDualEntity, localOnlyEntity))
            h.database.homeMediaSnapshotDao().replaceFromCanonical(1L)

            // Populate T7 with dual-backed-up ext copy + patch + multi-device deltas
            val patchBytes = "patch-photo-content".toByteArray(StandardCharsets.UTF_8)
            val patchMk = MediaLocator.computeMediaKey(
                libId,
                extPatchRel,
                patchBytes.size.toLong(),
                MediaLocator.computeFingerprintHead(patchBytes.inputStream()),
            )
            t7Backend.putBytes(extPatchRel, patchBytes)

            fixture = PortableLibraryFixtures.populateLibrary(
                backend = t7Backend,
                alias = "Samsung T7",
                snapshotVersion = "v_sync_1",
                media = listOf(
                    PortableLibraryFixtures.MediaSeed(
                        relPath = extDualRel,
                        bytes = sharedBytes,
                        capturedAtMs = 3_000_000L,
                        syncTier = "PC_HIGH",
                    ),
                ),
                tags = listOf(
                    PortableLibraryFixtures.TagSeed(
                        tagUuid = "tag-travel",
                        name = "Travel",
                        taggedRelPaths = listOf(extDualRel),
                    ),
                ),
            )
            PortableLibraryFixtures.writePatchZip(
                backend = t7Backend,
                patchFilename = "pc_patch_001.zip",
                createdAtMs = 2_000L,
                tables = mapOf(
                    "media" to listOf(
                        JSONObject().apply {
                            put("filePath", extPatchPath)
                            put("relativePath", extPatchRel)
                            put("mediaKey", patchMk)
                            put("fileSize", patchBytes.size.toLong())
                            put("fingerprintHead", MediaLocator.computeFingerprintHead(patchBytes.inputStream()))
                            put("capturedAtMs", 1_500_000L)
                            put("modifiedAtMs", 1_500_000L)
                            put("syncTier", "PC_HIGH")
                        },
                    ),
                ),
            )
            PortableLibraryFixtures.writeDeviceDeltas(
                backend = t7Backend,
                deviceId = "pc-device-1",
                ops = listOf(
                    PortableDeltaCodec.favoriteOp("op-pc-1", "pc-device-1", 500L, extPatchPath, patchMk, true),
                ),
            )
            PortableLibraryFixtures.writeDeviceDeltas(
                backend = t7Backend,
                deviceId = "tablet-device-2",
                ops = listOf(
                    // Older ts=100 must lose LWW to pc-device-1 ts=500
                    PortableDeltaCodec.favoriteOp("op-tab-1", "tablet-device-2", 100L, extPatchPath, patchMk, false),
                ),
            )

            val safCand = PortableLibraryProbe.ProbeCandidate.Saf(
                treeUri = "content://com.android.externalstorage.documents/tree/T7%3ASync",
                displayName = "Samsung T7",
            )
            h.albumRepository.claimOrMergePortableCandidate(
                candidate = safCand,
                backend = t7Backend,
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "Samsung T7"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, t7Backend)

            // Multi-device patch + LWW delta replay verified
            val syncedPatchItem = h.database.mediaDao().getByFilePathLight(extPatchPath)
            assertNotNull(syncedPatchItem)
            assertTrue(syncedPatchItem!!.isFavorite)
            assertEquals(
                setOf(localDualEntity.filePath, extDualPath),
                h.albumRepository.findDualBackedUpPaths(listOf(localDualEntity.filePath, localOnlyEntity.filePath, extDualPath)),
            )
        }

        // Mount full Compose app & verify "全部 / 仅本机 / 仅外置" chips + "已双端备份" badge
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilExists(
            composeRule = composeRule,
            matcher = hasTestTag("source_scope_all"),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        composeRule.onNodeWithTag("source_scope_local", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("source_scope_external", useUnmergedTree = true).assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(
            composeRule = composeRule,
            matcher = hasTestTag("source_scope_local"),
            useUnmergedTree = true,
        ).performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue(
            composeRule.onAllNodesWithText("from_patch.jpg")
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        ComposeE2eUtils.waitUntilExists(
            composeRule = composeRule,
            matcher = hasTestTag("source_scope_external"),
            useUnmergedTree = true,
        ).performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue(
            composeRule.onAllNodesWithText("phone_only.jpg")
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        ComposeE2eUtils.waitUntilExists(
            composeRule = composeRule,
            matcher = hasTestTag("source_scope_all"),
            useUnmergedTree = true,
        ).performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        // Verify "已双端备份" badge renders on dual-backed-up MediaGridCell(s) in TimelineScreen
        ComposeE2eUtils.waitUntilCondition(
            composeRule = composeRule,
            description = "dual backup badge rendered",
        ) {
            composeRule.onAllNodesWithText("已双端备份", useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty()
        }

        // Scoped sharded streaming export + non-destructive merge + Cold Archive migration
        runBlocking {
            h.context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
            val exportOut = ByteArrayOutputStream()
            val exportRes = PortableArchiveExporter(h.database, isLite = !h.isFullEdition).exportStreaming(
                outputStream = exportOut,
                scope = PortableArchiveExporter.ExportScope.Directories(setOf(localDir.absolutePath)),
                includeOriginals = true,
                maxShardBytes = 250L,
            )
            assertTrue(exportRes.success)
            assertEquals(2, exportRes.mediaCount)
            assertEquals(0, h.context.cacheDir.listFiles()?.size ?: 0)

            val targetDb = Room.inMemoryDatabaseBuilder(h.context, AppDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            try {
                val preExisting = MediaEntity(
                    filePath = "/storage/emulated/0/Existing/pre.jpg",
                    fileName = "pre.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1L,
                    modifiedAtMs = 1L,
                    parentPath = "/storage/emulated/0/Existing",
                    fileSize = 10L,
                )
                targetDb.mediaDao().insertAll(listOf(preExisting))
                val mergeRes = PortableArchiveImporter(targetDb, isLite = !h.isFullEdition).mergeFromStream(
                    inputStream = ByteArrayInputStream(exportOut.toByteArray()),
                    rootMapping = mapOf(localDir.absolutePath to "/storage/emulated/0/Restored"),
                )
                assertTrue(mergeRes.success)
                assertNotNull(targetDb.mediaDao().getByFilePathLight(preExisting.filePath))
                assertNotNull(targetDb.mediaDao().getByFilePathLight("/storage/emulated/0/Restored/shared_trip.jpg"))
            } finally {
                targetDb.close()
            }

            // Cold Archive migration (proceeds even with active PC scan.lease.json!)
            PortableLibraryFixtures.writeScanLease(t7Backend, ownerName = "ActivePC")
            val coldResult = h.albumRepository.coldArchiveToVolume(
                localPaths = listOf(localOnlyFile.absolutePath),
                targetLibraryId = libId,
                targetSubdir = "ColdArchive",
                cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
            )
            assertTrue("Cold archive failed: ${coldResult.errorMessage}", coldResult.success)
            assertEquals(1, coldResult.migratedCount)
            val migratedExtPath = coldResult.migratedExtPaths.single()
            assertTrue(migratedExtPath.startsWith("ext://$libId/ColdArchive/"))
            assertFalse("Local file should be cleaned up", localOnlyFile.exists())
            assertNull("Local Room row should be purged", h.database.mediaDao().getByFilePathLight(localOnlyFile.absolutePath))
            assertNotNull("Migrated ext:// Room row must exist", h.database.mediaDao().getByFilePathLight(migratedExtPath))
            assertNotNull("Migrated file must exist on backend", t7Backend.getBytes("ColdArchive/${localOnlyFile.name}"))
            assertNotNull("Cold archive must emit patch zip", coldResult.patchRelPath?.let { t7Backend.getBytes(it) })
            assertTrue(fixture.mediaKeysByRelPath.containsKey(extDualRel))
        }
    }

    @Test
    fun liteFlavorIsolation_portableSyncAndUi_completelyDisableAiFacesOcrAndLanUpgrade() {
        val libId = "t7-flavor-check"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val photoRel = "Trips/secret_beach.jpg"
        val videoRel = "Trips/secret_clip.mp4"
        val extPhotoPath = MediaLocator.toExternalPath(libId, photoRel)
        val extVideoPath = MediaLocator.toExternalPath(libId, videoRel)
        val spaceId = "sem:siglip2_test:v1"

        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            alias = "Flavor T7",
            snapshotVersion = "v_flavor_1",
            media = listOf(
                PortableLibraryFixtures.MediaSeed(
                    relPath = photoRel,
                    capturedAtMs = 5_000L,
                    ocrText = "CONFIDENTIAL_OCR_999",
                    aiLabels = listOf("secret_ai_label", "sunset"),
                    sceneType = "beach",
                    mediaDomain = "photo",
                    qualityScore = 0.92f,
                    faceClusterId = "c-secret",
                ),
                PortableLibraryFixtures.MediaSeed(
                    relPath = videoRel,
                    mediaType = "VIDEO",
                    capturedAtMs = 4_000L,
                    durationMs = 30_000L,
                ),
            ),
            faces = listOf(
                PortableLibraryFixtures.FaceSeed(
                    mediaRelPath = photoRel,
                    clusterId = "c-secret",
                    clusterUuid = "clu-secret",
                    personName = "SecretPerson",
                    identityTags = listOf("家人"),
                ),
            ),
            embeddings = listOf(
                PortableLibraryFixtures.EmbeddingSeed(
                    mediaRelPath = photoRel,
                    spaceId = spaceId,
                    vector = floatArrayOf(1f, 0f, 0f, 0f),
                ),
            ),
            videoSegments = listOf(
                PortableLibraryFixtures.VideoSegmentSeed(
                    mediaRelPath = videoRel,
                    spaceId = spaceId,
                    segmentIndex = 0,
                    startMs = 5_000L,
                    endMs = 10_000L,
                    vector = floatArrayOf(1f, 0f, 0f, 0f),
                ),
            ),
            featureStore = listOf(
                PortableLibraryFixtures.FeatureStoreSeed(
                    mediaRelPath = videoRel,
                    dataJson = JSONArray().put(
                        JSONObject().apply {
                            put("timestampMs", 5_000L)
                            put("kind", "vlm")
                            put("label", "SecretMarker")
                        },
                    ).toString(),
                ),
            ),
        )

        val h = createHarness()
        val (syncedPhoto, markers, lanSupport) = runBlocking {
            val safCand = PortableLibraryProbe.ProbeCandidate.Saf(
                treeUri = "content://com.android.externalstorage.documents/tree/T7%3AFlavor",
                displayName = "Flavor T7",
            )
            h.albumRepository.claimOrMergePortableCandidate(
                candidate = safCand,
                backend = backend,
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "Flavor T7"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)

            val photo = h.database.mediaDao().getByFilePathLight(extPhotoPath)!!
            val loadedMarkers = EditionUiContribution.loadVideoMarkers(h.albumViewModel, extVideoPath)
            val support = EditionConfiguration.createMediaUpgradeSupport(
                appContext = h.context,
                database = h.database,
                textCompanionLookup = h.textCompanionLookup,
            )
            Triple(photo, loadedMarkers, support)
        }

        if (!h.isFullEdition) {
            // Lite flavor: zero faces, zero embeddings, zero OCR, zero aiLabels, zero video markers, zero LAN upgrade
            assertFalse(h.editionFeatures.showPeopleAlbums)
            assertFalse(h.editionFeatures.enableSemanticSearch)
            assertFalse(h.editionFeatures.showPluginManager)
            assertNull(syncedPhoto.ocrText)
            assertNull(syncedPhoto.aiLabels)
            assertNull(syncedPhoto.sceneType)
            assertNull(syncedPhoto.mediaDomain)
            assertNull(syncedPhoto.faceClusterId)
            assertEquals(0f, syncedPhoto.qualityScore, 0.0001f)
            runBlocking {
                assertEquals(0, h.database.faceDao().getCount())
                assertEquals(0, h.database.embeddingDao().getCount())
                assertEquals(0, h.database.videoSegmentEmbeddingDao().getByFilePathInSpace(extVideoPath, spaceId).size)
                assertTrue(h.database.featureStoreDao().getAll().isEmpty())
                assertTrue(h.database.faceClusterTagDao().getActiveForCluster("clu-secret").isEmpty())
                assertTrue(
                    h.database.mediaDao().searchTopPathsByFts(
                        FtsQueryBuilder.build("CONFIDENTIAL_OCR_999", KeywordSearchProfile.LITE),
                        10,
                    ).isEmpty(),
                )
                assertTrue(
                    h.database.mediaDao().searchTopPathsByFts(
                        FtsQueryBuilder.build("secret_ai_label", KeywordSearchProfile.LITE),
                        10,
                    ).isEmpty(),
                )
                assertTrue(
                    h.database.mediaDao().searchTopPathsByFts(
                        FtsQueryBuilder.build("SecretPerson", KeywordSearchProfile.LITE),
                        10,
                    ).isEmpty(),
                )
            }
            assertTrue(markers.isEmpty())
            assertNull(lanSupport)

            // UI isolation: no People quick access & no LAN upgrade section in Settings
            h.mountPhoneApp(composeRule)
            assertTrue(
                composeRule.onAllNodesWithText("人物")
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
            composeRule.onNodeWithText("设置").performClick()
            ComposeE2eUtils.pumpAndSettle(composeRule)
            assertTrue(
                composeRule.onAllNodesWithText("局域网电脑全量 AI 升级", substring = true)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
        } else {
            // Full flavor: symmetric sanity check that the exact same fixture populated AI & markers
            assertTrue(h.editionFeatures.showPeopleAlbums)
            assertEquals("CONFIDENTIAL_OCR_999", syncedPhoto.ocrText)
            assertEquals("secret_ai_label,sunset", syncedPhoto.aiLabels)
            runBlocking {
                assertEquals(1, h.database.faceDao().getCount())
                assertEquals(1, h.database.embeddingDao().getCount())
            }
            assertEquals(1, markers.size)
            assertNotNull(lanSupport)
        }
    }
}
