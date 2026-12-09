package com.renyxin.localalbum.core.portable

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SeekableMediaReader
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbCredentialStore
import com.renyxin.localalbum.core.storage.SmbPoolConfig
import com.renyxin.localalbum.core.storage.SmbSessionFactory
import com.renyxin.localalbum.core.storage.SmbShareKey
import com.renyxin.localalbum.core.storage.SmbShareSession
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.core.storage.StorageEntry
import com.renyxin.localalbum.core.storage.StorageFileStat
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.AlbumSyncState
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
import com.renyxin.localalbum.data.repo.SettingsRepository
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.components.AlbumSyncStatusBanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PortableLibraryProbeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Application
    private lateinit var db: AppDatabase
    private lateinit var registry: StorageBackendRegistry

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        registry = StorageBackendRegistry()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private class FakeBackend(
        override val libraryId: String,
        override val channel: StorageChannel,
        override val isWritable: Boolean = true,
        private val delayOnExistsMs: Long = 0L,
    ) : StorageBackend {
        val files = LinkedHashMap<String, ByteArray>()

        fun putText(relPath: String, content: String) {
            files[MediaLocator.normalizeRelativePath(relPath)] = content.toByteArray(StandardCharsets.UTF_8)
        }

        override suspend fun exists(relPath: String): Boolean {
            if (delayOnExistsMs > 0L) delay(delayOnExistsMs)
            val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
            return norm in files || files.keys.any { it.startsWith("$norm/") }
        }

        override suspend fun stat(relPath: String): StorageFileStat? {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val data = files[norm] ?: return null
            return StorageFileStat(norm, false, data.size.toLong(), 1_000L)
        }

        override suspend fun listFiles(relDir: String): List<StorageEntry> {
            val normDir = StorageBackendRegistry.normalizeOptionalRelPath(relDir)
            val prefix = if (normDir.isEmpty()) "" else "$normDir/"
            val dirs = LinkedHashSet<String>()
            val out = ArrayList<StorageEntry>()
            for ((path, bytes) in files) {
                if (!path.startsWith(prefix)) continue
                val rest = path.removePrefix(prefix)
                val slash = rest.indexOf('/')
                if (slash >= 0) {
                    val dirName = rest.substring(0, slash)
                    if (dirs.add(dirName)) {
                        val rel = if (normDir.isEmpty()) dirName else "$normDir/$dirName"
                        out += StorageEntry(dirName, rel, isDirectory = true, 0L, 1_000L)
                    }
                } else {
                    out += StorageEntry(rest, path, isDirectory = false, bytes.size.toLong(), 1_000L)
                }
            }
            return out.sortedBy { it.name }
        }

        override suspend fun openInputStream(relPath: String): InputStream {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val data = files[norm] ?: throw FileNotFoundException(norm)
            return ByteArrayInputStream(data)
        }

        override suspend fun openRandomAccess(relPath: String) =
            throw UnsupportedOperationException()

        override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) {
            if (!isWritable) throw SecurityException("read-only")
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val baos = ByteArrayOutputStream()
            writer(baos)
            files[norm] = baos.toByteArray()
        }

        override suspend fun appendLine(relPath: String, line: String) {
            if (!isWritable) throw SecurityException("read-only")
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val prev = files[norm]?.toString(StandardCharsets.UTF_8).orEmpty()
            files[norm] = (prev + line + "\n").toByteArray(StandardCharsets.UTF_8)
        }

        override suspend fun deleteFile(relPath: String): Boolean =
            if (!isWritable) false else files.remove(MediaLocator.normalizeRelativePath(relPath)) != null

        override suspend fun probeWritable(): Boolean = isWritable
    }

    @Test
    fun probe_timesOutCleanlyWhenBackendExceedsBudget() = runBlocking {
        val probe = PortableLibraryProbe(db, registry)
        val slowBackend = FakeBackend(
            libraryId = "slow-lib",
            channel = StorageChannel.SMB,
            delayOnExistsMs = 800L,
        )
        val result = probe.probe(
            backend = slowBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb("192.168.1.99", share = "photos"),
            timeoutMs = 150L,
        )
        assertTrue("Expected Timeout result, got $result", result is PortableLibraryProbe.ProbeResult.Timeout)
    }

    @Test
    fun probe_rejectsNestedLibrarySubdirAndParentContainingLibrary() = runBlocking {
        val rootDir = tempFolder.newFolder("nas_root")
        val childDir = File(rootDir, "trip_2026").apply { mkdirs() }
        val libMetaDir = File(rootDir, ".localalbum").apply { mkdirs() }
        File(libMetaDir, "library.json").writeText(
            """{"libraryId":"lib-parent-1","alias":"ParentLib","formatVersion":1,"createdAtMs":1000}""",
        )

        val probe = PortableLibraryProbe(db, registry)
        val childBackend = LocalStorageBackend("probe-child", childDir)
        val nestedResult = probe.probe(
            backend = childBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Local(childDir.absolutePath),
        )
        assertTrue(
            "Subdirectory under .localalbum/library.json must be rejected, got $nestedResult",
            nestedResult is PortableLibraryProbe.ProbeResult.NestedRootRejected,
        )

        // Also register an SMB volume under share/photos and attempt to probe parent share root
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = "lib-sub-1",
                alias = "PhotosSub",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "10.0.0.5",
                smbPort = 445,
                smbShare = "media",
                smbSubdir = "photos",
            ),
        )
        val shareRootBackend = FakeBackend("probe-smb-parent", StorageChannel.SMB)
        val parentConflict = probe.probe(
            backend = shareRootBackend,
            candidate = PortableLibraryProbe.ProbeCandidate.Smb(
                host = "10.0.0.5",
                port = 445,
                share = "media",
                subdir = "",
            ),
        )
        assertTrue(
            "Ancestor SMB share root of registered subdir volume must be rejected, got $parentConflict",
            parentConflict is PortableLibraryProbe.ProbeResult.NestedRootRejected,
        )
    }

    @Test
    fun probe_unindexedDirectory_neverAutoRunsAi_andCanInitializeOrRegister() = runBlocking {
        val probe = PortableLibraryProbe(db, registry)
        val unindexedBackend = FakeBackend("probe-unidx", StorageChannel.SAF, isWritable = true)
        unindexedBackend.putText("IMG_001.jpg", "jpeg-bytes")

        val candidate = PortableLibraryProbe.ProbeCandidate.Saf(
            treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM",
            displayName = "USB Stick",
        )
        val result = probe.probe(unindexedBackend, candidate)
        assertTrue(result is PortableLibraryProbe.ProbeResult.UnindexedDirectory)
        val unindexed = result as PortableLibraryProbe.ProbeResult.UnindexedDirectory
        assertEquals("待电脑识别", unindexed.statusLabel)
        assertFalse(unindexedBackend.files.keys.any { it.startsWith(".localalbum/") })
        assertEquals(0, db.mediaDao().getCount())
        assertEquals(0, db.embeddingDao().getCount())

        // Claim with initializeIfMissing = true creates .localalbum/library.json
        val claimed = probe.claimOrMergeVolume(
            backend = unindexedBackend,
            candidate = candidate,
            initializeIfMissing = true,
            aliasOverride = "My USB",
        )
        assertTrue(unindexedBackend.exists(PortableLibraryProbe.LIBRARY_JSON_REL))
        val parsed = JSONObject(
            unindexedBackend.openInputStream(PortableLibraryProbe.LIBRARY_JSON_REL)
                .bufferedReader().readText(),
        )
        assertEquals(claimed.libraryId, parsed.getString("libraryId"))
        assertEquals("My USB", claimed.alias)
        // Basic file discovery ran without auto-running heavy AI
        val discoveredRow = db.mediaDao().getByFilePathLight(MediaLocator.toExternalPath(claimed.libraryId, "IMG_001.jpg"))
        assertNotNull(discoveredRow)
        assertEquals("LOCAL", discoveredRow!!.syncTier)
        assertEquals(0, db.embeddingDao().getCount())
        assertEquals(0, db.faceDao().getCount())
    }

    @Test
    fun probe_detectsExistingLibraryWithLease_andMergesUsbAndSmbSameLibraryId() = runBlocking {
        val now = 10_000L
        val probe = PortableLibraryProbe(db, registry, clockMs = { now })

        val libId = "shared-nas-t7-lib"
        val safBackend = FakeBackend(libId, StorageChannel.SAF, isWritable = true).apply {
            putText(
                PortableLibraryProbe.LIBRARY_JSON_REL,
                """{"libraryId":"$libId","alias":"T7 Studio","formatVersion":1,"createdAtMs":1000}""",
            )
            putText(
                PortableLibraryProbe.SCAN_LEASE_JSON_REL,
                """{"ownerDeviceId":"pc-1","ownerName":"Workstation","mode":"INCREMENTAL","progress":0.4,"heartbeatAtMs":9500,"leaseExpiresAtMs":69500,"currentStage":"semantic","processedCount":40,"totalCount":100}""",
            )
            putText(
                VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
                """{"libraryId":"$libId","snapshotVersion":"v_1","mediaCount":420,"spaces":["sem:eva02"]}""",
            )
        }

        val safCandidate = PortableLibraryProbe.ProbeCandidate.Saf(
            treeUri = "content://com.android.externalstorage.documents/tree/ABCD-1234%3APhotos",
            displayName = "T7",
        )
        val safProbe = probe.probe(safBackend, safCandidate)
        assertTrue(safProbe is PortableLibraryProbe.ProbeResult.ExistingLibrary)
        val existing = safProbe as PortableLibraryProbe.ProbeResult.ExistingLibrary
        assertTrue(existing.hasActiveLease)
        assertEquals("Workstation", existing.lease?.ownerName)
        assertEquals(420, existing.manifestSummary?.mediaCount)
        assertNull(existing.existingVolume)

        // 1. Claim via writable USB SAF
        val afterSaf = probe.claimOrMergeVolume(
            backend = safBackend,
            candidate = safCandidate,
            metadata = existing.metadata,
        )
        assertFalse(afterSaf.safReadOnly)
        assertEquals(safCandidate.treeUri, afterSaf.safTreeUri)

        // 2. Now probe & claim SAME libraryId over read-only SMB
        val smbBackend = FakeBackend(libId, StorageChannel.SMB, isWritable = false).apply {
            putText(
                PortableLibraryProbe.LIBRARY_JSON_REL,
                """{"libraryId":"$libId","alias":"T7 Studio","formatVersion":1,"createdAtMs":1000}""",
            )
        }
        val smbCandidate = PortableLibraryProbe.ProbeCandidate.Smb(
            host = "192.168.1.50",
            port = 445,
            share = "studio",
            subdir = "photos",
            username = "nasuser",
            password = "secret",
        )
        val smbProbe = probe.probe(smbBackend, smbCandidate) as PortableLibraryProbe.ProbeResult.ExistingLibrary
        assertNotNull("Second channel probe must match existing LibraryVolumeEntity", smbProbe.existingVolume)

        val merged = probe.claimOrMergeVolume(
            backend = smbBackend,
            candidate = smbCandidate,
            metadata = smbProbe.metadata,
            smbCredentialKey = "smb_cred_key_1",
        )

        // Verify SINGLE LibraryVolumeEntity holds BOTH channels with independent readOnly flags
        val allVolumes = db.libraryVolumeDao().getAll()
        assertEquals(1, allVolumes.size)
        assertEquals(libId, merged.libraryId)
        assertEquals(safCandidate.treeUri, merged.safTreeUri)
        assertFalse("SAF writable flag must remain preserved when SMB is read-only", merged.safReadOnly)
        assertEquals("192.168.1.50", merged.smbHost)
        assertEquals("studio", merged.smbShare)
        assertEquals("smb_cred_key_1", merged.smbCredentialKey)
        assertTrue("SMB read-only flag must be recorded independently", merged.smbReadOnly)
    }

    @Test
    fun leaseBanner_displaysActivePcLease_andBlocksMobileFallbackInFullAndHiddenInLite() {
        val lease = PortableLeaseStatus(
            libraryId = "lib-1",
            alias = "NAS",
            ownerName = "Desktop-PC",
            currentStage = "semantic",
            processedCount = 25,
            totalCount = 100,
            progress = 0.25f,
            leaseExpiresAtMs = System.currentTimeMillis() + 60_000L,
            isWritable = true,
        )
        val vol = LibraryVolumeEntity(
            libraryId = "lib-1",
            alias = "NAS",
            transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
            isOnline = true,
        )

        composeRule.setContent {
            AlbumSyncStatusBanner(
                state = AlbumSyncState.UpToDate(updatedAtMs = 1L),
                onRetry = {},
                activeLeases = listOf(lease),
            )
            EditionUiContribution.PortableMobileFallbackAction(
                volume = vol,
                activeLease = lease,
                isRunning = false,
                isWritable = true,
                onRunFallback = {},
            )
        }

        composeRule.onNodeWithText("Desktop-PC 正在重建索引 (25/100)").assertIsDisplayed()
        composeRule.onNodeWithText("当前仍可流畅浏览").assertIsDisplayed()

        if (EditionConfiguration.features.editionId == "full") {
            assertTrue(EditionUiContribution.supportsPortableMobileFallback())
            composeRule.onNodeWithText("电脑索引中（已禁用本机兜底）").assertIsNotEnabled()
        } else {
            assertFalse(EditionUiContribution.supportsPortableMobileFallback())
            assertTrue(
                composeRule.onAllNodesWithText("使用本机兜底识别", substring = true)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
        }
    }

    @Test
    fun smbProbe_deliversPasswordToSessionFactory_andClaimDoesNotLeakProbePrefixInRegistry() = runBlocking {
        val libId = "smb-secret-lib-1"
        val observedPasswords = mutableListOf<String?>()
        val files = linkedMapOf(
            "photos/${PortableLibraryProbe.LIBRARY_JSON_REL}" to
                """{"libraryId":"$libId","alias":"SecretNAS","formatVersion":1,"createdAtMs":1000}"""
                    .toByteArray(StandardCharsets.UTF_8),
        )
        val fakeSession = object : SmbShareSession {
            override val isConnected: Boolean = true
            override fun fileExists(shareRelPosix: String): Boolean = shareRelPosix in files
            override fun folderExists(shareRelPosix: String): Boolean =
                shareRelPosix.isEmpty() || files.keys.any { it.startsWith("$shareRelPosix/") }
            override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? =
                files[shareRelPosix]?.let { StorageFileStat(reportedRelPath, false, it.size.toLong(), 1_000L) }
            override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> = emptyList()
            override fun mkdirs(shareRelDirPosix: String) = Unit
            override fun openInputStream(shareRelPosix: String): InputStream =
                ByteArrayInputStream(files[shareRelPosix] ?: throw FileNotFoundException(shareRelPosix))
            override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader = throw UnsupportedOperationException()
            override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) = Unit
            override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) = Unit
            override fun appendLine(shareRelPosix: String, line: String) = Unit
            override fun deleteFile(shareRelPosix: String): Boolean = false
            override fun probeWritable(probeShareRelPosix: String): Boolean = true
            override fun close() = Unit
        }
        val credStore = SmbCredentialStore(
            storageDir = tempFolder.newFolder("smb_creds"),
            cipherDelegate = SmbCredentialStore.InMemoryAeadCipherDelegate(),
        )
        val pool = SmbConnectionPool(
            credentialStore = credStore,
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession {
                    observedPasswords += password?.concatToString()
                    return fakeSession
                }
            },
        )
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settingsStore = SettingsStore(
            PreferenceDataStoreFactory.create(
                scope = prefsScope,
                produceFile = { File(tempFolder.newFolder("probe_settings"), "settings.preferences_pb") },
            ),
        )
        val probe = PortableLibraryProbe(db, registry, smbCredentialStore = credStore)
        val repo = AlbumRepository(
            settingsRepository = SettingsRepository(settingsStore) {},
            mediaDao = db.mediaDao(),
            database = db,
            faceDao = db.faceDao(),
            embeddingDao = db.embeddingDao(),
            mediaDeletionCoordinator = MediaDeletionCoordinator(db, EditionConfiguration.features.editionId),
            context = context,
            smbCredentialStore = credStore,
            storageBackendRegistry = registry,
            portableLibraryProbe = probe,
            smbConnectionPool = pool,
        )
        try {
            val candidate = PortableLibraryProbe.ProbeCandidate.Smb(
                host = "192.168.1.77",
                port = 445,
                share = "media",
                subdir = "photos",
                username = "nasuser",
                password = "secret",
            )
            val (probeResult, probeBackend) = repo.probePortableCandidate(candidate)
            assertTrue("Expected ExistingLibrary, got $probeResult", probeResult is PortableLibraryProbe.ProbeResult.ExistingLibrary)
            val existing = probeResult as PortableLibraryProbe.ProbeResult.ExistingLibrary
            assertEquals(libId, existing.metadata.libraryId)
            assertTrue(existing.isWritable)
            assertTrue(
                "probePortableCandidate must supply non-empty SMB password to SmbSessionFactory.openSession, got $observedPasswords",
                observedPasswords.any { it == "secret" },
            )
            assertNotNull(probeBackend)

            // No probe-* registration before or after claiming
            assertTrue(registry.registeredLibraryIds().none { it.startsWith("probe-") })

            val volume = repo.claimOrMergePortableCandidate(
                candidate = candidate,
                backend = probeBackend!!,
                metadata = existing.metadata,
            )
            assertEquals(libId, volume.libraryId)
            assertEquals(
                "storageBackendRegistry must contain ONLY real volume.libraryId and zero probe-* leaks",
                setOf(libId),
                registry.registeredLibraryIds(),
            )
            assertNotNull(volume.smbCredentialKey)
            assertEquals("secret", credStore.getSecret(volume.smbCredentialKey!!)!!.concatToString())
        } finally {
            repo.dispose()
            pool.close()
            prefsScope.cancel()
        }
    }

    @Test
    fun failedClaim_deletesNewlyCreatedSmbCredentialKeyWithoutLeakingSecretFiles() = runBlocking {
        val credsDir = tempFolder.newFolder("smb_creds_fail_claim")
        val credStore = SmbCredentialStore(
            storageDir = credsDir,
            cipherDelegate = SmbCredentialStore.InMemoryAeadCipherDelegate(),
        )
        val fakeSession = object : SmbShareSession {
            override val isConnected: Boolean = true
            override fun fileExists(shareRelPosix: String): Boolean = false
            override fun folderExists(shareRelPosix: String): Boolean = true
            override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? = null
            override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> = emptyList()
            override fun mkdirs(shareRelDirPosix: String) = Unit
            override fun openInputStream(shareRelPosix: String): InputStream = throw FileNotFoundException(shareRelPosix)
            override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader = throw UnsupportedOperationException()
            override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) = Unit
            override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) = Unit
            override fun appendLine(shareRelPosix: String, line: String) = Unit
            override fun deleteFile(shareRelPosix: String): Boolean = false
            override fun probeWritable(probeShareRelPosix: String): Boolean = true
            override fun close() = Unit
        }
        val pool = SmbConnectionPool(
            credentialStore = credStore,
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession = fakeSession
            },
        )
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settingsStore = SettingsStore(
            PreferenceDataStoreFactory.create(
                scope = prefsScope,
                produceFile = { File(tempFolder.newFolder("fail_claim_settings"), "settings.preferences_pb") },
            ),
        )
        val probe = PortableLibraryProbe(db, registry, smbCredentialStore = credStore)
        val repo = AlbumRepository(
            settingsRepository = SettingsRepository(settingsStore) {},
            mediaDao = db.mediaDao(),
            database = db,
            faceDao = db.faceDao(),
            embeddingDao = db.embeddingDao(),
            mediaDeletionCoordinator = MediaDeletionCoordinator(db, EditionConfiguration.features.editionId),
            context = context,
            smbCredentialStore = credStore,
            storageBackendRegistry = registry,
            portableLibraryProbe = probe,
            smbConnectionPool = pool,
        )
        try {
            // Pre-register parent SMB share so claiming nested subdir throws IllegalArgumentException
            db.libraryVolumeDao().upsert(
                LibraryVolumeEntity(
                    libraryId = "parent-smb-lib",
                    alias = "ParentNAS",
                    transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                    smbHost = "192.168.1.99",
                    smbPort = 445,
                    smbShare = "media",
                    smbSubdir = "root",
                ),
            )
            val candidate = PortableLibraryProbe.ProbeCandidate.Smb(
                host = "192.168.1.99",
                port = 445,
                share = "media",
                subdir = "root/nested",
                username = "nasuser",
                password = "should-not-leak-password",
            )
            val volumeStub = LibraryVolumeEntity(
                libraryId = "probe-fail-stub",
                alias = "nested",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = candidate.host,
                smbPort = candidate.port,
                smbShare = candidate.share,
                smbSubdir = candidate.subdir,
                smbUsername = candidate.username,
            )
            val tempBackend = com.renyxin.localalbum.core.storage.SmbStorageBackend(volumeStub, pool)

            var threw = false
            try {
                repo.claimOrMergePortableCandidate(
                    candidate = candidate,
                    backend = tempBackend,
                    metadata = null,
                    initializeIfMissing = true,
                )
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Nested SMB claim must fail with IllegalArgumentException", threw)
            assertTrue(
                "No leaked .enc credential files may remain after failed claim: ${credsDir.listFiles()?.map { it.name }}",
                credsDir.listFiles().orEmpty().isEmpty(),
            )
        } finally {
            repo.dispose()
            pool.close()
            prefsScope.cancel()
        }
    }
}
