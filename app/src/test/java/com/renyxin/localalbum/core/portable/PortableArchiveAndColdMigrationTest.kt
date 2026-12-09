package com.renyxin.localalbum.core.portable

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.data.backup.PortableArchiveExporter
import com.renyxin.localalbum.data.backup.PortableArchiveImporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.data.repo.MediaSourceScope
import com.renyxin.localalbum.data.repo.SettingsRepository
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.ui.components.MediaGridCell
import com.renyxin.localalbum.ui.components.MediaGridCellTestTags
import com.renyxin.localalbum.ui.screens.PhotosTab
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.ThemeMode
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PortableArchiveAndColdMigrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Application
    private lateinit var db: AppDatabase
    private lateinit var prefsScope: CoroutineScope
    private lateinit var extPrefsStore: ExternalVolumePreferencesStore
    private lateinit var settingsStore: SettingsStore
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var registry: StorageBackendRegistry

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        extPrefsStore = ExternalVolumePreferencesStore(
            PreferenceDataStoreFactory.create(
                scope = prefsScope,
                produceFile = { File(tempFolder.newFolder("ext_prefs"), "ext.preferences_pb") },
            ),
        )
        settingsStore = SettingsStore(
            PreferenceDataStoreFactory.create(
                scope = prefsScope,
                produceFile = { File(tempFolder.newFolder("settings"), "settings.preferences_pb") },
            ),
        )
        settingsRepo = SettingsRepository(settingsStore) {}
        registry = StorageBackendRegistry()
    }

    @After
    fun tearDown() {
        db.close()
        prefsScope.cancel()
    }

    private fun createRepo(database: AppDatabase = db): AlbumRepository =
        AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = database.mediaDao(),
            database = database,
            faceDao = database.faceDao(),
            embeddingDao = database.embeddingDao(),
            mediaDeletionCoordinator = MediaDeletionCoordinator(database, EditionConfiguration.features.editionId),
            context = context,
            storageBackendRegistry = registry,
        )

    private suspend fun loadPagedPaths(source: PagingSource<Int, MediaEntity>): List<String> {
        val result = source.load(
            PagingSource.LoadParams.Refresh(key = null, loadSize = 100, placeholdersEnabled = false),
        )
        return (result as PagingSource.LoadResult.Page).data.map { it.filePath }
    }

    @Test
    fun dualEndCoexistence_filtersAllLocalExternal_andMarksDualBackedUp() = runBlocking {
        val libId = "nas-dual-1"
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "NAS",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                isOnline = true,
            ),
        )

        val sharedHead = "a".repeat(64)
        val localBacked = MediaEntity(
            filePath = "/storage/emulated/0/DCIM/shared.jpg",
            fileName = "shared.jpg",
            mediaType = MediaType.IMAGE,
            capturedAtMs = 3_000L,
            modifiedAtMs = 3_000L,
            parentPath = "/storage/emulated/0/DCIM",
            fileSize = 2048L,
            fingerprintHead = sharedHead,
        )
        val localOnly = MediaEntity(
            filePath = "/storage/emulated/0/DCIM/phone_only.jpg",
            fileName = "phone_only.jpg",
            mediaType = MediaType.IMAGE,
            capturedAtMs = 2_000L,
            modifiedAtMs = 2_000L,
            parentPath = "/storage/emulated/0/DCIM",
            fileSize = 1024L,
            fingerprintHead = "b".repeat(64),
        )
        val extBacked = MediaEntity(
            filePath = "ext://$libId/Photos/shared.jpg",
            fileName = "shared.jpg",
            mediaType = MediaType.IMAGE,
            capturedAtMs = 3_000L,
            modifiedAtMs = 3_000L,
            parentPath = "ext://$libId/Photos",
            fileSize = 2048L,
            fingerprintHead = sharedHead,
            libraryId = libId,
            relativePath = "Photos/shared.jpg",
            isOnline = true,
        )
        val extOnly = MediaEntity(
            filePath = "ext://$libId/Photos/nas_only.jpg",
            fileName = "nas_only.jpg",
            mediaType = MediaType.IMAGE,
            capturedAtMs = 1_000L,
            modifiedAtMs = 1_000L,
            parentPath = "ext://$libId/Photos",
            fileSize = 4096L,
            fingerprintHead = "c".repeat(64),
            libraryId = libId,
            relativePath = "Photos/nas_only.jpg",
            isOnline = true,
        )
        db.mediaDao().insertAll(listOf(localBacked, localOnly, extBacked, extOnly))
        db.homeMediaSnapshotDao().replaceFromCanonical(1L)

        val repo = createRepo()

        // Verify ALL / LOCAL_ONLY / EXTERNAL_ONLY queries
        assertEquals(
            setOf(localBacked.filePath, localOnly.filePath),
            loadPagedPaths(repo.createSearchPagingSource(MediaSearchQuery(sourceScope = MediaSourceScope.LOCAL_ONLY))!!).toSet(),
        )
        assertEquals(
            setOf(extBacked.filePath, extOnly.filePath),
            loadPagedPaths(repo.createSearchPagingSource(MediaSearchQuery(sourceScope = MediaSourceScope.EXTERNAL_ONLY))!!).toSet(),
        )
        val dualSet = repo.findDualBackedUpPaths(
            listOf(localBacked.filePath, localOnly.filePath, extBacked.filePath, extOnly.filePath),
        )
        assertEquals(setOf(localBacked.filePath, extBacked.filePath), dualSet)

        // Verify Compose UI chips & badge
        val vm = AlbumViewModel(repo, context)
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.width(120.dp).testTag("standalone_dual_cell")) {
                        MediaGridCell(
                            path = localBacked.filePath,
                            contentDescription = "shared",
                            badgeText = "已双端备份",
                            onClick = {},
                        )
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        PhotosTab(
                            viewModel = vm,
                            onMediaClick = { _, _ -> },
                            onNavigateToSearch = {},
                            onNavigateToSettings = {},
                            onNavigateToFavorites = {},
                            onNavigateToDuplicate = {},
                            onNavigateToEditionDestination = {},
                            onNavigateToRecommendations = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("source_scope_all").assertIsDisplayed()
        composeRule.onNodeWithTag("source_scope_local").assertIsDisplayed()
        composeRule.onNodeWithTag("source_scope_external").assertIsDisplayed()
        composeRule.onNode(
            hasTestTag(MediaGridCellTestTags.TEXT_BADGE) and hasAnyAncestor(hasTestTag("standalone_dual_cell")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        composeRule.onNode(
            androidx.compose.ui.test.hasText("已双端备份") and hasAnyAncestor(hasTestTag("standalone_dual_cell")),
            useUnmergedTree = true,
        ).assertIsDisplayed()

        // Click "仅本机" -> only local items remain in grid
        composeRule.onNodeWithTag("source_scope_local").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithText("nas_only.jpg")
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        // Click "仅外置" -> external items visible, phone_only absent
        composeRule.onNodeWithTag("source_scope_external").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithText("phone_only.jpg")
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
    }

    @Test
    fun scopedStreamingExport_shardsLargeTablesWithoutCacheDirTempZip_andMergesNonDestructively() = runBlocking {
        val localDir = tempFolder.newFolder("scoped_dir")
        val otherDir = tempFolder.newFolder("other_dir")
        val f1 = File(localDir, "a.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val f2 = File(localDir, "b.jpg").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }
        val fOther = File(otherDir, "c.jpg").apply { writeBytes(byteArrayOf(9, 10)) }
        val extOffline = "ext://offline-vol-1/Trip/sunset.jpg"

        val e1 = MediaEntity(
            filePath = f1.absolutePath,
            fileName = f1.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 1_000L,
            modifiedAtMs = 1_000L,
            parentPath = localDir.absolutePath,
            fileSize = 4L,
            fingerprintHead = "11".repeat(32),
            isFavorite = true,
        )
        val e2 = MediaEntity(
            filePath = f2.absolutePath,
            fileName = f2.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 2_000L,
            modifiedAtMs = 2_000L,
            parentPath = localDir.absolutePath,
            fileSize = 4L,
            fingerprintHead = "22".repeat(32),
        )
        val eOther = MediaEntity(
            filePath = fOther.absolutePath,
            fileName = fOther.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 3_000L,
            modifiedAtMs = 3_000L,
            parentPath = otherDir.absolutePath,
            fileSize = 2L,
            fingerprintHead = "33".repeat(32),
        )
        val eExt = MediaEntity(
            filePath = extOffline,
            fileName = "sunset.jpg",
            mediaType = MediaType.IMAGE,
            capturedAtMs = 4_000L,
            modifiedAtMs = 4_000L,
            parentPath = "ext://offline-vol-1/Trip",
            fileSize = 100L,
            fingerprintHead = "44".repeat(32),
            libraryId = "offline-vol-1",
            relativePath = "Trip/sunset.jpg",
            isOnline = false,
        )
        db.mediaDao().insertAll(listOf(e1, e2, eOther, eExt))

        // Multi-space embeddings (>1 space) so sharding splits across spaces cleanly
        val vec = EmbeddingCodec.encodeQuantized(FloatArray(64) { 0.1f })
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(e1.filePath, "", 1, 1000L, "local", vec, "p1", "m1", 64, SemanticVectorSpace.LEGACY_SPACE_ID),
                MediaEmbedding(e1.filePath, "", 2, 1000L, "local", vec, "p2", "m2", 64, "sem:siglip2-v1"),
                MediaEmbedding(e2.filePath, "", 1, 1000L, "local", vec, "p1", "m1", 64, SemanticVectorSpace.LEGACY_SPACE_ID),
                MediaEmbedding(e2.filePath, "", 2, 1000L, "local", vec, "p2", "m2", 64, "sem:siglip2-v1"),
                MediaEmbedding(eOther.filePath, "", 1, 1000L, "local", vec, "p1", "m1", 64, SemanticVectorSpace.LEGACY_SPACE_ID),
            ),
        )

        val albumId = db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(
                name = "Scoped Album",
                createdAtMs = 1_000L,
                updatedAtMs = 2_000L,
                albumUuid = "alb-scoped-1",
            ),
        )
        db.customAlbumDao().insertMembers(listOf(CustomAlbumMediaEntity(albumId, e1.filePath, 1_500L)))

        // Record cacheDir contents before export
        context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        val exporter = PortableArchiveExporter(db, isLite = false)
        val out = ByteArrayOutputStream()
        // Use small maxShardBytes (200B) to force multi-file sharding embeddings_001.ndjson, embeddings_002.ndjson
        val exportResult = exporter.exportStreaming(
            outputStream = out,
            scope = PortableArchiveExporter.ExportScope.Directories(setOf(localDir.absolutePath)),
            includeOriginals = true,
            maxShardBytes = 200L,
        )
        assertTrue(exportResult.success)
        assertEquals(2, exportResult.mediaCount)
        assertEquals(4, exportResult.embeddingCount)
        assertEquals(2, exportResult.originalsCount)
        assertEquals(
            "cacheDir must contain zero temporary ZIP copies during streaming export",
            0,
            context.cacheDir.listFiles()?.size ?: 0,
        )

        val zipEntries = ArrayList<String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                zipEntries += entry.name
                zis.closeEntry()
            }
        }
        assertTrue(zipEntries.any { it.endsWith("embeddings_001.ndjson") })
        assertTrue(zipEntries.any { it.endsWith("embeddings_002.ndjson") })
        assertTrue(zipEntries.contains(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL))
        assertTrue(zipEntries.any { it.startsWith("originals/") })

        // Export ALL (including offline external item) and merge non-destructively into populated target DB with rootMapping
        val fullOut = ByteArrayOutputStream()
        assertTrue(exporter.exportStreaming(fullOut, scope = PortableArchiveExporter.ExportScope.All, maxShardBytes = 300L).success)

        val targetDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        try {
            val preExistingPath = "/storage/emulated/0/Existing/keep_me.jpg"
            targetDb.mediaDao().insertAll(
                listOf(
                    MediaEntity(
                        filePath = preExistingPath,
                        fileName = "keep_me.jpg",
                        mediaType = MediaType.IMAGE,
                        capturedAtMs = 999L,
                        modifiedAtMs = 999L,
                        parentPath = "/storage/emulated/0/Existing",
                        fileSize = 50L,
                    ),
                ),
            )
            val mappedTargetRoot = "/storage/emulated/0/Restored"
            val importer = PortableArchiveImporter(targetDb, isLite = false)
            val mergeResult = importer.mergeFromStream(
                inputStream = ByteArrayInputStream(fullOut.toByteArray()),
                rootMapping = mapOf(localDir.absolutePath to mappedTargetRoot),
            )
            assertTrue("Merge failed: ${mergeResult.errorMessage}", mergeResult.success)

            // Non-destructive: pre-existing row preserved
            assertNotNull(targetDb.mediaDao().getByFilePathLight(preExistingPath))
            // Root-mapped local rows present & online with ALL semantic spaces preserved
            val mappedF1 = "$mappedTargetRoot/a.jpg"
            assertNotNull(targetDb.mediaDao().getByFilePathLight(mappedF1))
            assertTrue(targetDb.mediaDao().getByFilePathLight(mappedF1)!!.isFavorite)
            assertTrue(targetDb.mediaDao().getByFilePathLight(mappedF1)!!.isOnline)
            assertNotNull(targetDb.embeddingDao().getByFilePathInSpace(mappedF1, SemanticVectorSpace.LEGACY_SPACE_ID))
            assertNotNull(targetDb.embeddingDao().getByFilePathInSpace(mappedF1, "sem:siglip2-v1"))

            // Unmounted external row stays isOnline = false (0)
            val mergedExt = targetDb.mediaDao().getByFilePathLight(extOffline)
            assertNotNull(mergedExt)
            assertFalse("Unmounted external volume entries must preserve isOnline = 0", mergedExt!!.isOnline)
        } finally {
            targetDb.close()
        }
    }

    @Test
    fun coldArchive_blocksEarlyOnReadOnly_proceedsWithActivePcLease_remapsExtPathAndKeys_cleansCheckpointsAndEmitsPatchAndDeltas() = runBlocking {
        val localDir = tempFolder.newFolder("phone_dcim")
        val targetRoot = tempFolder.newFolder("t7_archive")
        val localPhoto = File(localDir, "IMG_2026.jpg").apply {
            writeBytes("photo-payload-for-cold-archive-0123456789".toByteArray(StandardCharsets.UTF_8))
        }
        val localCorruptPhoto = File(localDir, "IMG_CORRUPT.jpg").apply {
            writeBytes("corrupt-check-payload".toByteArray(StandardCharsets.UTF_8))
        }

        val libId = "t7-cold-lib"
        val volume = LibraryVolumeEntity(
            libraryId = libId,
            alias = "Samsung T7",
            transportKind = LibraryVolumeEntity.TRANSPORT_LOCAL,
            localRootPath = targetRoot.absolutePath,
            isOnline = true,
        )
        db.libraryVolumeDao().upsert(volume)

        val fpHead = localPhoto.inputStream().use { MediaLocator.computeFingerprintHead(it) }
        val localPhotoSize = localPhoto.length()
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = localPhoto.absolutePath,
                    fileName = localPhoto.name,
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 8_000L,
                    modifiedAtMs = 8_000L,
                    parentPath = localDir.absolutePath,
                    fileSize = localPhoto.length(),
                    fingerprintHead = fpHead,
                    isFavorite = true,
                    ocrText = "Receipt 2026",
                    aiLabels = "receipt,paper",
                ),
                MediaEntity(
                    filePath = localCorruptPhoto.absolutePath,
                    fileName = localCorruptPhoto.name,
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 7_000L,
                    modifiedAtMs = 7_000L,
                    parentPath = localDir.absolutePath,
                    fileSize = localCorruptPhoto.length(),
                ),
            ),
        )
        // Seed multi-space embeddings, face + cluster + tag, feature_store, custom album, user tag, lan_upgrade_checkpoint
        val vec = EmbeddingCodec.encodeQuantized(FloatArray(16) { 0.2f })
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(localPhoto.absolutePath, "", 1, 8000L, "local", vec, "p1", "m1", 16, SemanticVectorSpace.LEGACY_SPACE_ID),
                MediaEmbedding(localPhoto.absolutePath, "", 2, 8000L, "local", vec, "p2", "m2", 16, "sem:siglip2"),
            ),
        )
        db.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(
                generation = 1L,
                clusterId = "c1",
                personName = "Alice",
                status = FaceClusterMetaEntity.STATUS_ACTIVE,
                providerScope = "p",
                modelScope = "m",
                createdAt = 100L,
                updatedAt = 200L,
                clusterUuid = "clu-alice",
            ),
        )
        db.faceClusterTagDao().upsert(
            FaceClusterTagEntity("clu-alice", "family", "Family"),
        )
        db.faceDao().insertFace(
            FaceEntity(
                filePath = localPhoto.absolutePath,
                clusterId = "c1",
                personName = "Alice",
                embedding = "0.1,0.2",
                boxLeft = 0.1f,
                boxTop = 0.2f,
                boxRight = 0.5f,
                boxBottom = 0.6f,
                clusterUuid = "clu-alice",
            ),
        )
        db.featureStoreDao().insert(
            FeatureStoreEntity(
                filePath = localPhoto.absolutePath,
                pluginId = "video:timeline_markers",
                featureType = "timeline_markers",
                dataJson = "[]",
                schemaJson = "{}",
            ),
        )
        val albId = db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(name = "Trips", createdAtMs = 100L, updatedAtMs = 200L, albumUuid = "alb-trips"),
        )
        db.customAlbumDao().insertMembers(listOf(CustomAlbumMediaEntity(albId, localPhoto.absolutePath, 200L)))
        val tagId = db.userTagDao().insertTag(
            UserTagEntity(name = "Tax", normalizedName = "tax", createdAtMs = 100L, updatedAtMs = 200L, tagUuid = "tag-tax"),
        )
        db.userTagDao().insertRefs(listOf(MediaTagRefEntity(localPhoto.absolutePath, tagId, 200L)))
        db.lanUpgradeCheckpointDao().upsert(
            LanUpgradeCheckpointEntity(localPhoto.absolutePath, "sess-1", "IMAGE", 1, "COMPLETED", 300L),
        )

        val deletionCoordinator = MediaDeletionCoordinator(db, "full")
        val syncEngine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = deletionCoordinator,
            prefsStore = extPrefsStore,
            isLite = false,
        )
        val migrator = ColdArchiveMigrator(
            database = db,
            mediaDeletionCoordinator = deletionCoordinator,
            prefsStore = extPrefsStore,
            syncEngineSupplier = { syncEngine },
            isLite = false,
        )

        // 1. Fail closed on read-only backend
        val roBackend = LocalStorageBackend(libId, targetRoot, initialWritable = false)
        val roResult = migrator.migrateToVolume(
            localPaths = listOf(localPhoto.absolutePath),
            targetVolume = volume,
            targetBackend = roBackend,
            targetSubdir = "PhoneArchive",
            cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
        )
        assertFalse(roResult.success)
        assertTrue(roResult.deniedReadOnly)
        assertTrue(localPhoto.exists())
        assertNotNull(db.mediaDao().getByFilePathLight(localPhoto.absolutePath))

        // 2. Active PC scan.lease.json MUST NOT block Cold Archive migration
        File(targetRoot, PortableLibraryProbe.SCAN_LEASE_JSON_REL).apply { parentFile!!.mkdirs() }.writeText(
            """{"ownerDeviceId":"pc-main","ownerName":"Workstation","heartbeatAtMs":9000,"leaseExpiresAtMs":9999999999999}""",
        )

        val rwBackend = LocalStorageBackend(libId, targetRoot, initialWritable = true)
        registry.register(rwBackend)

        // 2a. Hash mismatch simulation aborts DB purge & local file deletion
        val corruptBackend = object : com.renyxin.localalbum.core.storage.StorageBackend by rwBackend {
            override suspend fun openInputStream(relPath: String): InputStream {
                val base = rwBackend.openInputStream(relPath)
                return object : FilterInputStream(base) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n > 0) b[off] = (b[off].toInt() xor 0xFF).toByte()
                        return n
                    }
                }
            }
        }
        val corruptResult = migrator.migrateToVolume(
            localPaths = listOf(localCorruptPhoto.absolutePath),
            targetVolume = volume,
            targetBackend = corruptBackend,
            targetSubdir = "PhoneArchive",
            cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
        )
        assertFalse(corruptResult.success)
        assertTrue("Local file must remain intact on SHA-256 mismatch", localCorruptPhoto.exists())
        assertNotNull(db.mediaDao().getByFilePathLight(localCorruptPhoto.absolutePath))

        // 2b. Successful migration with active lease
        val okResult = migrator.migrateToVolume(
            localPaths = listOf(localPhoto.absolutePath),
            targetVolume = volume,
            targetBackend = rwBackend,
            targetSubdir = "PhoneArchive",
            cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
        )
        assertTrue("ColdArchive failed: ${okResult.errorMessage}", okResult.success)
        assertEquals(1, okResult.migratedCount)
        val expectedExtPath = "ext://$libId/PhoneArchive/${localPhoto.name}"
        assertEquals(listOf(expectedExtPath), okResult.migratedExtPaths)

        // Remote copy exists & local file deleted + local Room & lan_upgrade_checkpoints purged
        assertTrue(File(targetRoot, "PhoneArchive/${localPhoto.name}").isFile)
        assertFalse("Local physical file must be deleted under DELETE policy", localPhoto.exists())
        assertNull(db.lanUpgradeCheckpointDao().get(localPhoto.absolutePath))
        assertNull(db.mediaDao().getByFilePathLight(localPhoto.absolutePath))

        // Verify ext:// item mounted & remapped keys/spaces/faces/deltas exist
        val expectedMediaKey = MediaLocator.computeMediaKey(libId, "PhoneArchive/${localPhoto.name}", localPhotoSize, fpHead)
        val expectedFaceKey = MediaLocator.computeFaceKey(expectedMediaKey, 0.1f, 0.2f, 0.5f, 0.6f)
        val migratedEntity = db.mediaDao().getByFilePathLight(expectedExtPath)
        assertNotNull(migratedEntity)
        assertEquals(expectedMediaKey, migratedEntity!!.mediaKey)
        assertTrue(migratedEntity.isFavorite)
        assertNotNull(db.embeddingDao().getByFilePathInSpace(expectedExtPath, SemanticVectorSpace.LEGACY_SPACE_ID))
        assertNotNull(db.embeddingDao().getByFilePathInSpace(expectedExtPath, "sem:siglip2"))
        assertEquals(expectedFaceKey, db.faceDao().getByFilePath(expectedExtPath).single().faceKey)
        assertNotNull(db.featureStoreDao().getByFilePathAndPlugin(expectedExtPath, "video:timeline_markers"))

        // Verify deltas/*.ndjson contains remapped ops
        val deltaFiles = File(targetRoot, ".localalbum/deltas").listFiles().orEmpty()
        assertTrue(deltaFiles.isNotEmpty())
        val deltaText = deltaFiles.joinToString("\n") { it.readText() }
        assertTrue(deltaText.contains(expectedMediaKey))
        assertTrue(deltaText.contains("FAVORITE"))
        assertTrue(deltaText.contains("ALBUM_MEMBER_ADD"))
        assertTrue(deltaText.contains("TAG_REF_ADD"))
    }

    @Test
    fun crossDeviceMerge_isolatesCollidingAlbumAndTagIds_andPreservesChildParentAndMemberships() = runBlocking {
        // Phone A has albumId=1 (root), albumId=2 (child with parentId=1), and tagId=1
        val phoneADir = tempFolder.newFolder("phone_a_dcim")
        val phoneAPhoto = File(phoneADir, "a_trip.jpg").apply { writeBytes(byteArrayOf(10, 20, 30, 40)) }
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = phoneAPhoto.absolutePath,
                    fileName = phoneAPhoto.name,
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 5_000L,
                    modifiedAtMs = 5_000L,
                    parentPath = phoneADir.absolutePath,
                    fileSize = 4L,
                    fingerprintHead = "aa".repeat(32),
                ),
            ),
        )
        val phoneARootId = db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(
                name = "PhoneA Root",
                createdAtMs = 1_000L,
                updatedAtMs = 2_000L,
                albumUuid = "alb-phoneA-root",
            ),
        )
        val phoneAChildId = db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(
                parentId = phoneARootId,
                name = "PhoneA Child",
                createdAtMs = 1_100L,
                updatedAtMs = 2_100L,
                albumUuid = "alb-phoneA-child",
            ),
        )
        assertEquals(1L, phoneARootId)
        assertEquals(2L, phoneAChildId)
        db.customAlbumDao().insertMembers(
            listOf(CustomAlbumMediaEntity(phoneAChildId, phoneAPhoto.absolutePath, 2_200L)),
        )
        val phoneATagId = db.userTagDao().insertTag(
            UserTagEntity(
                name = "PhoneATrip",
                normalizedName = "phoneatrip",
                createdAtMs = 1_000L,
                updatedAtMs = 2_000L,
                tagUuid = "tag-phoneA-trip",
            ),
        )
        assertEquals(1L, phoneATagId)
        db.userTagDao().insertRefs(
            listOf(MediaTagRefEntity(phoneAPhoto.absolutePath, phoneATagId, 2_300L)),
        )

        val exportedOut = ByteArrayOutputStream()
        val exportRes = PortableArchiveExporter(db, isLite = false).exportStreaming(
            outputStream = exportedOut,
            scope = PortableArchiveExporter.ExportScope.All,
        )
        assertTrue(exportRes.success)

        // Verify exporter emits parentUuid, albumUuid, and tagUuid explicitly
        var sawParentUuid = false
        var sawAlbumUuid = false
        var sawTagUuid = false
        ZipInputStream(ByteArrayInputStream(exportedOut.toByteArray())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name.endsWith(".ndjson")) {
                    val text = zis.bufferedReader(StandardCharsets.UTF_8).readText()
                    if (entry.name.contains("custom_albums_")) {
                        sawParentUuid = text.contains("\"parentUuid\":\"alb-phoneA-root\"")
                    } else if (entry.name.contains("custom_album_media_")) {
                        sawAlbumUuid = text.contains("\"albumUuid\":\"alb-phoneA-child\"")
                    } else if (entry.name.contains("media_tag_refs_")) {
                        sawTagUuid = text.contains("\"tagUuid\":\"tag-phoneA-trip\"")
                    }
                }
                zis.closeEntry()
            }
        }
        assertTrue("Exporter must emit parentUuid on custom_albums", sawParentUuid)
        assertTrue("Exporter must emit albumUuid on custom_album_media", sawAlbumUuid)
        assertTrue("Exporter must emit tagUuid on media_tag_refs", sawTagUuid)

        // Phone B already has distinct albumId=1 and tagId=1 with its own photo
        val targetDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        try {
            val phoneBPhotoPath = "/storage/emulated/0/DCIM/phone_b_keep.jpg"
            targetDb.mediaDao().insertAll(
                listOf(
                    MediaEntity(
                        filePath = phoneBPhotoPath,
                        fileName = "phone_b_keep.jpg",
                        mediaType = MediaType.IMAGE,
                        capturedAtMs = 900L,
                        modifiedAtMs = 900L,
                        parentPath = "/storage/emulated/0/DCIM",
                        fileSize = 10L,
                    ),
                ),
            )
            val phoneBAlbumId = targetDb.customAlbumDao().insertAlbum(
                CustomAlbumEntity(
                    name = "PhoneB Private",
                    createdAtMs = 500L,
                    updatedAtMs = 5_000L,
                    albumUuid = "alb-phoneB-1",
                ),
            )
            assertEquals(1L, phoneBAlbumId)
            targetDb.customAlbumDao().insertMembers(
                listOf(CustomAlbumMediaEntity(phoneBAlbumId, phoneBPhotoPath, 500L)),
            )
            val phoneBTagId = targetDb.userTagDao().insertTag(
                UserTagEntity(
                    name = "PhoneBWork",
                    normalizedName = "phonebwork",
                    createdAtMs = 500L,
                    updatedAtMs = 5_000L,
                    tagUuid = "tag-phoneB-1",
                ),
            )
            assertEquals(1L, phoneBTagId)
            targetDb.userTagDao().insertRefs(
                listOf(MediaTagRefEntity(phoneBPhotoPath, phoneBTagId, 500L)),
            )

            val mappedRoot = "/storage/emulated/0/ImportedPhoneA"
            val mergeRes = PortableArchiveImporter(targetDb, isLite = false).mergeFromStream(
                inputStream = ByteArrayInputStream(exportedOut.toByteArray()),
                rootMapping = mapOf(phoneADir.absolutePath to mappedRoot),
            )
            assertTrue("Merge failed: ${mergeRes.errorMessage}", mergeRes.success)

            val mergedPhotoPath = "$mappedRoot/${phoneAPhoto.name}"
            val mergedRoot = targetDb.customAlbumDao().getAlbumByUuid("alb-phoneA-root")!!
            val mergedChild = targetDb.customAlbumDao().getAlbumByUuid("alb-phoneA-child")!!
            val mergedTag = targetDb.userTagDao().getByUuid("tag-phoneA-trip")!!

            // Child parentId must point to Phone A's merged root album (NOT Phone B's albumId=1!)
            assertNull(mergedRoot.parentId)
            assertEquals(mergedRoot.albumId, mergedChild.parentId)
            assertTrue(mergedRoot.albumId != phoneBAlbumId)

            // No cross-album contamination on Phone B's albumId=1
            assertEquals(
                listOf(phoneBPhotoPath),
                targetDb.customAlbumDao().getMembershipsForFiles(listOf(phoneBPhotoPath, mergedPhotoPath))
                    .filter { it.albumId == phoneBAlbumId }
                    .map { it.filePath },
            )
            // Phone A's album membership landed strictly in mergedChild
            assertEquals(
                listOf(mergedPhotoPath),
                targetDb.customAlbumDao().getMembershipsForFiles(listOf(phoneBPhotoPath, mergedPhotoPath))
                    .filter { it.albumId == mergedChild.albumId }
                    .map { it.filePath },
            )

            // No cross-tag contamination on Phone B's tagId=1
            val phoneBTagRefs = targetDb.userTagDao().getTagPairsForFiles(listOf(phoneBPhotoPath, mergedPhotoPath))
            assertEquals(listOf(phoneBTagId), phoneBTagRefs.filter { it.filePath == phoneBPhotoPath }.map { it.tagId })
            assertEquals(listOf(mergedTag.tagId), phoneBTagRefs.filter { it.filePath == mergedPhotoPath }.map { it.tagId })
            val tagNames = targetDb.userTagDao().getTagNamesByFilePaths(listOf(phoneBPhotoPath, mergedPhotoPath))
            assertEquals(listOf("PhoneBWork"), tagNames.filter { it.filePath == phoneBPhotoPath }.map { it.tagName })
            assertEquals(listOf("PhoneATrip"), tagNames.filter { it.filePath == mergedPhotoPath }.map { it.tagName })
        } finally {
            targetDb.close()
        }
    }

    @Test
    fun tagRenameAndOldNameReuse_preservesBothTagsAndMediaTagRefs() = runBlocking {
        val photo1 = "/storage/emulated/0/DCIM/rename_p1.jpg"
        val photo2 = "/storage/emulated/0/DCIM/rename_p2.jpg"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = photo1,
                    fileName = "rename_p1.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 100L,
                    modifiedAtMs = 100L,
                    parentPath = "/storage/emulated/0/DCIM",
                    fileSize = 10L,
                ),
                MediaEntity(
                    filePath = photo2,
                    fileName = "rename_p2.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 200L,
                    modifiedAtMs = 200L,
                    parentPath = "/storage/emulated/0/DCIM",
                    fileSize = 20L,
                ),
            ),
        )
        val existingTagId = db.userTagDao().insertTag(
            UserTagEntity(
                name = "Alpha",
                normalizedName = "alpha",
                createdAtMs = 10L,
                updatedAtMs = 100L,
                tagUuid = "tag-1",
            ),
        )
        db.userTagDao().insertRefs(listOf(MediaTagRefEntity(photo1, existingTagId, 100L)))

        val archiveBytes = buildArchiveZip(
            mapOf(
                ".localalbum/snapshots/v_1/user_tags.ndjson" to listOf(
                    JSONObject().apply {
                        put("tagId", 1L)
                        put("tagUuid", "tag-1")
                        put("name", "Beta")
                        put("normalizedName", "beta")
                        put("createdAtMs", 10L)
                        put("updatedAtMs", 200L)
                        put("isDeleted", false)
                    },
                    JSONObject().apply {
                        put("tagId", 2L)
                        put("tagUuid", "tag-2")
                        put("name", "Alpha")
                        put("normalizedName", "alpha")
                        put("createdAtMs", 200L)
                        put("updatedAtMs", 200L)
                        put("isDeleted", false)
                    },
                ).joinToString("") { it.toString() + "\n" },
                ".localalbum/snapshots/v_1/media_tag_refs.ndjson" to listOf(
                    JSONObject().apply {
                        put("filePath", photo2)
                        put("tagId", 2L)
                        put("tagUuid", "tag-2")
                        put("createdAtMs", 200L)
                    },
                ).joinToString("") { it.toString() + "\n" },
            ),
        )

        val result = PortableArchiveImporter(db, isLite = false).mergeFromStream(
            inputStream = ByteArrayInputStream(archiveBytes),
        )
        assertTrue("Merge failed: ${result.errorMessage}", result.success)

        val tag1 = db.userTagDao().getByUuid("tag-1")
        val tag2 = db.userTagDao().getByUuid("tag-2")
        assertNotNull("Renamed tag-1 must remain present", tag1)
        assertNotNull("New tag-2 reusing old name must exist distinctly", tag2)
        assertEquals("Beta", tag1!!.name)
        assertEquals("beta", tag1.normalizedName)
        assertEquals("Alpha", tag2!!.name)
        assertEquals("alpha", tag2.normalizedName)
        assertTrue(tag1.tagId != tag2.tagId)

        val tagNames = db.userTagDao().getTagNamesByFilePaths(listOf(photo1, photo2))
        assertEquals(listOf("Beta"), tagNames.filter { it.filePath == photo1 }.map { it.tagName })
        assertEquals(listOf("Alpha"), tagNames.filter { it.filePath == photo2 }.map { it.tagName })
    }

    @Test
    fun albumParentChildSwap_orderedChildBeforeParent_succeedsWithoutFalseCycle_whileTrueCycleRejected() = runBlocking {
        val a2Id = db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(
                parentId = null,
                name = "Album2",
                createdAtMs = 10L,
                updatedAtMs = 100L,
                albumUuid = "alb-2",
            ),
        )
        db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(
                parentId = a2Id,
                name = "Album1",
                createdAtMs = 10L,
                updatedAtMs = 100L,
                albumUuid = "alb-1",
            ),
        )

        // Invert A1 -> A2 to A2 -> A1, ordering A2 before A1 in NDJSON; also include a true 3-node cycle
        val archiveBytes = buildArchiveZip(
            mapOf(
                ".localalbum/snapshots/v_1/custom_albums.ndjson" to listOf(
                    JSONObject().apply {
                        put("albumUuid", "alb-2")
                        put("parentUuid", "alb-1")
                        put("name", "Album2")
                        put("createdAtMs", 10L)
                        put("updatedAtMs", 200L)
                        put("isDeleted", false)
                    },
                    JSONObject().apply {
                        put("albumUuid", "alb-1")
                        put("parentUuid", JSONObject.NULL)
                        put("name", "Album1")
                        put("createdAtMs", 10L)
                        put("updatedAtMs", 200L)
                        put("isDeleted", false)
                    },
                    JSONObject().apply {
                        put("albumUuid", "cyc-a")
                        put("parentUuid", "cyc-c")
                        put("name", "CycA")
                        put("createdAtMs", 10L)
                        put("updatedAtMs", 200L)
                        put("isDeleted", false)
                    },
                    JSONObject().apply {
                        put("albumUuid", "cyc-b")
                        put("parentUuid", "cyc-a")
                        put("name", "CycB")
                        put("createdAtMs", 10L)
                        put("updatedAtMs", 200L)
                        put("isDeleted", false)
                    },
                    JSONObject().apply {
                        put("albumUuid", "cyc-c")
                        put("parentUuid", "cyc-b")
                        put("name", "CycC")
                        put("createdAtMs", 10L)
                        put("updatedAtMs", 200L)
                        put("isDeleted", false)
                    },
                ).joinToString("") { it.toString() + "\n" },
            ),
        )

        val result = PortableArchiveImporter(db, isLite = false).mergeFromStream(
            inputStream = ByteArrayInputStream(archiveBytes),
        )
        assertTrue("Merge failed: ${result.errorMessage}", result.success)

        val postA1 = db.customAlbumDao().getAlbumByUuid("alb-1")!!
        val postA2 = db.customAlbumDao().getAlbumByUuid("alb-2")!!
        assertNull("alb-1 must become root after inversion", postA1.parentId)
        assertEquals("alb-2 must point to alb-1 after inversion", postA1.albumId, postA2.parentId)

        // True cycle cyc-a -> cyc-c -> cyc-b -> cyc-a must be broken cleanly (no cycle in DB)
        val cycA = db.customAlbumDao().getAlbumByUuid("cyc-a")!!
        val cycB = db.customAlbumDao().getAlbumByUuid("cyc-b")!!
        val cycC = db.customAlbumDao().getAlbumByUuid("cyc-c")!!
        assertNull("True cycle entry cyc-a must be detached", cycA.parentId)
        assertEquals(cycA.albumId, cycB.parentId)
        assertEquals(cycB.albumId, cycC.parentId)
    }

    @Test
    fun activeTagRenameCollision_preservesNewerConflictingTagAndRefs_withoutReplaceDeletion() = runBlocking {
        val photo1 = "/storage/emulated/0/DCIM/coll_p1.jpg"
        val photo2 = "/storage/emulated/0/DCIM/coll_p2.jpg"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = photo1,
                    fileName = "coll_p1.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 100L,
                    modifiedAtMs = 100L,
                    parentPath = "/storage/emulated/0/DCIM",
                    fileSize = 10L,
                ),
                MediaEntity(
                    filePath = photo2,
                    fileName = "coll_p2.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 200L,
                    modifiedAtMs = 200L,
                    parentPath = "/storage/emulated/0/DCIM",
                    fileSize = 20L,
                ),
            ),
        )
        val t1Id = db.userTagDao().insertTag(
            UserTagEntity(
                name = "Alpha",
                normalizedName = "alpha",
                createdAtMs = 10L,
                updatedAtMs = 100L,
                tagUuid = "tag-1",
                isDeleted = false,
            ),
        )
        val t2Id = db.userTagDao().insertTag(
            UserTagEntity(
                name = "Beta",
                normalizedName = "beta",
                createdAtMs = 20L,
                updatedAtMs = 500L,
                tagUuid = "tag-2",
                isDeleted = false,
            ),
        )
        db.userTagDao().insertRefs(
            listOf(
                MediaTagRefEntity(photo1, t1Id, 100L),
                MediaTagRefEntity(photo2, t2Id, 500L),
            ),
        )

        // Phone A renames tag-1 -> Beta at ts=200 (< tag-2's ts=500)
        val archiveBytes = buildArchiveZip(
            mapOf(
                ".localalbum/snapshots/v_1/user_tags.ndjson" to listOf(
                    JSONObject().apply {
                        put("tagId", 1L)
                        put("tagUuid", "tag-1")
                        put("name", "Beta")
                        put("normalizedName", "beta")
                        put("createdAtMs", 10L)
                        put("updatedAtMs", 200L)
                        put("isDeleted", false)
                    },
                ).joinToString("") { it.toString() + "\n" },
            ),
        )

        val result = PortableArchiveImporter(db, isLite = false).mergeFromStream(
            inputStream = ByteArrayInputStream(archiveBytes),
        )
        assertTrue("Merge failed: ${result.errorMessage}", result.success)

        // Newer active tag-2 (Beta, ts=500) and its media_tag_refs MUST NOT be deleted by REPLACE
        val postT1 = db.userTagDao().getByUuid("tag-1")
        val postT2 = db.userTagDao().getByUuid("tag-2")
        assertNotNull("tag-1 must remain intact", postT1)
        assertNotNull("Newer active tag-2 must NOT be silently deleted", postT2)
        assertFalse(postT2!!.isDeleted)
        assertEquals("Beta", postT2.name)
        assertEquals("beta", postT2.normalizedName)
        assertEquals("alpha", postT1!!.normalizedName)

        val tagNames = db.userTagDao().getTagNamesByFilePaths(listOf(photo1, photo2))
        assertEquals(listOf("Alpha"), tagNames.filter { it.filePath == photo1 }.map { it.tagName })
        assertEquals(listOf("Beta"), tagNames.filter { it.filePath == photo2 }.map { it.tagName })
    }

    @Test
    fun activeTagRenameCollision_newerIncomingWins_migratesRefsCleanlyWithoutOrphans() = runBlocking {
        val photo1 = "/storage/emulated/0/DCIM/win_p1.jpg"
        val photo2 = "/storage/emulated/0/DCIM/win_p2.jpg"
        val photo3 = "/storage/emulated/0/DCIM/win_p3.jpg"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(photo1, "win_p1.jpg", MediaType.IMAGE, 100L, 100L, parentPath = "/storage/emulated/0/DCIM", fileSize = 10L),
                MediaEntity(photo2, "win_p2.jpg", MediaType.IMAGE, 200L, 200L, parentPath = "/storage/emulated/0/DCIM", fileSize = 20L),
                MediaEntity(photo3, "win_p3.jpg", MediaType.IMAGE, 300L, 300L, parentPath = "/storage/emulated/0/DCIM", fileSize = 30L),
            ),
        )
        val t1Id = db.userTagDao().insertTag(
            UserTagEntity(name = "Alpha", normalizedName = "alpha", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-1"),
        )
        val t2Id = db.userTagDao().insertTag(
            UserTagEntity(name = "Beta", normalizedName = "beta", createdAtMs = 20L, updatedAtMs = 500L, tagUuid = "tag-2"),
        )
        db.userTagDao().insertRefs(
            listOf(
                MediaTagRefEntity(photo1, t1Id, 100L),
                MediaTagRefEntity(photo2, t2Id, 500L),
            ),
        )

        // Phone A renames tag-1 -> Beta at ts=700 (> tag-2's ts=500), and archive also carries a ref to tag-2 on photo3
        val archiveBytes = buildArchiveZip(
            mapOf(
                ".localalbum/snapshots/v_1/user_tags.ndjson" to listOf(
                    JSONObject().apply {
                        put("tagId", 1L)
                        put("tagUuid", "tag-1")
                        put("name", "Beta")
                        put("normalizedName", "beta")
                        put("createdAtMs", 10L)
                        put("updatedAtMs", 700L)
                        put("isDeleted", false)
                    },
                    JSONObject().apply {
                        put("tagId", 2L)
                        put("tagUuid", "tag-2")
                        put("name", "Beta")
                        put("normalizedName", "beta")
                        put("createdAtMs", 20L)
                        put("updatedAtMs", 500L)
                        put("isDeleted", false)
                    },
                ).joinToString("") { it.toString() + "\n" },
                ".localalbum/snapshots/v_1/media_tag_refs.ndjson" to listOf(
                    JSONObject().apply {
                        put("filePath", photo3)
                        put("tagId", 2L)
                        put("tagUuid", "tag-2")
                        put("createdAtMs", 550L)
                    },
                ).joinToString("") { it.toString() + "\n" },
            ),
        )

        val result = PortableArchiveImporter(db, isLite = false).mergeFromStream(
            inputStream = ByteArrayInputStream(archiveBytes),
        )
        assertTrue("Merge failed: ${result.errorMessage}", result.success)

        val activeBeta = db.userTagDao().getByNormalizedName("beta")
        assertNotNull(activeBeta)
        assertEquals("tag-1", activeBeta!!.tagUuid)
        assertEquals("Beta", activeBeta.name)

        // No orphaned refs: photo1, photo2 (migrated from tag-2), and photo3 (from archive tag-2 ref) all resolve to activeBeta
        val pairs = db.userTagDao().getTagPairsForFiles(listOf(photo1, photo2, photo3))
        assertEquals(3, pairs.size)
        assertTrue(pairs.all { it.tagId == activeBeta.tagId })
        val tagNames = db.userTagDao().getTagNamesByFilePaths(listOf(photo1, photo2, photo3))
        assertEquals(listOf("Beta"), tagNames.filter { it.filePath == photo1 }.map { it.tagName })
        assertEquals(listOf("Beta"), tagNames.filter { it.filePath == photo2 }.map { it.tagName })
        assertEquals(listOf("Beta"), tagNames.filter { it.filePath == photo3 }.map { it.tagName })
    }

    @Test
    fun distinctUuidNewTagCollidingWithExistingActiveTag_thenExistingRenamed_preservesBothTagsAndRefs() = runBlocking {
        val photo1 = "/storage/emulated/0/DCIM/hijack_p1.jpg"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(photo1, "hijack_p1.jpg", MediaType.IMAGE, 100L, 100L, parentPath = "/storage/emulated/0/DCIM", fileSize = 10L),
            ),
        )
        db.userTagDao().insertTag(
            UserTagEntity(name = "Beta", normalizedName = "beta", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-2"),
        )

        // Archive has tag-3 ("Beta", ts=200) before tag-2 ("Gamma", ts=300), plus media_tag_refs for tag-3 on photo1
        val archiveBytes = buildArchiveZip(
            mapOf(
                ".localalbum/snapshots/v_1/user_tags.ndjson" to listOf(
                    JSONObject().apply {
                        put("tagId", 10L)
                        put("tagUuid", "tag-3")
                        put("name", "Beta")
                        put("normalizedName", "beta")
                        put("createdAtMs", 200L)
                        put("updatedAtMs", 200L)
                        put("isDeleted", false)
                    },
                    JSONObject().apply {
                        put("tagId", 2L)
                        put("tagUuid", "tag-2")
                        put("name", "Gamma")
                        put("normalizedName", "gamma")
                        put("createdAtMs", 10L)
                        put("updatedAtMs", 300L)
                        put("isDeleted", false)
                    },
                ).joinToString("") { it.toString() + "\n" },
                ".localalbum/snapshots/v_1/media_tag_refs.ndjson" to listOf(
                    JSONObject().apply {
                        put("filePath", photo1)
                        put("tagId", 10L)
                        put("tagUuid", "tag-3")
                        put("createdAtMs", 200L)
                    },
                ).joinToString("") { it.toString() + "\n" },
            ),
        )

        val result = PortableArchiveImporter(db, isLite = false).mergeFromStream(
            inputStream = ByteArrayInputStream(archiveBytes),
        )
        assertTrue("Merge failed: ${result.errorMessage}", result.success)

        val tag3 = db.userTagDao().getByUuid("tag-3")
        val tag2 = db.userTagDao().getByUuid("tag-2")
        assertNotNull("tag-3 (Beta) must survive", tag3)
        assertNotNull("tag-2 (Gamma) must survive", tag2)
        assertFalse(tag3!!.isDeleted)
        assertFalse(tag2!!.isDeleted)
        assertEquals("Beta", tag3.name)
        assertEquals("beta", tag3.normalizedName)
        assertEquals("Gamma", tag2.name)
        assertEquals("gamma", tag2.normalizedName)
        assertTrue("Distinct UUIDs must have distinct tagIds", tag3.tagId != tag2.tagId)

        val p1Tags = db.userTagDao().getTagNamesByFilePaths(listOf(photo1)).map { it.tagName }
        assertEquals(listOf("Beta"), p1Tags)
    }

    @Test
    fun equalTimestampNewTagCollision_isOrderIndependent_deterministicUuidTieBreak() = runBlocking {
        suspend fun runOrder(tag1First: Boolean): String {
            val freshDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
                .setQueryExecutor(Runnable::run)
                .setTransactionExecutor(Runnable::run)
                .allowMainThreadQueries()
                .build()
            try {
                freshDb.userTagDao().insertTag(
                    UserTagEntity(name = "Alpha", normalizedName = "alpha", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-1"),
                )
                val row1 = JSONObject().apply {
                    put("tagId", 1L); put("tagUuid", "tag-1"); put("name", "Beta"); put("normalizedName", "beta")
                    put("createdAtMs", 10L); put("updatedAtMs", 600L); put("isDeleted", false)
                }
                val row2 = JSONObject().apply {
                    put("tagId", 2L); put("tagUuid", "tag-2"); put("name", "Beta"); put("normalizedName", "beta")
                    put("createdAtMs", 20L); put("updatedAtMs", 600L); put("isDeleted", false)
                }
                val rows = if (tag1First) listOf(row1, row2) else listOf(row2, row1)
                val archiveBytes = buildArchiveZip(
                    mapOf(".localalbum/snapshots/v_1/user_tags.ndjson" to rows.joinToString("") { it.toString() + "\n" }),
                )
                val res = PortableArchiveImporter(freshDb, isLite = false).mergeFromStream(ByteArrayInputStream(archiveBytes))
                assertTrue("Merge failed: ${res.errorMessage}", res.success)
                return freshDb.userTagDao().getByNormalizedName("beta")!!.tagUuid
            } finally {
                freshDb.close()
            }
        }

        assertEquals("tag-2", runOrder(tag1First = true))
        assertEquals("tag-2", runOrder(tag1First = false))
    }

    private fun buildArchiveZip(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, text) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(text.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
