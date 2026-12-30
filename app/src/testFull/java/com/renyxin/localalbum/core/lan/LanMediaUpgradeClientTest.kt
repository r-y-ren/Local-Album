package com.renyxin.localalbum.core.lan

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.ExactPagedVectorIndex
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.repo.SettingsRepository
import com.renyxin.localalbum.data.worker.LanUpgradeWorker
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeLanUpgradeServer
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.RecordingWorkManagerHelper
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.vm.SettingsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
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
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK], application = Application::class)
class LanMediaUpgradeClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Application
    private lateinit var db: AppDatabase
    private lateinit var server: FakeLanUpgradeServer
    private lateinit var companionRegistry: TextCompanionRegistry
    private lateinit var modelsRoot: File
    private lateinit var workManagerHelper: RecordingWorkManagerHelper

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        server = FakeLanUpgradeServer()
        modelsRoot = tempFolder.newFolder("models")
        companionRegistry = TextCompanionRegistry(
            modelsRootDir = modelsRoot,
            sessionFactory = fakeCompanionSessionFactory(),
            zipValidator = ZipModelSecurityValidator(),
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = staticOnnxVerifier()),
            tempStagingRootDir = tempFolder.newFolder("companion_staging"),
        )
        workManagerHelper = RecordingWorkManagerHelper()
        CompactQuantizedVectorIndex.invalidate()
        LanUpgradeWorker.testClientProvider = null
    }

    @After
    fun tearDown() {
        LanUpgradeWorker.testClientProvider = null
        workManagerHelper.close(context)
        CompactQuantizedVectorIndex.invalidate()
        runCatching { server.close() }
        db.close()
    }

    @Test
    fun `downloads valid text_package zip into filesDir models and rejects malformed zip safely`() = runBlocking {
        val validZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("valid_companion.zip"),
            providerId = "imported:semantic:pc_siglip2",
            modelId = "siglip2-base",
            displayName = "PC SigLIP2",
            tokenizerType = "sentencepiece",
            embeddingDim = 4,
            maxSeqLen = 16,
            pooling = "eos",
            includeTokenTypeIds = false,
            outputRank = 3,
        )
        val validSpaceId = SemanticVectorSpace(
            providerId = "imported:semantic:pc_siglip2",
            modelId = "siglip2-base",
            modelVersion = 1,
            dimension = 4,
        ).spaceId
        server.activeSpaceId = validSpaceId
        server.registerTextPackage(validSpaceId, validZip.readBytes())

        val badSpaceId = "sem:malicious_bad_zip"
        val badZip = ModelImportTestFixtures.createZipSlipPackage(
            targetFile = tempFolder.newFile("zip_slip.zip"),
        )
        server.registerTextPackage(badSpaceId, badZip.readBytes())

        val cacheDir = tempFolder.newFolder("lan_cache")
        val client = LanMediaUpgradeClient(
            context = context,
            database = db,
            textCompanionRegistry = companionRegistry,
            tempCacheDir = cacheDir,
        )

        val caps = client.fetchCapabilities(server.baseUrl)
        val (installed, failed) = client.syncTextCompanions(server.baseUrl, caps)

        assertTrue("Valid space should install: $installed", validSpaceId in installed)
        assertTrue("Malformed Zip Slip package should fail cleanly: $failed", badSpaceId in failed)
        assertTrue(companionRegistry.hasSpace(validSpaceId))
        assertFalse(companionRegistry.hasSpace(badSpaceId))
        assertTrue(File(modelsRoot, "$validSpaceId/manifest.json").isFile)
        assertTrue("Temp zip files must be deleted in finally", cacheDir.listFiles().orEmpty().isEmpty())

        // Existing valid companion remains intact and functional for query embedding
        val queryVec = companionRegistry.embedQuery(validSpaceId, "hello")
        assertNotNull(queryVec)
        assertEquals(4, queryVec!!.size)
    }

    @Test
    fun `image upgrade commits embeddings, verbatim faceKey, FTS without polluting ocrText, and invalidates vector index`() = runBlocking {
        val imgFile = tempFolder.newFile("photo1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6)) }
        val media = insertLocalMedia(imgFile, MediaType.IMAGE)

        val initialSpaceId = server.activeSpaceId
        // Seed an old LOCAL embedding and run CompactQuantizedVectorIndex search so cache warms up
        db.embeddingDao().insertEmbedding(
            MediaEmbedding(
                filePath = media.filePath,
                embedding = "",
                modelVersion = 1,
                embeddingBlob = EmbeddingCodec.encode(floatArrayOf(0f, 1f, 0f, 0f)),
                providerId = server.semanticProviderId,
                modelId = server.semanticModelId,
                dimension = 4,
                spaceId = initialSpaceId,
                syncTier = "LOCAL",
            ),
        )
        val vectorIndex = CompactQuantizedVectorIndex(
            embeddingDao = db.embeddingDao(),
            fallback = ExactPagedVectorIndex(
                embeddingDao = db.embeddingDao(),
                decode = { emb -> EmbeddingCodec.decode(emb.embeddingBlob!!) },
                cosineSimilarity = { a, b ->
                    var dot = 0.0
                    for (i in a.indices) dot += (a[i] * b[i]).toDouble()
                    dot.toFloat()
                },
                videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
            ),
            videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
        )
        val beforeSearch = vectorIndex.search(
            spaceId = initialSpaceId,
            queryVector = floatArrayOf(1f, 0f, 0f, 0f),
            topK = 5,
            minSimilarity = 0.8f,
        )
        assertTrue("Before PC upgrade, [0,1,0,0] should not match [1,0,0,0]", beforeSearch.results.isEmpty())

        val verbatimFaceKey = "a".repeat(64)
        server.imageUpgradeHandler = { req ->
            JSONObject().apply {
                put(
                    "embeddings",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("spaceId", initialSpaceId)
                                put("providerId", server.semanticProviderId)
                                put("modelId", server.semanticModelId)
                                put("modelVersion", 1)
                                put("dimension", 4)
                                put("codecId", "float32-le")
                                put("formatVersion", 1)
                                put("vector", JSONArray(listOf(1.0, 0.0, 0.0, 0.0)))
                                put("syncTier", "PC_HIGH")
                            },
                        )
                    },
                )
                put("ocrText", "ReceiptTotal42")
                put("vlmSummary", "Golden sunset mountain harbor")
                put("aiLabels", JSONArray(listOf("sunset", "harbor")))
                put("sceneType", "sunset")
                put("mediaDomain", "photo")
                put("qualityScore", 0.95)
                put(
                    "faces",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("boxLeft", 0.1)
                                put("boxTop", 0.1)
                                put("boxRight", 0.4)
                                put("boxBottom", 0.4)
                                put("embedding", JSONArray(listOf(1.0, 0.0, 0.0, 0.0)))
                                put("confidence", 0.99)
                                put("faceKey", verbatimFaceKey)
                            },
                        )
                        put(
                            JSONObject().apply {
                                put("boxLeft", 0.5)
                                put("boxTop", 0.1)
                                put("boxRight", 0.8)
                                put("boxBottom", 0.4)
                                put("embedding", JSONArray(listOf(0.0, 1.0, 0.0, 0.0)))
                                put("confidence", 0.92)
                            },
                        )
                    },
                )
                put("syncTier", "PC_HIGH")
            }
        }

        val client = LanMediaUpgradeClient(context = context, database = db, textCompanionRegistry = companionRegistry)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(1, summary.upgradedCount)
        assertEquals(0, summary.failedCount)

        val updated = db.mediaDao().getByFilePathLight(media.filePath)!!
        assertEquals("PC_HIGH", updated.syncTier)
        assertEquals("ReceiptTotal42", updated.ocrText)
        assertFalse("vlmSummary must NOT pollute MediaEntity.ocrText", updated.ocrText!!.contains("Golden"))
        assertEquals("sunset,harbor", updated.aiLabels)
        assertEquals("sunset", updated.sceneType)
        assertNotNull(updated.mediaKey)

        // VLM summary must be searchable via FTS
        val vlmHits = db.mediaDao().searchTopPathsByFts("Golden", 10)
        assertEquals(listOf(media.filePath), vlmHits)

        // Verbatim faceKey preserved; absent faceKey computed fallback
        val savedFaces = db.faceDao().getByFilePath(media.filePath).sortedBy { it.boxLeft }
        assertEquals(2, savedFaces.size)
        assertEquals(verbatimFaceKey, savedFaces[0].faceKey)
        assertEquals(
            MediaLocator.computeFaceKey(updated.mediaKey!!, 0.5f, 0.1f, 0.8f, 0.4f),
            savedFaces[1].faceKey,
        )

        // CompactQuantizedVectorIndex must have been invalidated after commit
        val afterSearch = vectorIndex.search(
            spaceId = initialSpaceId,
            queryVector = floatArrayOf(1f, 0f, 0f, 0f),
            topK = 5,
            minSimilarity = 0.8f,
        )
        assertEquals(1, afterSearch.results.size)
        assertEquals(media.filePath, afterSearch.results.first().filePath)
    }

    @Test
    fun `chunked video upgrade commits segments, feature_store markers, FTS asr_vlm, and recovers from 404 expired session`() = runBlocking {
        val videoBytes = ByteArray(1100) { idx -> (idx % 251).toByte() }
        val videoFile = tempFolder.newFile("clip.mp4").apply { writeBytes(videoBytes) }
        val media = insertLocalMedia(videoFile, MediaType.VIDEO)

        // Pre-seed an older segment embedding in the same space to confirm replacement
        val spaceId = server.activeSpaceId
        db.videoSegmentEmbeddingDao().insertAll(
            listOf(
                com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity(
                    filePath = media.filePath,
                    spaceId = spaceId,
                    segmentIndex = 99,
                    startMs = 99_000L,
                    endMs = 100_000L,
                    embeddingBlob = EmbeddingCodec.encode(floatArrayOf(0f, 0f, 0f, 1f)),
                    dimension = 4,
                    syncTier = "LOCAL",
                ),
            ),
        )
        // Seed an expired UPLOADED checkpoint to verify 404 recovery -> clear sessionId -> re-upload from offset 0
        db.lanUpgradeCheckpointDao().upsert(
            LanUpgradeCheckpointEntity(
                filePath = media.filePath,
                sessionId = "expired-session-id",
                mediaType = MediaType.VIDEO.name,
                stageMask = 0,
                status = LanMediaUpgradeClient.STATUS_UPLOADED,
                updatedAtMs = 100L,
            ),
        )

        var receivedVideoBytes: ByteArray? = null
        server.videoProcessHandler = { req ->
            receivedVideoBytes = req.assembledVideoBytes
            JSONObject().apply {
                put("sessionId", req.sessionId)
                put("syncTier", "PC_HIGH")
                put("faces", JSONArray())
                put(
                    "segmentEmbeddings",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("segmentIndex", 0)
                                put("startMs", 0L)
                                put("endMs", 4000L)
                                put("spaceId", spaceId)
                                put("vector", JSONArray(listOf(0.0, 1.0, 0.0, 0.0)))
                                put("dimension", 4)
                                put("codecId", "float32-le")
                                put("formatVersion", 1)
                                put("modelVersion", 1)
                                put("syncTier", "PC_HIGH")
                            },
                        )
                    },
                )
                put("asrText", "Subway announcement arriving")
                put("ocrText", "EXIT B2")
                put("vlmSummary", "Commuter train platform")
                put(
                    "featureStore",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("pluginId", "video:timeline_markers")
                                put("featureType", "timeline_markers")
                                put(
                                    "dataJson",
                                    JSONArray().apply {
                                        put(
                                            JSONObject().apply {
                                                put("timestampMs", 1500L)
                                                put("kind", "asr")
                                                put("label", "Subway announcement")
                                            },
                                        )
                                    }.toString(),
                                )
                                put("schemaJson", """{"type":"timeline_markers"}""")
                                put("modelVersion", 1)
                            },
                        )
                    },
                )
                put("aiLabels", JSONArray(listOf("train", "city")))
                put("sceneType", "city")
                put("mediaDomain", "photo")
                put("qualityScore", 0.88)
            }
        }

        val client = LanMediaUpgradeClient(
            context = context,
            database = db,
            textCompanionRegistry = companionRegistry,
            chunkSizeBytes = 400, // forces 3 chunks (400 + 400 + 300)
        )
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)
        assertEquals(0, summary.failedCount)

        // First /process call with expired-session-id returned 404, then 3 upload chunks, then /process succeeded
        val processCalls = server.recordedRequests.filter { it.path == "/api/lan/v1/upgrade/video/process" }
        val uploadCalls = server.recordedRequests.filter { it.path == "/api/lan/v1/upgrade/video/upload" }
        assertEquals(2, processCalls.size)
        assertEquals(3, uploadCalls.size)
        assertTrue(videoBytes.contentEquals(receivedVideoBytes))

        val segs = db.videoSegmentEmbeddingDao().getByFilePathInSpace(media.filePath, spaceId)
        assertEquals(1, segs.size)
        assertEquals(0, segs[0].segmentIndex)
        assertEquals("PC_HIGH", segs[0].syncTier)

        val markerFeature = db.featureStoreDao().getByFilePathAndPlugin(media.filePath, "video:timeline_markers")
        assertNotNull(markerFeature)
        assertTrue(markerFeature!!.dataJson.contains("Subway announcement"))

        val updatedMedia = db.mediaDao().getByFilePathLight(media.filePath)!!
        assertEquals("EXIT B2", updatedMedia.ocrText)
        assertFalse(updatedMedia.ocrText!!.contains("Subway"))
        assertFalse(updatedMedia.ocrText!!.contains("Commuter"))
        assertEquals("PC_HIGH", updatedMedia.syncTier)

        // Both ASR and VLM must be searchable via FTS
        assertEquals(listOf(media.filePath), db.mediaDao().searchTopPathsByFts("Subway", 10))
        assertEquals(listOf(media.filePath), db.mediaDao().searchTopPathsByFts("Commuter", 10))

        val cp = db.lanUpgradeCheckpointDao().get(media.filePath)!!
        assertEquals(LanMediaUpgradeClient.STATUS_COMPLETED, cp.status)
        assertNull(cp.sessionId)
    }

    @Test
    fun `mid-batch drop resumes via checkpoint without re-uploading completed items`() = runBlocking {
        val img1 = tempFolder.newFile("a_img1.jpg").apply { writeBytes(byteArrayOf(10, 20, 30)) }
        val img2 = tempFolder.newFile("b_img2.jpg").apply { writeBytes(byteArrayOf(40, 50, 60)) }
        val img3 = tempFolder.newFile("c_img3.jpg").apply { writeBytes(byteArrayOf(70, 80, 90)) }
        val m1 = insertLocalMedia(img1, MediaType.IMAGE)
        val m2 = insertLocalMedia(img2, MediaType.IMAGE)
        val m3 = insertLocalMedia(img3, MediaType.IMAGE)

        // First /capabilities is request 1, first /upgrade/image is request 2, second /upgrade/image is request 3 -> inject 503
        server.injectFailureOnRequestIndex(oneBasedIndex = 3, statusCode = 503, detail = "Wi-Fi dropped")

        val client = LanMediaUpgradeClient(context = context, database = db, textCompanionRegistry = companionRegistry)
        val firstRun = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(1, firstRun.upgradedCount)
        assertEquals(1, firstRun.failedCount)
        assertTrue(firstRun.hasMorePending)

        assertEquals("PC_HIGH", db.mediaDao().getByFilePathLight(m1.filePath)!!.syncTier)
        assertEquals("LOCAL", db.mediaDao().getByFilePathLight(m2.filePath)!!.syncTier)
        assertEquals("LOCAL", db.mediaDao().getByFilePathLight(m3.filePath)!!.syncTier)
        assertEquals(LanMediaUpgradeClient.STATUS_FAILED, db.lanUpgradeCheckpointDao().get(m2.filePath)!!.status)

        val uploadsBeforeResume = server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/image" }
        assertEquals(2, uploadsBeforeResume)

        // Recover network and resume
        server.clearFailureInjections()
        val secondRun = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(2, secondRun.upgradedCount)
        assertEquals(0, secondRun.failedCount)
        assertFalse(secondRun.hasMorePending)

        val uploadsTotal = server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/image" }
        // Only m2 and m3 were uploaded on resume (m1 was NOT re-uploaded)
        assertEquals(4, uploadsTotal)
        assertEquals("PC_HIGH", db.mediaDao().getByFilePathLight(m2.filePath)!!.syncTier)
        assertEquals("PC_HIGH", db.mediaDao().getByFilePathLight(m3.filePath)!!.syncTier)
    }

    @Test
    fun `iou inheritance preserves personName, HIDDEN status, cluster tags, majority tie-break, and skips iou below 0_5`() = runBlocking {
        val imgFile = tempFolder.newFile("group_faces.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val media = insertLocalMedia(imgFile, MediaType.IMAGE)

        val codec = FaceClusterer()
        val embVec = FloatArray(4) { i -> if (i == 0) 1f else 0f }
        val embVec2 = FloatArray(4) { i -> if (i == 1) 1f else 0f }
        val embVec3 = FloatArray(4) { i -> if (i == 2) 1f else 0f }
        val embVec4 = FloatArray(4) { i -> if (i == 3) 1f else 0f }

        // Seed 4 old faces:
        // 1) cid-alice (ACTIVE, "Alice", tag "家人") at [0.05, 0.05, 0.25, 0.25] -> IoU >= 0.5 with new [0.06, 0.06, 0.25, 0.25]
        // 2) cid-hidden (HIDDEN, "Bob") at [0.30, 0.05, 0.50, 0.25] -> IoU >= 0.5 with new [0.31, 0.06, 0.50, 0.25]
        // 3) cid-lowiou ("Charlie", tag "同事") at [0.55, 0.05, 0.75, 0.25] -> shifted box [0.68, 0.05, 0.88, 0.25] gives IoU < 0.5
        // 4) tie-break on two faces assigned to same new cluster:
        //    old-z (name "Zoe") vs old-a (name "Amy") with equal count & equal IoU -> old-a wins lexicographically!
        val cidAlice = "cid-alice"
        val uuidAlice = "clu-alice"
        val cidHidden = "cid-hidden"
        val uuidHidden = "clu-hidden"
        val cidLow = "cid-low"
        val uuidLow = "clu-low"
        val cidTieA = "old-a"
        val cidTieZ = "old-z"

        db.faceClusterDao().ensureActiveGeneration(1000L)
        db.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, cidAlice, "Alice", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = uuidAlice),
        )
        db.faceClusterTagDao().upsert(
            FaceClusterTagEntity(clusterUuid = uuidAlice, normalizedTag = "家人", tagName = "家人"),
        )
        db.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, cidHidden, "Bob", FaceClusterMetaEntity.STATUS_HIDDEN, "local", "local", clusterUuid = uuidHidden),
        )
        db.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, cidLow, "Charlie", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = uuidLow),
        )
        db.faceClusterTagDao().upsert(
            FaceClusterTagEntity(clusterUuid = uuidLow, normalizedTag = "同事", tagName = "同事"),
        )
        db.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, cidTieA, "Amy", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = "clu-old-a"),
        )
        db.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, cidTieZ, "Zoe", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = "clu-old-z"),
        )

        db.faceDao().insertFaces(
            listOf(
                FaceEntity(filePath = media.filePath, clusterId = cidAlice, clusterUuid = uuidAlice, personName = "Alice", embedding = codec.serializeEmbedding(embVec), boxLeft = 0.05f, boxTop = 0.05f, boxRight = 0.25f, boxBottom = 0.25f),
                FaceEntity(filePath = media.filePath, clusterId = cidHidden, clusterUuid = uuidHidden, personName = "Bob", embedding = codec.serializeEmbedding(embVec2), boxLeft = 0.30f, boxTop = 0.05f, boxRight = 0.50f, boxBottom = 0.25f),
                FaceEntity(filePath = media.filePath, clusterId = cidLow, clusterUuid = uuidLow, personName = "Charlie", embedding = codec.serializeEmbedding(embVec3), boxLeft = 0.55f, boxTop = 0.05f, boxRight = 0.75f, boxBottom = 0.25f),
                FaceEntity(filePath = media.filePath, clusterId = cidTieZ, clusterUuid = "clu-old-z", personName = "Zoe", embedding = codec.serializeEmbedding(embVec4), boxLeft = 0.05f, boxTop = 0.50f, boxRight = 0.25f, boxBottom = 0.70f),
                FaceEntity(filePath = media.filePath, clusterId = cidTieA, clusterUuid = "clu-old-a", personName = "Amy", embedding = codec.serializeEmbedding(embVec4), boxLeft = 0.30f, boxTop = 0.50f, boxRight = 0.50f, boxBottom = 0.70f),
            ),
        )

        server.imageUpgradeHandler = {
            JSONObject().apply {
                put("embeddings", JSONArray())
                put("aiLabels", JSONArray())
                put(
                    "faces",
                    JSONArray().apply {
                        // Matches cid-alice (IoU > 0.8)
                        put(faceJson(0.06, 0.06, 0.25, 0.25, listOf(1.0, 0.0, 0.0, 0.0)))
                        // Matches cid-hidden (IoU > 0.8)
                        put(faceJson(0.31, 0.06, 0.50, 0.25, listOf(0.0, 1.0, 0.0, 0.0)))
                        // Shifted relative to cid-low -> overlap width 0.07 -> IoU = (0.07*0.2)/(0.08 - 0.014) ~= 0.21 < 0.5
                        put(faceJson(0.68, 0.05, 0.88, 0.25, listOf(0.0, 0.0, 1.0, 0.0)))
                        // Two identical-embedding faces matching old-z and old-a with exact same box (IoU = 1.0 each) -> clustered together, old-a ("Amy") wins tie-break!
                        put(faceJson(0.05, 0.50, 0.25, 0.70, listOf(0.0, 0.0, 0.0, 1.0)))
                        put(faceJson(0.30, 0.50, 0.50, 0.70, listOf(0.0, 0.0, 0.0, 1.0)))
                    },
                )
                put("syncTier", "PC_HIGH")
            }
        }

        val client = LanMediaUpgradeClient(context = context, database = db, textCompanionRegistry = companionRegistry)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)

        val newFaces = db.faceDao().getByFilePath(media.filePath)
        assertEquals(5, newFaces.size)

        val aliceFace = newFaces.first { it.boxLeft in 0.055f..0.065f }
        assertNotNull(aliceFace.clusterId)
        assertEquals("Alice", db.faceClusterDao().latestPersonName(aliceFace.clusterId!!))
        assertEquals(FaceClusterMetaEntity.STATUS_ACTIVE, db.faceClusterDao().latestStatus(aliceFace.clusterId!!))
        val aliceUuid = db.faceClusterDao().latestClusterUuid(aliceFace.clusterId!!)!!
        val aliceTags = db.faceClusterTagDao().getActiveForCluster(aliceUuid).map { it.tagName }
        assertEquals(listOf("家人"), aliceTags)
        // Inherited name + tag must be searchable in FTS
        assertEquals(listOf(media.filePath), db.mediaDao().searchTopPathsByFts("Alice", 10))
        assertEquals(listOf(media.filePath), db.mediaDao().searchTopPathsByFts("家人", 10))

        val hiddenFace = newFaces.first { it.boxLeft in 0.305f..0.315f }
        assertEquals("Bob", db.faceClusterDao().latestPersonName(hiddenFace.clusterId!!))
        assertEquals(FaceClusterMetaEntity.STATUS_HIDDEN, db.faceClusterDao().latestStatus(hiddenFace.clusterId!!))

        val lowIouFace = newFaces.first { it.boxLeft > 0.65f }
        assertNull("IoU < 0.5 must NOT inherit personName", db.faceClusterDao().latestPersonName(lowIouFace.clusterId!!))
        val lowUuid = db.faceClusterDao().latestClusterUuid(lowIouFace.clusterId!!)!!
        assertTrue("IoU < 0.5 must NOT inherit tags", db.faceClusterTagDao().getActiveForCluster(lowUuid).isEmpty())

        val tieFace = newFaces.first { it.boxTop > 0.45f && it.boxLeft < 0.1f }
        assertEquals("Amy", db.faceClusterDao().latestPersonName(tieFace.clusterId!!))
    }

    @Test
    fun `lanUpgradeWorker enqueues KEEP and APPEND_OR_REPLACE with unmetered and charging constraints`() = runBlocking {
        workManagerHelper.install(context)

        LanUpgradeWorker.enqueue(
            context = context,
            serverBaseUrl = server.baseUrl,
            existingWorkPolicy = ExistingWorkPolicy.KEEP,
            requiresCharging = true,
            maxItemsPerBatch = 10,
        )

        val infos = workManagerHelper.getWorkInfosForUniqueWork(context, LanUpgradeWorker.UNIQUE_WORK_NAME)
        assertEquals(1, infos.size)
        val info = infos.first()
        assertEquals(WorkInfo.State.ENQUEUED, info.state)
        assertEquals(NetworkType.UNMETERED, info.constraints.requiredNetworkType)
        assertTrue(info.constraints.requiresCharging())

        // Test direct worker execution with injectable client & successor chaining when pending items remain
        val img1 = tempFolder.newFile("w1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val img2 = tempFolder.newFile("w2.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val m1 = insertLocalMedia(img1, MediaType.IMAGE)
        val m2 = insertLocalMedia(img2, MediaType.IMAGE)

        val client = LanMediaUpgradeClient(context = context, database = db, textCompanionRegistry = companionRegistry)
        LanUpgradeWorker.testClientProvider = { client }

        val worker = TestListenableWorkerBuilder<LanUpgradeWorker>(context)
            .setInputData(
                workDataOf(
                    LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl,
                    LanUpgradeWorker.KEY_MAX_ITEMS_PER_BATCH to 1,
                    LanUpgradeWorker.KEY_REQUIRES_CHARGING to true,
                ),
            )
            .build()

        val result = worker.doWork()
        assertTrue(result is androidx.work.ListenableWorker.Result.Success)
        assertEquals("PC_HIGH", db.mediaDao().getByFilePathLight(m1.filePath)!!.syncTier)
        assertEquals("LOCAL", db.mediaDao().getByFilePathLight(m2.filePath)!!.syncTier)

        // Worker enqueued successor via APPEND_OR_REPLACE for remaining item m2
        val afterInfos = workManagerHelper.getWorkInfosForUniqueWork(context, LanUpgradeWorker.UNIQUE_WORK_NAME)
        assertTrue(afterInfos.size >= 1)
        assertTrue(afterInfos.any { !it.state.isFinished })
    }

    @Test
    fun `full settings lan section triggers upgrade worker and toggles autoLanUpgradeOnWifiCharging`() {
        workManagerHelper.install(context)
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefsDir = tempFolder.newFolder("ui_prefs")
            val settingsStore = SettingsStore(
                PreferenceDataStoreFactory.create(scope = prefsScope) { File(prefsDir, "settings.preferences_pb") },
            )
            val extPrefsStore = ExternalVolumePreferencesStore(
                PreferenceDataStoreFactory.create(scope = prefsScope) { File(prefsDir, "ext.preferences_pb") },
            )
            val settingsVm = SettingsViewModel(
                repository = SettingsRepository(settingsStore) {},
                externalVolumePreferencesStore = extPrefsStore,
            )

            composeRule.setContent {
                val externalPrefs by settingsVm.externalVolumePreferences.collectAsStateWithLifecycle()
                EditionUiContribution.ExternalVolumesCompanionSection(
                    externalPrefs = externalPrefs,
                    settingsViewModel = settingsVm,
                )
            }

            composeRule.onNodeWithText("局域网电脑全量 AI 升级").assertIsDisplayed()
            composeRule.onNodeWithTag("lan_server_url_input").performTextInput(server.baseUrl)
            composeRule.onNodeWithTag("auto_lan_upgrade_switch").performClick()
            ComposeE2eUtils.waitUntilCondition(
                composeRule = composeRule,
                description = "autoLanUpgradeOnWifiCharging persisted true",
            ) {
                runBlocking(Dispatchers.IO) { extPrefsStore.autoLanUpgradeOnWifiCharging.first() }
            }

            composeRule.onNodeWithTag("trigger_lan_upgrade_button").performClick()
            ComposeE2eUtils.waitUntilCondition(
                composeRule = composeRule,
                description = "LanUpgradeWorker enqueued",
            ) {
                workManagerHelper.hasEnqueuedUniqueWork(context, LanUpgradeWorker.UNIQUE_WORK_NAME)
            }
        } finally {
            prefsScope.cancel()
        }
    }

    @Test
    fun `missing and zero-byte local media mark SKIPPED_MISSING without infinite worker loop or retry`() = runBlocking {
        workManagerHelper.install(context)

        val missingFile = File(tempFolder.root, "does_not_exist.jpg")
        val emptyFile = tempFolder.newFile("zero_bytes.mp4")
        assertFalse(missingFile.exists())
        assertEquals(0L, emptyFile.length())

        val missingEntity = insertLocalMedia(missingFile, MediaType.IMAGE)
        val emptyEntity = insertLocalMedia(emptyFile, MediaType.VIDEO)

        val client = LanMediaUpgradeClient(context = context, database = db, textCompanionRegistry = companionRegistry)
        LanUpgradeWorker.testClientProvider = { client }

        val worker = TestListenableWorkerBuilder<LanUpgradeWorker>(context)
            .setInputData(
                workDataOf(
                    LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl,
                    LanUpgradeWorker.KEY_MAX_ITEMS_PER_BATCH to 10,
                ),
            )
            .build()

        val result = worker.doWork()
        assertTrue("Worker must succeed cleanly when only missing/0-byte files exist", result is androidx.work.ListenableWorker.Result.Success)
        assertEquals(
            0,
            workManagerHelper.getWorkInfosForUniqueWork(context, LanUpgradeWorker.UNIQUE_WORK_NAME).size,
        )

        val cpMissing = db.lanUpgradeCheckpointDao().get(missingEntity.filePath)!!
        val cpEmpty = db.lanUpgradeCheckpointDao().get(emptyEntity.filePath)!!
        assertEquals(LanMediaUpgradeClient.STATUS_SKIPPED_MISSING, cpMissing.status)
        assertEquals(LanMediaUpgradeClient.STATUS_SKIPPED_MISSING, cpEmpty.status)
        assertTrue(db.lanUpgradeCheckpointDao().getIncomplete(10).isEmpty())
        assertTrue(db.mediaDao().getLocalMediaPendingLanUpgradeAfter(null, 10).isEmpty())

        val secondSummary = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(0, secondSummary.totalAttempted)
        assertEquals(0, secondSummary.failedCount)
        assertFalse(secondSummary.hasMorePending)
    }

    @Test
    fun `all-failing 503 batch retries without enqueuing duplicate successor and fails when attempts exhausted`() = runBlocking {
        workManagerHelper.install(context)
        val img = tempFolder.newFile("transient_503.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        insertLocalMedia(img, MediaType.IMAGE)

        server.customFailureHook = { req ->
            if (req.path == "/api/lan/v1/upgrade/image") {
                FakeLanUpgradeServer.InjectedHttpFailure(503, "Server busy")
            } else {
                null
            }
        }

        val client = LanMediaUpgradeClient(context = context, database = db, textCompanionRegistry = companionRegistry)
        LanUpgradeWorker.testClientProvider = { client }

        val attempt0Worker = TestListenableWorkerBuilder<LanUpgradeWorker>(context)
            .setRunAttemptCount(0)
            .setInputData(workDataOf(LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl))
            .build()
        val attempt0Result = attempt0Worker.doWork()
        assertTrue(attempt0Result is androidx.work.ListenableWorker.Result.Retry)
        assertEquals(
            "Must NOT chain appendSuccessor when 0 items upgraded",
            0,
            workManagerHelper.getWorkInfosForUniqueWork(context, LanUpgradeWorker.UNIQUE_WORK_NAME).size,
        )

        // Exhaust MAX_RETRY_ATTEMPTS (3) -> terminal Result.Failure, still 0 successor jobs
        val exhaustedWorker = TestListenableWorkerBuilder<LanUpgradeWorker>(context)
            .setRunAttemptCount(3)
            .setInputData(workDataOf(LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl))
            .build()
        val exhaustedResult = exhaustedWorker.doWork()
        assertTrue(exhaustedResult is androidx.work.ListenableWorker.Result.Failure)
        assertEquals(
            0,
            workManagerHelper.getWorkInfosForUniqueWork(context, LanUpgradeWorker.UNIQUE_WORK_NAME).size,
        )
    }

    @Test
    fun `computeIou evaluates Double arithmetic and inherits exact 0_5 boundary`() = runBlocking {
        val exactA = FaceEntity(
            filePath = "/tmp/a.jpg",
            clusterId = "old",
            personName = "Boundary",
            embedding = "1,0",
            boxLeft = 0.0f,
            boxTop = 0.0f,
            boxRight = 0.75f,
            boxBottom = 0.5f,
        )
        val exactB = FaceEntity(
            filePath = "/tmp/a.jpg",
            clusterId = "new",
            personName = null,
            embedding = "1,0",
            boxLeft = 0.25f,
            boxTop = 0.0f,
            boxRight = 1.0f,
            boxBottom = 0.5f,
        )
        assertEquals(0.5, LanMediaUpgradeClient.computeIou(exactA, exactB), 1e-12)

        val imgFile = tempFolder.newFile("boundary_05.jpg").apply { writeBytes(byteArrayOf(7, 8, 9)) }
        val media = insertLocalMedia(imgFile, MediaType.IMAGE)
        val codec = FaceClusterer()
        val vec = floatArrayOf(1f, 0f, 0f, 0f)
        db.faceClusterDao().ensureActiveGeneration(1000L)
        db.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, "cid-boundary", "BoundaryName", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = "clu-boundary"),
        )
        db.faceDao().insertFace(
            FaceEntity(
                filePath = media.filePath,
                clusterId = "cid-boundary",
                clusterUuid = "clu-boundary",
                personName = "BoundaryName",
                embedding = codec.serializeEmbedding(vec),
                boxLeft = 0.0f,
                boxTop = 0.0f,
                boxRight = 0.75f,
                boxBottom = 0.5f,
            ),
        )
        server.imageUpgradeHandler = {
            JSONObject().apply {
                put("embeddings", JSONArray())
                put("aiLabels", JSONArray())
                put("faces", JSONArray().apply { put(faceJson(0.25, 0.0, 1.0, 0.5, listOf(1.0, 0.0, 0.0, 0.0))) })
                put("syncTier", "PC_HIGH")
            }
        }
        val client = LanMediaUpgradeClient(context = context, database = db, textCompanionRegistry = companionRegistry)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)
        val saved = db.faceDao().getByFilePath(media.filePath).single()
        assertEquals("BoundaryName", db.faceClusterDao().latestPersonName(saved.clusterId!!))
    }

    @Test
    fun `queryPendingCounts companion download progress and worker cross-batch status reporting`() = runBlocking {
        workManagerHelper.install(context)

        val f1 = tempFolder.newFile("p1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val f2 = tempFolder.newFile("p2.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val f3 = tempFolder.newFile("v1.mp4").apply { writeBytes(byteArrayOf(7, 8, 9)) }
        insertLocalMedia(f1, MediaType.IMAGE)
        insertLocalMedia(f2, MediaType.IMAGE)
        insertLocalMedia(f3, MediaType.VIDEO)

        val pkgZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("valid_companion_progress.zip"),
            providerId = "imported:semantic:pc_siglip2",
            modelId = "siglip2-base",
            displayName = "PC SigLIP2",
            tokenizerType = "sentencepiece",
            embeddingDim = 4,
            maxSeqLen = 16,
            pooling = "eos",
            includeTokenTypeIds = false,
            outputRank = 3,
        )
        val validSpaceId = SemanticVectorSpace(
            providerId = "imported:semantic:pc_siglip2",
            modelId = "siglip2-base",
            modelVersion = 1,
            dimension = 4,
        ).spaceId
        server.activeSpaceId = validSpaceId
        server.registerTextPackage(validSpaceId, pkgZip.readBytes())

        val client = LanMediaUpgradeClient(
            context = context,
            database = db,
            textCompanionRegistry = companionRegistry,
        )
        val counts = client.queryPendingCounts()
        assertEquals(3, counts.total)
        assertEquals(2, counts.images)
        assertEquals(1, counts.videos)

        val downloadEvents = mutableListOf<Pair<Long, Long>>()
        LanUpgradeWorker.testClientProvider = { client }

        // First test download callback directly before worker registers companion
        val caps = client.fetchCapabilities(server.baseUrl)
        val (installed, failed) = client.syncTextCompanions(
            serverBaseUrl = server.baseUrl,
            capabilities = caps,
            forceRefresh = true,
            onDownloadProgress = { _, read, total -> downloadEvents.add(read to total) },
        )
        assertEquals(listOf(validSpaceId), installed)
        assertTrue(failed.isEmpty())
        assertTrue(downloadEvents.isNotEmpty())
        assertTrue(downloadEvents.last().first > 0L)

        // Execute batch 1 of 3 with maxItems = 1 and check worker carries jobTotal=3 & reports /upgrade/status
        val worker = TestListenableWorkerBuilder<LanUpgradeWorker>(context)
            .setInputData(
                workDataOf(
                    LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl,
                    LanUpgradeWorker.KEY_MAX_ITEMS_PER_BATCH to 1,
                ),
            )
            .build()
        val pkgReqBeforeWorker = server.recordedRequests.count { it.path.endsWith("/text_package.zip") }
        val cachedCallbacks = mutableListOf<String>()
        val (inst2, fail2) = client.syncTextCompanions(
            serverBaseUrl = server.baseUrl,
            capabilities = caps,
            forceRefresh = false,
            onAlreadyCached = { cachedCallbacks.add(it) },
        )
        assertTrue(inst2.isEmpty())
        assertTrue(fail2.isEmpty())
        assertEquals(listOf(validSpaceId), cachedCallbacks)
        assertEquals(
            "Cached companion package must skip repeat download",
            pkgReqBeforeWorker,
            server.recordedRequests.count { it.path.endsWith("/text_package.zip") },
        )

        val res = worker.doWork()
        assertTrue(res is androidx.work.ListenableWorker.Result.Success)
        val out = (res as androidx.work.ListenableWorker.Result.Success).outputData
        assertEquals(3, out.getInt(LanUpgradeWorker.KEY_TOTAL_ITEMS, -1))
        assertEquals(1, out.getInt(LanUpgradeWorker.KEY_COMPLETED_ITEMS, -1))
        assertEquals(33, out.getInt(LanUpgradeWorker.KEY_PROGRESS_PERCENT, -1))
        assertTrue(server.recordedRequests.any { it.path == "/api/lan/v1/upgrade/status" && it.method == "POST" })

        val infos = workManagerHelper.getWorkInfosForUniqueWork(context, LanUpgradeWorker.UNIQUE_WORK_NAME)
        val successor = infos.lastOrNull { !it.state.isFinished }
        assertNotNull(successor)
    }

    @Test
    fun `upgradePendingBatch pauses cleanly on shouldStop without failing in-flight item and resumes from remaining`() = runBlocking {
        val f1 = tempFolder.newFile("pause_1.jpg").apply { writeBytes(ByteArray(128) { 1 }) }
        val f2 = tempFolder.newFile("pause_2.jpg").apply { writeBytes(ByteArray(128) { 2 }) }
        val f3 = tempFolder.newFile("pause_3.jpg").apply { writeBytes(ByteArray(128) { 3 }) }
        val m1 = insertLocalMedia(f1, MediaType.IMAGE)
        val m2 = insertLocalMedia(f2, MediaType.IMAGE)
        val m3 = insertLocalMedia(f3, MediaType.IMAGE)

        val client = LanMediaUpgradeClient(
            context = context,
            database = db,
            textCompanionRegistry = companionRegistry,
        )
        var stopRequested = false
        val firstRun = client.upgradePendingBatch(
            serverBaseUrl = server.baseUrl,
            maxItems = 10,
            runVlm = false,
            shouldStop = { stopRequested },
            onItemProgress = { _, _, upgraded, _, _ ->
                if (upgraded >= 1) stopRequested = true
            },
        )
        assertEquals(1, firstRun.upgradedCount)
        assertEquals(0, firstRun.failedCount)
        assertTrue(firstRun.hasMorePending)
        assertEquals("PC_HIGH", db.mediaDao().getByFilePathLight(m1.filePath)!!.syncTier)
        assertEquals("LOCAL", db.mediaDao().getByFilePathLight(m2.filePath)!!.syncTier)
        assertEquals("LOCAL", db.mediaDao().getByFilePathLight(m3.filePath)!!.syncTier)
        assertNull(db.lanUpgradeCheckpointDao().get(m2.filePath))

        val uploadsAfterPause = server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/image" }
        assertEquals(1, uploadsAfterPause)

        val resumed = client.upgradePendingBatch(
            serverBaseUrl = server.baseUrl,
            maxItems = 10,
            runVlm = false,
        )
        assertEquals(2, resumed.upgradedCount)
        assertEquals(0, resumed.failedCount)
        assertFalse(resumed.hasMorePending)
        assertEquals(3, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/image" })
        assertEquals("PC_HIGH", db.mediaDao().getByFilePathLight(m2.filePath)!!.syncTier)
        assertEquals("PC_HIGH", db.mediaDao().getByFilePathLight(m3.filePath)!!.syncTier)
    }

    private suspend fun insertLocalMedia(file: File, mediaType: MediaType): MediaEntity {
        val entity = MediaEntity(
            filePath = file.absolutePath,
            fileName = file.name,
            mediaType = mediaType,
            capturedAtMs = 1_700_000_000_000L,
            modifiedAtMs = 1_700_000_000_000L,
            parentPath = file.parent ?: "/",
            fileSize = file.length(),
            libraryId = null,
            isOnline = true,
            isTrashed = false,
            syncTier = "LOCAL",
        )
        db.mediaDao().insertAll(listOf(entity))
        return entity
    }

    private fun faceJson(l: Double, t: Double, r: Double, b: Double, emb: List<Double>): JSONObject =
        JSONObject().apply {
            put("boxLeft", l)
            put("boxTop", t)
            put("boxRight", r)
            put("boxBottom", b)
            put("embedding", JSONArray(emb))
            put("confidence", 0.98)
        }

    private fun fakeCompanionSessionFactory(): TextCompanionRegistry.CompanionSessionFactory =
        object : TextCompanionRegistry.CompanionSessionFactory {
            override fun openSession(
                spaceId: String,
                textModelFile: File,
            ): TextCompanionRegistry.CompanionSessionHandle =
                object : TextCompanionRegistry.CompanionSessionHandle {
                    override val inputNames: Set<String> = setOf("input_ids", "attention_mask")
                    override fun inputDataType(inputName: String): TensorDataType = TensorDataType.INT64
                    override fun run(inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>): Any =
                        arrayOf(arrayOf(floatArrayOf(1f, 0f, 0f, 0f), floatArrayOf(0f, 1f, 0f, 0f)))
                    override fun close() = Unit
                }
        }

    private fun staticOnnxVerifier(): ModelRuntimeVerifier = object : ModelRuntimeVerifier {
        override suspend fun verifyOnnx(
            modelFile: File,
            timeoutMs: Long,
            planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) {
            val inspected = OnnxGraphInspector.inspect(modelFile)
            val inputs = inspected.inputs.map {
                ModelRuntimeVerifier.ProbedTensor(
                    it.name,
                    it.elemType.manifestType ?: TensorDataType.INT64,
                    it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                )
            }
            val outputs = inspected.outputs.map {
                ModelRuntimeVerifier.ProbedTensor(
                    it.name,
                    it.elemType.manifestType ?: TensorDataType.FLOAT32,
                    it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                )
            }
            planInputs(inputs, outputs)
            validateOutputs(
                listOf(
                    ModelRuntimeVerifier.ProbedOutput(
                        name = outputs.first().name,
                        dataType = TensorDataType.FLOAT32,
                        shape = longArrayOf(1L, 16L, 4L),
                        floatValues = FloatArray(64) { 0.1f },
                    ),
                ),
            )
        }

        override suspend fun verifyTflite(
            modelFile: File,
            timeoutMs: Long,
            planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) = error("Unused")
    }

    @Test
    fun `failing companion download is not repeated across skipped spaces or worker batches`() = runBlocking {
        workManagerHelper.install(context)

        val img1 = tempFolder.newFile("c_fail_1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val img2 = tempFolder.newFile("c_fail_2.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val m1 = insertLocalMedia(img1, MediaType.IMAGE)
        val m2 = insertLocalMedia(img2, MediaType.IMAGE)

        val pkgZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("bad_fp16_companion.zip"),
            providerId = "imported:semantic:fp16_fail",
            modelId = "fp16-text",
            displayName = "FP16 Fail",
            tokenizerType = "sentencepiece",
            embeddingDim = 4,
            maxSeqLen = 16,
            pooling = "eos",
            includeTokenTypeIds = false,
            outputRank = 3,
        )
        val failSpaceId = SemanticVectorSpace(
            providerId = "imported:semantic:fp16_fail",
            modelId = "fp16-text",
            modelVersion = 1,
            dimension = 4,
        ).spaceId
        server.activeSpaceId = failSpaceId
        server.registerTextPackage(failSpaceId, pkgZip.readBytes())

        val failingVerifier = object : ModelRuntimeVerifier {
            override suspend fun verifyOnnx(
                modelFile: File,
                timeoutMs: Long,
                planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
                validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
            ) {
                throw IllegalStateException("Unsupported fp16 LayerNormalization kernel")
            }

            override suspend fun verifyTflite(
                modelFile: File,
                timeoutMs: Long,
                planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
                validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
            ) = error("Unused")
        }
        val failingRegistry = TextCompanionRegistry(
            modelsRootDir = tempFolder.newFolder("failing_models"),
            sessionFactory = fakeCompanionSessionFactory(),
            zipValidator = ZipModelSecurityValidator(),
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = failingVerifier),
            tempStagingRootDir = tempFolder.newFolder("failing_staging"),
        )
        val client = LanMediaUpgradeClient(
            context = context,
            database = db,
            textCompanionRegistry = failingRegistry,
        )
        LanUpgradeWorker.testClientProvider = { client }

        // Direct check: skipSpaces suppresses repeat download
        val caps = client.fetchCapabilities(server.baseUrl)
        val (instSkipped, failSkipped) = client.syncTextCompanions(
            serverBaseUrl = server.baseUrl,
            capabilities = caps,
            skipSpaces = setOf(failSpaceId),
        )
        assertTrue(instSkipped.isEmpty())
        assertTrue(failSkipped.isEmpty())
        assertEquals(0, server.recordedRequests.count { it.path.endsWith("/text_package.zip") })

        // Worker batch 1 downloads once, fails verification, still upgrades img1, and enqueues successor
        val worker1 = TestListenableWorkerBuilder<LanUpgradeWorker>(context)
            .setInputData(
                workDataOf(
                    LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl,
                    LanUpgradeWorker.KEY_MAX_ITEMS_PER_BATCH to 1,
                ),
            )
            .build()
        val res1 = worker1.doWork()
        assertTrue(res1 is androidx.work.ListenableWorker.Result.Success)
        assertEquals(1, server.recordedRequests.count { it.path.endsWith("/text_package.zip") })
        assertEquals("PC_HIGH", db.mediaDao().getByFilePathLight(m1.filePath)!!.syncTier)
        assertFalse(failingRegistry.hasSpace(failSpaceId))
        val infos = workManagerHelper.getWorkInfosForUniqueWork(context, LanUpgradeWorker.UNIQUE_WORK_NAME)
        assertTrue(infos.any { !it.state.isFinished })

        // Worker batch 2 with carried skipped space does not re-download and finishes img2 with companion warning
        val worker2 = TestListenableWorkerBuilder<LanUpgradeWorker>(context)
            .setInputData(
                workDataOf(
                    LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl,
                    LanUpgradeWorker.KEY_MAX_ITEMS_PER_BATCH to 1,
                    LanUpgradeWorker.KEY_JOB_TOTAL to 2,
                    LanUpgradeWorker.KEY_COMPLETED_OFFSET to 1,
                    LanUpgradeWorker.KEY_SKIPPED_COMPANION_SPACES to arrayOf(failSpaceId),
                    LanUpgradeWorker.KEY_LAST_COMPANION_ERROR to "Unsupported fp16 LayerNormalization kernel",
                ),
            )
            .build()
        val res2 = worker2.doWork()
        assertTrue(res2 is androidx.work.ListenableWorker.Result.Success)
        assertEquals(1, server.recordedRequests.count { it.path.endsWith("/text_package.zip") })
        assertEquals("PC_HIGH", db.mediaDao().getByFilePathLight(m2.filePath)!!.syncTier)
        val msg2 = (res2 as androidx.work.ListenableWorker.Result.Success).outputData
            .getString(LanUpgradeWorker.KEY_STATUS_MESSAGE).orEmpty()
        assertTrue("Expected companion failure notice in final message, got: $msg2", msg2.contains("文本伴侣包注册失败"))
    }
}
