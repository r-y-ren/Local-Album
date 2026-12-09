package com.renyxin.localalbum.core.portable

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.exifinterface.media.ExifInterface
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.QualityProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExternalMobileFallbackScannerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var db: AppDatabase
    private lateinit var registry: StorageBackendRegistry
    private lateinit var prefsScope: CoroutineScope
    private lateinit var prefsStore: ExternalVolumePreferencesStore
    private lateinit var syncEngine: PortableSnapshotSyncEngine
    private lateinit var capabilityRegistry: CapabilityRegistryV2

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        registry = StorageBackendRegistry()
        prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsFile = File(tempFolder.newFolder("prefs"), "ext.preferences_pb")
        prefsStore = ExternalVolumePreferencesStore(
            PreferenceDataStoreFactory.create(scope = prefsScope, produceFile = { prefsFile }),
        )
        syncEngine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = MediaDeletionCoordinator(db, "full"),
            prefsStore = prefsStore,
            isLite = false,
        )
        AnalysisBitmapResolver.initialize(
            mediaDao = db.mediaDao(),
            thumbnailCacheDao = db.thumbnailCacheDao(),
            backendRegistry = registry,
        )
        capabilityRegistry = buildFakeCapabilities()
    }

    @After
    fun tearDown() {
        AnalysisBitmapResolver.resetForTest()
        db.close()
        prefsScope.cancel()
    }

    private fun buildFakeCapabilities(): CapabilityRegistryV2 {
        val reg = CapabilityRegistryV2()
        reg.registerSlot(
            CapabilitySlot("face", "Face", "", FaceProvider::class, "fake:face"),
        )
        reg.registerProvider(
            "face",
            "fake:face",
            object : FaceProvider {
                override val providerId = "fake:face"
                override val displayName = "FakeFace"
                override val embeddingDim = 4
                override suspend fun detectFaces(file: File) = listOf(
                    FaceProvider.DetectedFace(
                        box = RectF(0.1f, 0.2f, 0.5f, 0.7f),
                        embedding = floatArrayOf(1f, 0f, 0f, 0f),
                    ),
                )
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        reg.registerSlot(
            CapabilitySlot("semantic", "Semantic", "", SemanticEmbedProvider::class, "fake:sem"),
        )
        reg.registerProvider(
            "semantic",
            "fake:sem",
            object : SemanticEmbedProvider {
                override val providerId = "fake:sem"
                override val modelId = "fake-clip"
                override val modelVersion = 1
                override val displayName = "FakeSem"
                override val embeddingDim = 4
                override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) =
                    floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
                override suspend fun embedText(query: String) = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        reg.registerSlot(
            CapabilitySlot("scene", "Scene", "", SceneProvider::class, "fake:scene"),
        )
        reg.registerProvider(
            "scene",
            "fake:scene",
            object : SceneProvider {
                override val providerId = "fake:scene"
                override val displayName = "FakeScene"
                override val labels = listOf("landscape")
                override suspend fun classify(file: File) = SceneProvider.SceneResult(
                    topLabel = "landscape",
                    confidence = 0.9f,
                    mediaDomain = "photo",
                    aiLabels = listOf("mountain", "sunset"),
                )
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        reg.registerSlot(
            CapabilitySlot("quality", "Quality", "", QualityProvider::class, "fake:qual"),
        )
        reg.registerProvider(
            "quality",
            "fake:qual",
            object : QualityProvider {
                override val providerId = "fake:qual"
                override val displayName = "FakeQuality"
                override suspend fun assess(file: File) =
                    QualityProvider.QualityResult(0.88f, 0.9f, 0.85f, 0.8f, 0.9f, false)
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        reg.registerSlot(
            CapabilitySlot("ocr", "OCR", "", OcrProvider::class, "fake:ocr"),
        )
        reg.registerProvider(
            "ocr",
            "fake:ocr",
            object : OcrProvider {
                override val providerId = "fake:ocr"
                override val displayName = "FakeOCR"
                override suspend fun recognize(file: File) = OcrProvider.OcrResult("HELLO WORLD")
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        return reg
    }

    @Test
    fun manualFallback_blocksReadOnlyAndActiveLease_writesWebpThumbsAndMobileFallbackPatch_neverTouchesSnapshots() = runBlocking {
        val libId = "ext-fallback-1"
        val rootDir = tempFolder.newFolder("ext_root")
        val imgFile = File(rootDir, "DCIM/photo_1.jpg").apply { parentFile!!.mkdirs() }
        val bmp = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        FileOutputStream(imgFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()

        val fpHead = imgFile.inputStream().use { MediaLocator.computeFingerprintHead(it) }
        val relPath = "DCIM/photo_1.jpg"
        val mediaKey = MediaLocator.computeMediaKey(libId, relPath, imgFile.length(), fpHead)
        val extPath = MediaLocator.toExternalPath(libId, relPath)

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "T7",
                transportKind = LibraryVolumeEntity.TRANSPORT_LOCAL,
                localRootPath = rootDir.absolutePath,
                isOnline = true,
            ),
        )
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = extPath,
                    fileName = "photo_1.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 5_000L,
                    modifiedAtMs = 5_000L,
                    parentPath = "ext://$libId/DCIM",
                    fileSize = imgFile.length(),
                    fingerprintHead = fpHead,
                    libraryId = libId,
                    relativePath = relPath,
                    mediaKey = mediaKey,
                    isOnline = true,
                    syncTier = "LOCAL",
                ),
            ),
        )

        val scanner = ExternalMobileFallbackScanner(
            context = context,
            database = db,
            storageBackendRegistry = registry,
            capabilityRegistry = capabilityRegistry,
            prefsStore = prefsStore,
            syncEngineSupplier = { syncEngine },
            clockMs = { 50_000L },
        )

        // 1. Fail closed on read-only backend
        registry.register(LocalStorageBackend(libId, rootDir, initialWritable = false))
        val roOutcome = scanner.runManualFallback(libId)
        assertFalse(roOutcome.success)
        assertTrue(roOutcome.deniedReadOnly)

        // 2. Skip while PC scan.lease.json is active
        val writableBackend = LocalStorageBackend(libId, rootDir, initialWritable = true)
        registry.register(writableBackend)
        val leaseFile = File(rootDir, PortableLibraryProbe.SCAN_LEASE_JSON_REL).apply { parentFile!!.mkdirs() }
        leaseFile.writeText(
            """{"ownerDeviceId":"pc-1","ownerName":"PC","heartbeatAtMs":49000,"leaseExpiresAtMs":100000,"processedCount":5,"totalCount":10}""",
        )
        val leaseOutcome = scanner.runManualFallback(libId)
        assertFalse(leaseOutcome.success)
        assertTrue(leaseOutcome.skippedActiveLease)

        // 3. Remove active lease -> manual fallback succeeds
        leaseFile.delete()
        val outcome = scanner.runManualFallback(libId)
        assertTrue("Expected fallback success, got $outcome", outcome.success)
        assertEquals(1, outcome.processedCount)
        assertNotNull(outcome.patchRelPath)

        // Verify snapshots/ untouched
        assertFalse(File(rootDir, ".localalbum/snapshots").exists())

        // Verify WebP thumbs written
        assertTrue(File(rootDir, MediaLocator.thumbRelPath("grid", mediaKey)).isFile)
        assertTrue(File(rootDir, MediaLocator.thumbRelPath("preview", mediaKey)).isFile)
        val expectedFaceKey = MediaLocator.computeFaceKey(mediaKey, 0.1f, 0.2f, 0.5f, 0.7f)
        assertTrue(File(rootDir, MediaLocator.thumbRelPath("faces", expectedFaceKey)).isFile)

        // Verify patch ZIP tier = MOBILE_FALLBACK
        val patchZipFile = File(rootDir, outcome.patchRelPath!!)
        assertTrue(patchZipFile.isFile)
        ZipFile(patchZipFile).use { zip ->
            val manifestText = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText()
            assertTrue(manifestText.contains("MOBILE_FALLBACK"))
        }

        // Verify synced into Room DB
        val updatedMedia = db.mediaDao().getByFilePathLight(extPath)!!
        assertEquals("MOBILE_FALLBACK", updatedMedia.syncTier)
        assertEquals("landscape", updatedMedia.sceneType)
        assertEquals("HELLO WORLD", updatedMedia.ocrText)
        assertEquals(expectedFaceKey, db.faceDao().getByFilePath(extPath).single().faceKey)
        val semProvider = capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic")!!
        val expectedSpace = SemanticVectorSpace.from(semProvider).spaceId
        assertNotNull(db.embeddingDao().getByFilePathInSpace(extPath, expectedSpace))
    }

    @Test
    fun manualFallback_discoversUnindexedExternalFilesFromStorageBackend_skipsNomediaAndLocalalbum_andSyncsIntoRoom() = runBlocking {
        val libId = "unindexed-fallback-1"
        val rootDir = tempFolder.newFolder("unindexed_root")

        fun writeJpeg(relPath: String, color: Int): File {
            val f = File(rootDir, relPath).apply { parentFile!!.mkdirs() }
            val bmp = Bitmap.createBitmap(240, 180, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            bmp.recycle()
            return f
        }

        val img1 = writeJpeg("DCIM/unindexed_1.jpg", Color.RED)
        ExifInterface(img1.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "37/1,46/1,2999/100")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "122/1,25/1,984/100")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "W")
            saveAttributes()
        }
        val img2 = writeJpeg("Trips/unindexed_2.jpg", Color.GREEN)
        // Must be skipped: .nomedia directory and .localalbum directory
        writeJpeg("PrivateNomedia/hidden.jpg", Color.BLACK)
        File(rootDir, "PrivateNomedia/.nomedia").writeText("")
        writeJpeg(".localalbum/ignored_thumb.jpg", Color.GRAY)

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "Unindexed USB",
                transportKind = LibraryVolumeEntity.TRANSPORT_LOCAL,
                localRootPath = rootDir.absolutePath,
                isOnline = true,
            ),
        )
        // Zero pre-seeded media_items rows in Room!
        assertEquals(0, db.mediaDao().getCount())

        val writableBackend = LocalStorageBackend(libId, rootDir, initialWritable = true)
        registry.register(writableBackend)

        val scanner = ExternalMobileFallbackScanner(
            context = context,
            database = db,
            storageBackendRegistry = registry,
            capabilityRegistry = capabilityRegistry,
            prefsStore = prefsStore,
            syncEngineSupplier = { syncEngine },
            clockMs = { 60_000L },
        )

        val outcome = scanner.runManualFallback(libId)
        assertTrue("Expected fallback success on unindexed directory, got $outcome", outcome.success)
        assertEquals(2, outcome.processedCount)
        assertNotNull(outcome.patchRelPath)

        val extPath1 = MediaLocator.toExternalPath(libId, "DCIM/unindexed_1.jpg")
        val extPath2 = MediaLocator.toExternalPath(libId, "Trips/unindexed_2.jpg")
        val skippedNomedia = MediaLocator.toExternalPath(libId, "PrivateNomedia/hidden.jpg")
        val skippedLocalalbum = MediaLocator.toExternalPath(libId, ".localalbum/ignored_thumb.jpg")

        val fpHead1 = img1.inputStream().use { MediaLocator.computeFingerprintHead(it) }
        val mk1 = MediaLocator.computeMediaKey(libId, "DCIM/unindexed_1.jpg", img1.length(), fpHead1)
        val fpHead2 = img2.inputStream().use { MediaLocator.computeFingerprintHead(it) }
        val mk2 = MediaLocator.computeMediaKey(libId, "Trips/unindexed_2.jpg", img2.length(), fpHead2)

        assertTrue(File(rootDir, MediaLocator.thumbRelPath("grid", mk1)).isFile)
        assertTrue(File(rootDir, MediaLocator.thumbRelPath("preview", mk1)).isFile)
        assertTrue(File(rootDir, MediaLocator.thumbRelPath("grid", mk2)).isFile)
        assertTrue(File(rootDir, outcome.patchRelPath!!).isFile)

        val row1 = db.mediaDao().getByFilePathLight(extPath1)
        val row2 = db.mediaDao().getByFilePathLight(extPath2)
        assertNotNull(row1)
        assertNotNull(row2)
        assertEquals("MOBILE_FALLBACK", row1!!.syncTier)
        assertEquals("MOBILE_FALLBACK", row2!!.syncTier)
        assertEquals(mk1, row1.mediaKey)
        assertEquals(mk2, row2.mediaKey)
        assertEquals("HELLO WORLD", row1.ocrText)
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, row1.orientation)
        assertNotNull(row1.latitude)
        assertNotNull(row1.longitude)
        assertEquals(37.775, row1.latitude!!, 0.01)
        assertEquals(-122.419, row1.longitude!!, 0.01)
        ZipFile(File(rootDir, outcome.patchRelPath!!)).use { zip ->
            val mediaNdjson = zip.getInputStream(zip.getEntry("media.ndjson")).bufferedReader().readText()
            val firstObj = JSONObject(mediaNdjson.lineSequence().first { it.isNotBlank() })
            assertEquals(ExifInterface.ORIENTATION_ROTATE_90, firstObj.getInt("orientation"))
            assertEquals(37.775, firstObj.getDouble("latitude"), 0.01)
            assertEquals(-122.419, firstObj.getDouble("longitude"), 0.01)
        }
        assertEquals(null, db.mediaDao().getByFilePathLight(skippedNomedia))
        assertEquals(null, db.mediaDao().getByFilePathLight(skippedLocalalbum))
    }
}
