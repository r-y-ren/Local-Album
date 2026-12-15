package com.renyxin.localalbum.e2e.requirements

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.AnalysisPlanType
import com.renyxin.localalbum.core.pipeline.StageInclusionPolicy
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.NoOpTextCompanionLookup
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.portable.ColdArchiveMigrator
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLeaseStatus
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.portable.StorageBackendFactory
import com.renyxin.localalbum.core.portable.TcpProbe
import com.renyxin.localalbum.core.portable.VolumeMountMonitor
import com.renyxin.localalbum.core.portable.VolumeSyncOutcome
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.data.backup.PortableArchiveExporter
import com.renyxin.localalbum.data.backup.PortableArchiveImporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.repo.AlbumSyncState
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.data.repo.MediaSourceScope
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.edition.EditionFeatures
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.components.AlbumSyncStatusBanner
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

/**
 * Tier 1 Category-Partition Requirement Suite (Shared Dual-Flavor):
 * F16 (5), F17-shared (4), F18 (5), F19 (5), F23-shared (3), F24 (5) = 27 tests.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier1SyncAndCoexistenceRequirementsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private val harnesses = mutableListOf<SimulatedUserAppHarness>()
    private val scopes = mutableListOf<CoroutineScope>()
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
        scopes.asReversed().forEach { runCatching { it.cancel() } }
        scopes.clear()
        harnesses.asReversed().forEach { runCatching { it.close() } }
        harnesses.clear()
    }

    // =========================================================================
    // F16: VolumeMountMonitor & ExternalVolumePreferencesStore (5 Tier 1 tests)
    // =========================================================================

    @Test
    fun f16_tier1_usbAttachSignalClaimsAndMountsSafVolume() = runBlocking {
        val libId = "usb-f16"
        val usbBackend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(
            backend = usbBackend,
            media = listOf(PortableLibraryFixtures.MediaSeed("DCIM/usb_pic.jpg")),
        )
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                volumeMountMonitorDebounceMs = 20L,
                safAvailabilityChecker = { vol -> vol.libraryId == libId },
                volumeBackendFactory = StorageBackendFactory { vol, ch ->
                    if (vol.libraryId == libId && ch == StorageChannel.SAF) usbBackend else null
                },
            ),
        )
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = usbBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/usb-f16"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "USB-F16"),
        )
        h.database.libraryVolumeDao().setOnlineState(libId, false)
        h.storageBackendRegistry.unregister(libId)

        h.volumeMountMonitor.onUsbAttached().join()
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && h.database.libraryVolumeDao().getById(libId)?.isOnline != true) {
            delay(20L)
        }
        assertTrue(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        assertNotNull(h.database.mediaDao().getByFilePathLight(MediaLocator.toExternalPath(libId, "DCIM/usb_pic.jpg")))
    }

    @Test
    fun f16_tier1_wifiAvailableTcp445ProbeMountsSmbVolume() = runBlocking {
        val libId = "smb-f16"
        val smbBackend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.populateLibrary(
            backend = smbBackend,
            media = listOf(PortableLibraryFixtures.MediaSeed("Photos/nas_pic.jpg")),
        )
        val probedPorts = mutableListOf<Pair<String, Int>>()
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                volumeMountMonitorDebounceMs = 20L,
                tcpProbe = TcpProbe { host, port, _ ->
                    probedPorts += host to port
                    host == "192.168.10.20" && port == 445
                },
                volumeBackendFactory = StorageBackendFactory { vol, ch ->
                    if (vol.libraryId == libId && ch == StorageChannel.SMB) smbBackend else null
                },
            ),
        )
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = smbBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb(host = "192.168.10.20", port = 445, share = "media"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "NAS-F16"),
        )
        h.database.libraryVolumeDao().setOnlineState(libId, false)
        h.storageBackendRegistry.unregister(libId)

        h.volumeMountMonitor.onWifiAvailable().join()
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && h.database.libraryVolumeDao().getById(libId)?.isOnline != true) {
            delay(20L)
        }
        assertTrue(probedPorts.contains("192.168.10.20" to 445))
        assertTrue(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
    }

    @Test
    fun f16_tier1_processLifecycleOnStartReProbesAfterCooldown() = runBlocking {
        val libId = "fg-f16"
        val h = createHarness()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        var nowMs = 100_000L
        val probeCalls = AtomicInteger(0)
        val backend = FakeStorageBackend(libId, StorageChannel.LOCAL, writable = true)
        PortableLibraryFixtures.populateLibrary(backend, media = listOf(PortableLibraryFixtures.MediaSeed("a.jpg")))
        val rootDir = tempFolder.newFolder("fg_f16_dir")
        val localBackend = LocalStorageBackend(libId, rootDir)
        localBackend.writeAtomic(".localalbum/library.json") { it.write("""{"libraryId":"$libId","alias":"FG"}""".toByteArray()) }

        h.portableLibraryProbe.claimOrMergeVolume(
            backend = localBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Local(rootDir.absolutePath),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "FG"),
        )
        h.database.libraryVolumeDao().setOnlineState(libId, false)

        val monitor = VolumeMountMonitor(
            context = h.context,
            database = h.database,
            prefsStore = h.externalVolumePreferencesStore,
            storageBackendRegistry = h.storageBackendRegistry,
            monitorScope = scope,
            backendFactory = { _, _ ->
                probeCalls.incrementAndGet()
                backend
            },
            clockMs = { nowMs },
            debounceMs = 15L,
            foregroundCooldownMs = 30_000L,
        )
        try {
            h.storageBackendRegistry.unregister(libId)
            monitor.onStart(ProcessLifecycleOwner.get())
            val deadline1 = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline1 && probeCalls.get() < 1) delay(15L)
            assertEquals(1, probeCalls.get())

            // Advance past 30s cooldown -> second ON_START probes again
            h.storageBackendRegistry.unregister(libId)
            nowMs += 31_000L
            monitor.onStart(ProcessLifecycleOwner.get())
            val deadline2 = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline2 && probeCalls.get() < 2) delay(15L)
            assertEquals(2, probeCalls.get())
        } finally {
            monitor.close()
        }
    }

    @Test
    fun f16_tier1_unchangedSnapshotFastReconnectsAndRestoresOnlineState() = runBlocking {
        val libId = "fast-f16"
        val backend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            snapshotVersion = "v_fast_001",
            media = listOf(PortableLibraryFixtures.MediaSeed("DCIM/fast.jpg")),
        )
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                tcpProbe = TcpProbe { _, _, _ -> true },
                volumeBackendFactory = StorageBackendFactory { vol, ch ->
                    if (vol.libraryId == libId && ch == StorageChannel.SMB) backend else null
                },
            ),
        )
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.5", share = "p"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "Fast"),
        )
        assertEquals(VolumeSyncOutcome.Synced, h.portableSnapshotSyncEngine.mountAndSync(vol, backend))

        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SMB)
        assertFalse(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        assertFalse(h.database.mediaDao().getByFilePathLight(MediaLocator.toExternalPath(libId, "DCIM/fast.jpg"))!!.isOnline)

        val updatedVol = h.database.libraryVolumeDao().getById(libId)!!
        assertEquals(
            VolumeSyncOutcome.FastReconnected,
            h.portableSnapshotSyncEngine.mountAndSync(updatedVol, backend),
        )
        assertTrue(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        assertTrue(h.database.mediaDao().getByFilePathLight(MediaLocator.toExternalPath(libId, "DCIM/fast.jpg"))!!.isOnline)
    }

    @Test
    fun f16_tier1_removeVolumeCompletelyClearsDbSecretsAndCachesPreservingDiskFiles() = runBlocking {
        val h = createHarness()
        val diskRoot = tempFolder.newFolder("remove_preserve_disk")
        val diskPhoto = File(diskRoot, "keep_on_disk.jpg").apply { writeBytes(PortableLibraryFixtures.minimalPngBytes()) }
        val libId = "remove-f16"
        val localBackend = LocalStorageBackend(libId, diskRoot)
        localBackend.writeAtomic(".localalbum/library.json") { it.write("""{"libraryId":"$libId","alias":"RemoveMe"}""".toByteArray()) }

        val credKey = "smb_cred_remove_f16"
        h.smbCredentialStore.putSecret(credKey, "secret123".toCharArray())
        h.portableLibraryProbe.claimOrMergeVolume(
            backend = localBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Local(diskRoot.absolutePath),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "RemoveMe"),
        )
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = localBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.15", share = "media"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "RemoveMe"),
            smbCredentialKey = credKey,
        )
        val extPath = MediaLocator.toExternalPath(libId, "keep_on_disk.jpg")
        h.externalShareCache.getOrFetch(extPath)
        assertEquals(1, h.externalShareCache.cachedFileCount())
        assertNotNull(h.database.mediaDao().getByFilePathLight(extPath))

        h.albumRepository.removeVolumeCompletely(vol.libraryId)

        assertNull(h.database.libraryVolumeDao().getById(libId))
        assertNull(h.database.mediaDao().getByFilePathLight(extPath))
        assertFalse(h.smbCredentialStore.hasSecret(credKey))
        assertEquals(0, h.externalShareCache.cachedFileCount())
        assertTrue("Physical file on external disk must NEVER be deleted", diskPhoto.exists())
    }

    // =========================================================================
    // F17-shared: PortableLibraryProbe, USB+SMB Merge, Status Banner (4 tests)
    // =========================================================================

    @Test
    fun f17_tier1_probeDetectsExistingIndexedLibraryWithActiveLease() = runBlocking {
        val h = createHarness()
        val backend = FakeStorageBackend("probe-exist", StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(backend, alias = "Studio T7")
        PortableLibraryFixtures.writeScanLease(backend, ownerName = "Workstation-X", processedCount = 4, totalCount = 10)

        val res = h.portableLibraryProbe.probe(
            backend,
            PortableLibraryProbe.ProbeCandidate.Saf("content://tree/studio"),
        )
        assertTrue(res is PortableLibraryProbe.ProbeResult.ExistingLibrary)
        val existing = res as PortableLibraryProbe.ProbeResult.ExistingLibrary
        assertEquals("probe-exist", existing.metadata.libraryId)
        assertEquals("Studio T7", existing.metadata.alias)
        assertTrue(existing.hasActiveLease)
        assertEquals("Workstation-X", existing.lease?.ownerName)
    }

    @Test
    fun f17_tier1_probeDetectsUnindexedDirectoryAsPendingPcIndex() = runBlocking {
        val h = createHarness()
        val backend = FakeStorageBackend("probe-unidx", StorageChannel.SAF, writable = true).apply {
            putBytes("DCIM/raw.jpg", PortableLibraryFixtures.minimalPngBytes())
        }
        val res = h.portableLibraryProbe.probe(
            backend,
            PortableLibraryProbe.ProbeCandidate.Saf("content://tree/unindexed"),
        )
        assertTrue(res is PortableLibraryProbe.ProbeResult.UnindexedDirectory)
        assertEquals("待电脑识别", (res as PortableLibraryProbe.ProbeResult.UnindexedDirectory).statusLabel)
        assertFalse(backend.exists(PortableLibraryProbe.LIBRARY_JSON_REL))
    }

    @Test
    fun f17_tier1_usbSafAndSmbSharingLibraryIdMergeWithoutClobberingChannelState() = runBlocking {
        val h = createHarness()
        val libId = "dual-channel-f17"
        val safBackend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(safBackend, alias = "DualT7")
        val smbBackend = FakeStorageBackend(libId, StorageChannel.SMB, writable = false)
        PortableLibraryFixtures.writeLibraryJson(smbBackend, libraryId = libId, alias = "DualT7")

        h.portableLibraryProbe.claimOrMergeVolume(
            backend = safBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/dual-saf"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "DualT7"),
        )
        val merged = h.portableLibraryProbe.claimOrMergeVolume(
            backend = smbBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.77", share = "nas", subdir = "lib"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "DualT7"),
            smbCredentialKey = "cred-dual",
        )
        assertEquals(1, h.database.libraryVolumeDao().getAll().size)
        assertEquals("content://tree/dual-saf", merged.safTreeUri)
        assertFalse(merged.safReadOnly)
        assertEquals("192.168.1.77", merged.smbHost)
        assertTrue(merged.smbReadOnly)
        assertEquals(StorageChannel.SAF, h.storageBackendRegistry.activeChannel(libId))
    }

    @Test
    fun f17_tier1_albumSyncStatusBannerRendersActiveLeaseProgress() {
        composeRule.setContent {
            LocalAlbumTheme {
                AlbumSyncStatusBanner(
                    state = AlbumSyncState.UpToDate(1_000L),
                    onRetry = {},
                    activeLeases = listOf(
                        PortableLeaseStatus(
                            libraryId = "t7-banner",
                            alias = "T7 Studio",
                            ownerName = "Workstation-PC",
                            currentStage = "semantic",
                            processedCount = 3,
                            totalCount = 10,
                            progress = 0.3f,
                            leaseExpiresAtMs = System.currentTimeMillis() + 60_000L,
                        ),
                    ),
                )
            }
        }
        composeRule.onNodeWithTag("portable_lease_banner_t7-banner").assertIsDisplayed()
        composeRule.onNodeWithText("Workstation-PC 正在重建索引 (3/10)").assertIsDisplayed()
        composeRule.onNodeWithText("当前仍可流畅浏览").assertIsDisplayed()
    }

    // =========================================================================
    // F18: PortableDeltaCodec (18 ops) & PortableSnapshotSyncEngine (5 tests)
    // =========================================================================

    @Test
    fun f18_tier1_portableDeltaCodecRoundTripsAll18SupportedOpTypes() {
        assertEquals(18, PortableDeltaCodec.SUPPORTED_OP_TYPES.size)
        val ops = listOf(
            PortableDeltaCodec.favoriteOp("op-1", "devA", 1L, "ext://lib/a.jpg", "mk1", true),
            PortableDeltaCodec.trashOp("op-2", "devA", 2L, "ext://lib/a.jpg", "mk1", true, 2L),
            PortableDeltaCodec.purgeOp("op-3", "devA", 3L, "ext://lib/a.jpg", "mk1", 3L),
            PortableDeltaCodec.albumUpsertOp("op-4", "devA", 4L, "alb-1", "Trips"),
            PortableDeltaCodec.albumMoveOp("op-5", "devA", 5L, "alb-1", "alb-root"),
            PortableDeltaCodec.albumDeleteOp("op-6", "devA", 6L, "alb-1"),
            PortableDeltaCodec.albumMemberAddOp("op-7", "devA", 7L, "alb-1", "ext://lib/a.jpg", "mk1"),
            PortableDeltaCodec.albumMemberRemoveOp("op-8", "devA", 8L, "alb-1", "ext://lib/a.jpg", "mk1"),
            PortableDeltaCodec.tagUpsertOp("op-9", "devA", 9L, "tag-1", "Nature"),
            PortableDeltaCodec.tagDeleteOp("op-10", "devA", 10L, "tag-1"),
            PortableDeltaCodec.tagRefAddOp("op-11", "devA", 11L, "tag-1", "ext://lib/a.jpg", "mk1"),
            PortableDeltaCodec.tagRefRemoveOp("op-12", "devA", 12L, "tag-1", "ext://lib/a.jpg", "mk1"),
            PortableDeltaCodec.personNameSetOp("op-13", "devA", 13L, "clu-1", "Alice"),
            PortableDeltaCodec.personTagAddOp("op-14", "devA", 14L, "clu-1", "家人"),
            PortableDeltaCodec.personTagRemoveOp("op-15", "devA", 15L, "clu-1", "家人"),
            PortableDeltaCodec.personHideOp("op-16", "devA", 16L, "clu-1", true),
            PortableDeltaCodec.faceMergeOp("op-17", "devA", 17L, "clu-2", "clu-1"),
            PortableDeltaCodec.faceRemoveOrReassignOp("op-18", "devA", 18L, "fk1", "REMOVE"),
        )
        val ndjson = ops.joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" }
        val parsed = PortableDeltaCodec.parseNdjson(ndjson)
        assertEquals(18, parsed.size)
        assertEquals(PortableDeltaCodec.SUPPORTED_OP_TYPES, parsed.map { it.opType }.toSet())
        assertEquals(ops.map { it.opId }, parsed.map { it.opId })
    }

    @Test
    fun f18_tier1_mountAndSyncReplaysSnapshotPatchesAndDeltasIntoRoom() = runBlocking {
        val h = createHarness()
        val libId = "sync-f18"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val snapRel = "Trips/snap.jpg"
        val patchRel = "Trips/patch.jpg"
        val patchExt = MediaLocator.toExternalPath(libId, patchRel)
        val patchBytes = "patch-data".toByteArray()
        val patchMk = MediaLocator.computeMediaKey(
            libId,
            patchRel,
            patchBytes.size.toLong(),
            MediaLocator.computeFingerprintHead(patchBytes),
        )
        backend.putBytes(patchRel, patchBytes)

        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(snapRel, isFavorite = false)),
        )
        PortableLibraryFixtures.writePatchZip(
            backend = backend,
            patchFilename = "p_001.zip",
            tables = mapOf(
                "media" to listOf(
                    JSONObject().apply {
                        put("filePath", patchExt)
                        put("relativePath", patchRel)
                        put("mediaKey", patchMk)
                        put("fileSize", patchBytes.size.toLong())
                        put("fingerprintHead", MediaLocator.computeFingerprintHead(patchBytes))
                        put("capturedAtMs", 2_000L)
                        put("modifiedAtMs", 2_000L)
                        put("syncTier", "PC_HIGH")
                    },
                ),
            ),
        )
        PortableLibraryFixtures.writeDeviceDeltas(
            backend = backend,
            deviceId = "pc-1",
            ops = listOf(PortableDeltaCodec.favoriteOp("op-fav-patch", "pc-1", 500L, patchExt, patchMk, true)),
        )

        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/sync-f18"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "SyncF18"),
        )
        assertEquals(VolumeSyncOutcome.Synced, h.portableSnapshotSyncEngine.mountAndSync(vol, backend))
        assertNotNull(h.database.mediaDao().getByFilePathLight(MediaLocator.toExternalPath(libId, snapRel)))
        assertTrue(h.database.mediaDao().getByFilePathLight(patchExt)!!.isFavorite)
    }

    @Test
    fun f18_tier1_onlineEditAppendsDeviceDeltaNdjsonAndUpdatesCursor() = runBlocking {
        val h = createHarness()
        val libId = "online-edit-f18"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "DCIM/online.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(rel, isFavorite = false)),
        )
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/online-f18"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "OnlineF18"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        h.albumRepository.toggleFavorite(extPath)
        val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
        val deltaText = backend.getText("${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson").orEmpty()
        val ops = PortableDeltaCodec.parseNdjson(deltaText)
        assertTrue(ops.any { it.opType == PortableDeltaCodec.OP_FAVORITE && it.payloadObject().optBoolean("isFavorite") })

        // Append a peer delta so deltasDigest changes and mountAndSync advances sync_device_cursors
        val peerDeviceId = "pc-peer-f18"
        val peerDelta = PortableDeltaCodec.DeltaOp(
            opId = "peer-op-f18",
            deviceId = peerDeviceId,
            timestampMs = System.currentTimeMillis() + 5_000L,
            opType = PortableDeltaCodec.OP_TAG_UPSERT,
            payloadJson = org.json.JSONObject()
                .put("tagUuid", "tag-peer-f18")
                .put("name", "PeerSynced")
                .toString(),
        )
        backend.appendLine(
            "${VolumeMountMonitor.DELTAS_DIR_REL}/$peerDeviceId.ndjson",
            PortableDeltaCodec.encodeOp(peerDelta),
        )
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
        val cursor = h.database.syncDeviceCursorDao().get(libId, deviceId)
        assertNotNull(cursor)
        assertTrue(cursor!!.lastByteOffset > 0L)
        val peerCursor = h.database.syncDeviceCursorDao().get(libId, peerDeviceId)
        assertNotNull(peerCursor)
        assertTrue(peerCursor!!.lastByteOffset > 0L)
    }

    @Test
    fun f18_tier1_offlineEditQueuesPendingDeltaAndFlushesBeforeRemotePull() = runBlocking {
        val h = createHarness()
        val libId = "offline-edit-f18"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "DCIM/offline.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        val fixture = PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(rel, isFavorite = false)),
        )
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/offline-f18"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "OfflineF18"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        // Disconnect volume then perform offline edit
        h.volumeMountMonitor.disconnectNow(libId, StorageChannel.SAF)
        assertFalse(h.database.libraryVolumeDao().getById(libId)!!.isOnline)
        h.albumRepository.toggleFavorite(extPath)
        assertEquals(1, h.database.pendingPortableDeltaDao().countForLibrary(libId))

        // Reconnect writable backend -> flushes pending_portable_deltas to deltas/<deviceId>.ndjson
        h.storageBackendRegistry.register(backend)
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(0, h.database.pendingPortableDeltaDao().countForLibrary(libId))
        val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
        val flushedOps = PortableDeltaCodec.parseNdjson(
            backend.getText("${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson").orEmpty(),
        )
        assertTrue(flushedOps.any { it.opType == PortableDeltaCodec.OP_FAVORITE && it.payloadObject().optString("mediaKey") == fixture.mediaKeysByRelPath[rel] })
    }

    @Test
    fun f18_tier1_writablePurgeExternalTrashDeletesFileThumbsAndEmitsPurgeDelta() = runBlocking {
        val h = createHarness()
        val libId = "purge-f18"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "Trips/trash_me.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        val fixture = PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(rel, isTrashed = true, deletedAtMs = 1_000L)),
        )
        val mk = fixture.mediaKeysByRelPath.getValue(rel)
        val gridThumb = MediaLocator.thumbRelPath("grid", mk)
        val previewThumb = MediaLocator.thumbRelPath("preview", mk)
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/purge-f18"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "PurgeF18"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        val res = h.albumRepository.permanentlyDelete(listOf(extPath))
        assertEquals(1, res.completed)
        assertFalse(backend.exists(rel))
        assertFalse(backend.exists(gridThumb))
        assertFalse(backend.exists(previewThumb))
        assertNull(h.database.mediaDao().getByFilePathLight(extPath))
        val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
        val ops = PortableDeltaCodec.parseNdjson(backend.getText("${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson").orEmpty())
        assertTrue(ops.any { it.opType == PortableDeltaCodec.OP_PURGE })
    }

    // =========================================================================
    // F19: Dual-End Coexistence, Export/Merge & Cold Archive (5 Tier 1 tests)
    // =========================================================================

    @Test
    fun f19_tier1_mediaSearchQuerySourceScopeFiltersAllLocalAndExternal() = runBlocking {
        val h = createHarness()
        val localItem = h.seeder.seedPhoto("DCIM/scope local.jpg")
        h.database.mediaDao().syncFtsRowsFromMainTable(listOf(localItem.filePath))
        val libId = "scope-f19"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val extRel = "Trips/scope ext.jpg"
        val extPath = MediaLocator.toExternalPath(libId, extRel)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(extRel)),
        )
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/scope-f19"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "ScopeF19"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        suspend fun loadPaths(scope: MediaSourceScope): List<String> {
            val ps = h.albumRepository.createSearchPagingSource(MediaSearchQuery(text = "scope", sourceScope = scope))!!
            val page = ps.load(PagingSource.LoadParams.Refresh(null, 50, false)) as PagingSource.LoadResult.Page
            return page.data.map { it.filePath }
        }

        assertEquals(setOf(localItem.filePath, extPath), loadPaths(MediaSourceScope.ALL).toSet())
        assertEquals(listOf(localItem.filePath), loadPaths(MediaSourceScope.LOCAL_ONLY))
        assertEquals(listOf(extPath), loadPaths(MediaSourceScope.EXTERNAL_ONLY))
    }

    @Test
    fun f19_tier1_findDualBackedUpPathsMatchesByFileSizeAndFingerprintHead() = runBlocking {
        val h = createHarness()
        val sharedBytes = "dual-backup-payload-2026".toByteArray(StandardCharsets.UTF_8)
        val localDir = File(h.mediaFactory.tempRoot, "dual_dir").apply { mkdirs() }
        val localDual = File(localDir, "dual.jpg").apply { writeBytes(sharedBytes) }
        val localUnique = File(localDir, "unique.jpg").apply { writeBytes("unique-bytes".toByteArray()) }

        val localDualEntity = MediaEntity(
            filePath = localDual.absolutePath,
            fileName = localDual.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 2_000L,
            modifiedAtMs = 2_000L,
            parentPath = localDir.absolutePath,
            fileSize = sharedBytes.size.toLong(),
            fingerprintHead = MediaLocator.computeFingerprintHead(sharedBytes),
        )
        val localUniqueEntity = MediaEntity(
            filePath = localUnique.absolutePath,
            fileName = localUnique.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 1_000L,
            modifiedAtMs = 1_000L,
            parentPath = localDir.absolutePath,
            fileSize = localUnique.length(),
            fingerprintHead = MediaLocator.computeFingerprintHead(localUnique.readBytes()),
        )
        h.database.mediaDao().insertAll(listOf(localDualEntity, localUniqueEntity))

        val libId = "dual-f19"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val extDualRel = "Backup/dual.jpg"
        val extDualPath = MediaLocator.toExternalPath(libId, extDualRel)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed(extDualRel, bytes = sharedBytes)),
        )
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/dual-f19"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "DualF19"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        val matched = h.albumRepository.findDualBackedUpPaths(
            listOf(localDualEntity.filePath, localUniqueEntity.filePath, extDualPath),
        )
        assertEquals(setOf(localDualEntity.filePath, extDualPath), matched)
    }

    @Test
    fun f19_tier1_portableArchiveExporterStreamsPortableZipWithoutCacheStaging() = runBlocking {
        val h = createHarness()
        val item = h.seeder.seedPhoto("DCIM/export_portable.jpg")
        h.context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }

        val out = ByteArrayOutputStream()
        val res = PortableArchiveExporter(h.database, isLite = !h.isFullEdition).exportStreaming(
            outputStream = out,
            scope = PortableArchiveExporter.ExportScope.All,
            includeOriginals = false,
        )
        assertTrue(res.success)
        assertEquals(1, res.mediaCount)
        assertEquals(0, h.context.cacheDir.listFiles()?.size ?: 0)

        val entryNames = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryNames += entry.name
                zis.closeEntry()
            }
        }
        assertTrue(".localalbum/library.json" in entryNames)
        assertTrue(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL in entryNames)
        assertTrue(entryNames.any { it.contains("media_") && it.endsWith(".ndjson") })
        assertNotNull(item.filePath)
    }

    @Test
    fun f19_tier1_portableArchiveImporterMergesNonDestructivelyWithRootMapping() = runBlocking {
        val sourceDb = createRoomDb()
        val targetDb = createRoomDb()
        val oldDir = "/storage/emulated/0/OldPhone"
        val newDir = "/storage/emulated/0/NewPhone"

        sourceDb.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = "$oldDir/trip.jpg",
                    fileName = "trip.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 5_000L,
                    modifiedAtMs = 5_000L,
                    parentPath = oldDir,
                    fileSize = 2048L,
                ),
            ),
        )
        targetDb.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = "/storage/emulated/0/Existing/stay.jpg",
                    fileName = "stay.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    parentPath = "/storage/emulated/0/Existing",
                    fileSize = 1024L,
                ),
            ),
        )

        val out = ByteArrayOutputStream()
        assertTrue(PortableArchiveExporter(sourceDb, isLite = false).exportStreaming(out).success)
        val mergeRes = PortableArchiveImporter(targetDb, isLite = false).mergeFromStream(
            inputStream = ByteArrayInputStream(out.toByteArray()),
            rootMapping = mapOf(oldDir to newDir),
        )
        assertTrue(mergeRes.success)
        assertNotNull(targetDb.mediaDao().getByFilePathLight("/storage/emulated/0/Existing/stay.jpg"))
        assertNotNull(targetDb.mediaDao().getByFilePathLight("$newDir/trip.jpg"))
    }

    @Test
    fun f19_tier1_coldArchiveMigratorCopiesVerifiesSha256EmitsPatchDeltasAndPurgesLocal() = runBlocking {
        val h = createHarness()
        val libId = "cold-f19"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(backend)
        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/cold-f19"),
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "ColdF19"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(vol, backend)

        val localDir = File(h.mediaFactory.tempRoot, "cold_src").apply { mkdirs() }
        val localBytes = "cold-archive-real-photo-bytes".toByteArray(StandardCharsets.UTF_8)
        val localFile = File(localDir, "archive_me.jpg").apply { writeBytes(localBytes) }
        h.database.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = localFile.absolutePath,
                    fileName = localFile.name,
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 6_000L,
                    modifiedAtMs = 6_000L,
                    parentPath = localDir.absolutePath,
                    fileSize = localBytes.size.toLong(),
                    fingerprintHead = MediaLocator.computeFingerprintHead(localBytes),
                ),
            ),
        )

        val result = h.albumRepository.coldArchiveToVolume(
            localPaths = listOf(localFile.absolutePath),
            targetLibraryId = libId,
            targetSubdir = "Cold",
            cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
        )
        assertTrue(result.success)
        assertEquals(1, result.migratedCount)
        val extPath = result.migratedExtPaths.single()
        assertArrayEquals(localBytes, backend.getBytes("Cold/archive_me.jpg"))
        assertNotNull(result.patchRelPath?.let { backend.getBytes(it) })
        assertFalse(localFile.exists())
        assertNull(h.database.mediaDao().getByFilePathLight(localFile.absolutePath))
        assertNotNull(h.database.mediaDao().getByFilePathLight(extPath))
    }

    // =========================================================================
    // F23-shared: Python Parity, FakeStorageBackend, & Fixtures (3 Tier 1 tests)
    // =========================================================================

    @Test
    fun f23_tier1_pythonParityGoldenVectorsMatchMediaLocatorByteForByte() {
        val seenKeys = mutableListOf<String>()
        for (v in RequirementsSharedFixtures.PYTHON_PARITY_VECTORS) {
            assertEquals("ext://${v.libraryId}/${v.relPath}", MediaLocator.toExternalPath(v.libraryId, v.relPath))
            val fp = MediaLocator.computeFingerprintHead(v.payload)
            val mk = MediaLocator.computeMediaKey(v.libraryId, v.relPath, v.payload.size.toLong(), fp)
            val fk = MediaLocator.computeFaceKey(mk, v.boxLeft, v.boxTop, v.boxRight, v.boxBottom)
            assertEquals(RequirementsSharedFixtures.independentMediaKey(v.libraryId, v.relPath, v.payload), mk)
            assertEquals(RequirementsSharedFixtures.independentFaceKey(mk, v.boxLeft, v.boxTop, v.boxRight, v.boxBottom), fk)
            assertEquals(RequirementsSharedFixtures.independentThumbRelPath("faces", fk), MediaLocator.thumbRelPath("faces", fk))
            seenKeys += mk
        }
        assertEquals(seenKeys[2], seenKeys[3])
    }

    @Test
    fun f23_tier1_fakeStorageBackendRoundTripsAtomicAppendSeekAndReadOnlyContracts(): Unit = runBlocking {
        val backend = FakeStorageBackend("fake-f23", StorageChannel.SMB, writable = true)
        backend.writeAtomic("dir/item.bin") { it.write(byteArrayOf(10, 20, 30, 40)) }
        backend.appendLine("dir/log.ndjson", """{"k":1}""")
        backend.appendLine("dir/log.ndjson", """{"k":2}""")

        backend.openRandomAccess("dir/item.bin").use { reader ->
            val buf = ByteArray(2)
            assertEquals(2, reader.readAt(1L, buf, 0, 2))
            assertArrayEquals(byteArrayOf(20, 30), buf)
        }
        assertEquals(2, backend.getText("dir/log.ndjson")!!.trim().lines().size)

        backend.writableState = false
        RequirementsSharedFixtures.assertThrows<SecurityException> {
            runBlocking { backend.writeAtomic("dir/ro.txt") { it.write(byteArrayOf(1)) } }
        }
        RequirementsSharedFixtures.assertThrows<SecurityException> {
            runBlocking { backend.deleteFile("dir/item.bin") }
        }
        Unit
    }

    @Test
    fun f23_tier1_portableLibraryFixturesAndV2ModelFixturesBuildMountableValidatedTrees() = runBlocking {
        val h = createHarness()
        val backend = FakeStorageBackend("fix-f23", StorageChannel.SAF, writable = true)
        val built = PortableLibraryFixtures.populateLibrary(
            backend = backend,
            media = listOf(PortableLibraryFixtures.MediaSeed("DCIM/fix.jpg")),
        )
        assertTrue(backend.exists(PortableLibraryProbe.LIBRARY_JSON_REL))
        assertTrue(backend.exists(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL))
        assertEquals(1, built.mediaKeysByRelPath.size)

        val vol = h.portableLibraryProbe.claimOrMergeVolume(
            backend = backend,
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://tree/fix-f23"),
            metadata = PortableLibraryProbe.LibraryMetadata("fix-f23", "FixF23"),
        )
        assertEquals(VolumeSyncOutcome.Synced, h.portableSnapshotSyncEngine.mountAndSync(vol, backend))

        val v2Zip = ModelImportTestFixtures.createValidV2CompanionZip(tempFolder.newFile("f23_v2.zip"))
        val staged = ZipModelSecurityValidator().extractAndValidateZipFile(v2Zip, tempFolder.newFolder("stage_f23_v2"))
        ModelContractAndSmokeValidator(runtimeVerifier = RequirementsSharedFixtures.StaticV2ModelRuntimeVerifier())
            .validateAndSmokeTest(staged.contentDir, staged.manifest)
        assertEquals(2, staged.manifest.schemaVersion)
    }

    // =========================================================================
    // F24: Flavor Isolation, Schema Drift & Release Compliance (5 Tier 1 tests)
    // =========================================================================

    @Test
    fun f24_tier1_editionConfigurationMatchesFlavorSlotAndCapabilityMatrix() {
        val features = EditionConfiguration.features
        val policy = StageInclusionPolicy(features.scanFeaturePolicy)
        if (features.editionId == "full") {
            assertEquals(EditionFeatures.ALL_CAPABILITY_SLOTS, features.registeredCapabilitySlots)
            assertTrue(features.showPeopleAlbums)
            assertTrue(features.enableSemanticSearch)
            assertTrue(features.showPluginManager)
            assertTrue(features.allowFaceClusterMaintenance)
        } else {
            assertEquals("lite", features.editionId)
            assertEquals(EditionFeatures.LITE_CAPABILITY_SLOTS, features.registeredCapabilitySlots)
            assertTrue(policy.includedStageIds(AnalysisPlanType.ENHANCEMENT).isEmpty())
            assertFalse(features.showPeopleAlbums)
            assertFalse(features.enableSemanticSearch)
            assertFalse(features.showPluginManager)
            assertFalse(features.allowFaceClusterMaintenance)
        }
    }

    @Test
    fun f24_tier1_liteTextCompanionLookupVideoMarkersAndUpgradeSupportAreDisabled() = runBlocking {
        val h = createHarness()
        val lookup = EditionConfiguration.createTextCompanionLookup(h.context)
        val upgradeSupport = EditionConfiguration.createMediaUpgradeSupport(h.context, h.database, lookup)
        val markers = EditionUiContribution.loadVideoMarkers(h.albumViewModel, "ext://lib/clip.mp4")

        if (!h.isFullEdition) {
            assertTrue(lookup === NoOpTextCompanionLookup)
            assertNull(lookup.embedQuery("sem:siglip2:v1", "sunset"))
            assertNull(upgradeSupport)
            assertTrue(markers.isEmpty())
        } else {
            assertFalse(lookup === NoOpTextCompanionLookup)
            assertNotNull(upgradeSupport)
        }
    }

    @Test
    fun f24_tier1_architectureGuardsAndSourceSetIsolationRemainClean() {
        val root = RequirementsSharedFixtures.findProjectRoot()
        val mainRoot = File(root, "app/src/main/java")
        val fullRoot = File(root, "app/src/full/java")

        // Full-only files must never reside in main/
        listOf(
            "com/renyxin/localalbum/ui/screens/FacesScreen.kt",
            "com/renyxin/localalbum/core/plugin/modelimport/TextCompanionRegistry.kt",
            "com/renyxin/localalbum/core/lan/LanMediaUpgradeClient.kt",
            "com/renyxin/localalbum/data/worker/LanUpgradeWorker.kt",
        ).forEach { rel ->
            assertFalse("main must not contain full-only $rel", File(mainRoot, rel).exists())
            assertTrue("full must contain $rel", File(fullRoot, rel).isFile)
        }

        // OrtEnvironment.getEnvironment( confined to NativeAiRuntime.kt
        val ortCalls = listOf(mainRoot, fullRoot)
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .filter { f -> f.readText().contains("OrtEnvironment.getEnvironment(") }
            .map { it.relativeTo(root).path.replace('\\', '/') }
        assertEquals(
            listOf("app/src/main/java/com/renyxin/localalbum/core/runtime/NativeAiRuntime.kt"),
            ortCalls,
        )
    }

    @Test
    fun f24_tier1_liteArtifactPurposePolicyMatchesDiskAssetsAndForbiddenClassRoots() {
        val root = RequirementsSharedFixtures.findProjectRoot()
        val policy = RequirementsSharedFixtures.loadLitePurposePolicyJson()
        val editions = policy.getJSONObject("editions")
        val fullPolicy = editions.getJSONObject("full")
        val litePolicy = editions.getJSONObject("lite")

        assertEquals("com.renyxin.localalbum", fullPolicy.getString("applicationId"))
        assertEquals("com.renyxin.localalbum.lite", litePolicy.getString("applicationId"))
        assertEquals(2, litePolicy.getInt("productionPolicyVersion"))

        val forbiddenRoots = policy.getJSONObject("dexGuards").getJSONObject("lite").getJSONArray("forbiddenClassRoots")
        assertEquals(14, forbiddenRoots.length())

        val features = EditionConfiguration.features
        if (features.editionId == "lite") {
            val expectedManual = (0 until litePolicy.getJSONArray("manualEnhancementPlan").length())
                .map { litePolicy.getJSONArray("manualEnhancementPlan").getString(it) }
            val actualManual = StageInclusionPolicy(features.scanFeaturePolicy).includedStageIds(AnalysisPlanType.MANUAL)
            assertEquals(expectedManual, actualManual)
        }

        // Verify tracked shared assets exist on disk and gitignored shared assets are provisioned by download_models.sh
        assertTrue(
            "Tracked shared model MobileNet-v3-Large.tflite must exist under app/src/main/assets/models/",
            File(root, "app/src/main/assets/models/MobileNet-v3-Large.tflite").isFile,
        )
        val downloadScript = File(root, "scripts/download_models.sh").readText()
        val assetRules = policy.getJSONArray("assetRules")
        val mainRequired = litePolicy.getJSONArray("requiredAssetPaths")
        for (i in 0 until mainRequired.length()) {
            val assetPath = mainRequired.getString(i)
            val rel = assetPath.removePrefix("assets/")
            val fileName = rel.substringAfter("models/")
            val rule = (0 until assetRules.length())
                .map { assetRules.getJSONObject(it) }
                .firstOrNull { it.getString("pattern") == assetPath }
            assertTrue("Missing assetRule for $assetPath", rule != null)
            assertEquals("main", rule!!.getString("sourceSet"))
            val reqEditions = (0 until rule.getJSONArray("requiredForEditions").length())
                .map { rule.getJSONArray("requiredForEditions").getString(it) }
                .toSet()
            assertTrue("Expected full & lite requiredForEditions for $assetPath", reqEditions.containsAll(setOf("full", "lite")))
            val existsOnDisk = File(root, "app/src/main/assets/$rel").isFile
            val provisionedByScript = downloadScript.contains("\"\$SHARED_ASSETS_DIR/$fileName\"")
            assertTrue(
                "Missing shared asset app/src/main/assets/$rel (neither on disk nor provisioned to \$SHARED_ASSETS_DIR/$fileName)",
                existsOnDisk || provisionedByScript,
            )
        }
        // Full-only asset prefixes/files must never contain files under shared app/src/main/assets/
        for (i in 0 until assetRules.length()) {
            val rule = assetRules.getJSONObject(i)
            if (rule.getString("sourceSet") != "full") continue
            val rel = rule.getString("pattern").removePrefix("assets/")
            val target = File(root, "app/src/main/assets/$rel")
            val hasFilesInShared = when (rule.getString("matchType")) {
                "exact" -> target.isFile
                "prefix" -> target.exists() && target.walkTopDown().any { it.isFile }
                else -> false
            }
            assertFalse("Full-only asset $rel must not live under app/src/main/assets/", hasFilesInShared)
        }
        val gradleToml = File(root, "gradle/libs.versions.toml").readText()
        assertTrue(gradleToml.contains("smbj = \"0.13.0\""))
    }

    @Test
    fun f24_tier1_coldStartLeavesNativeAiRuntimeShimAndOpenCvUnloaded() {
        createHarness()
        assertFalse("NativeAiRuntime.isShimReady must remain false on cold start", NativeAiRuntime.isShimReady)
        assertFalse("NativeAiRuntime.isOpenCvReady must remain false on cold start", NativeAiRuntime.isOpenCvReady)
    }
}
