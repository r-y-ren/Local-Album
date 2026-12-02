package com.renyxin.localalbum.core.plugin.modelimport

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.renyxin.localalbum.core.index.HybridIndexer
import com.renyxin.localalbum.core.pipeline.AnalysisPlanType
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.AnalysisStagePlan
import com.renyxin.localalbum.core.pipeline.EnhancedProgressCallback
import com.renyxin.localalbum.core.pipeline.FullScanFeaturePolicy
import com.renyxin.localalbum.core.pipeline.LiteScanFeaturePolicy
import com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline
import com.renyxin.localalbum.core.pipeline.ProgressManager
import com.renyxin.localalbum.core.pipeline.StageResult
import com.renyxin.localalbum.core.pipeline.StageType
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.plugin.capability.AnchorCacheableSceneProvider
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.core.recommendation.RecommendationSnapshotStore
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.edition.EditionFeatures
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ModelSelectionCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var baseContext: Application
    private lateinit var testContext: Context
    private lateinit var filesDir: File
    private lateinit var codeCacheDir: File
    private lateinit var db: AppDatabase
    private lateinit var dsScope: CoroutineScope
    private lateinit var settingsStore: SettingsStore
    private lateinit var storage: ImportedModelStorage
    private lateinit var importer: ModelPackageImporter

    private val fullFeatures = EditionFeatures(
        editionId = "full",
        scanFeaturePolicy = FullScanFeaturePolicy,
        registeredCapabilitySlots = EditionFeatures.ALL_CAPABILITY_SLOTS,
        keywordSearchProfile = KeywordSearchProfile.FULL,
        showPeopleAlbums = true,
        enableSemanticSearch = true,
        showAiAnalysisPreferences = true,
        showPluginManager = true,
        showFaceSwap = true,
        allowFaceClusterMaintenance = true,
    )

    private val liteFeatures = EditionFeatures(
        editionId = "lite",
        scanFeaturePolicy = LiteScanFeaturePolicy,
        registeredCapabilitySlots = EditionFeatures.LITE_CAPABILITY_SLOTS,
        keywordSearchProfile = KeywordSearchProfile.LITE,
        showPeopleAlbums = false,
        enableSemanticSearch = false,
        showAiAnalysisPreferences = false,
        showPluginManager = false,
        showFaceSwap = true,
        allowFaceClusterMaintenance = false,
    )

    private class TrackingSemanticProvider(
        override val providerId: String,
        override val displayName: String = providerId,
        private val onRelease: (String) -> Unit = {},
    ) : SemanticEmbedProvider {
        override val embeddingDim: Int = 512
        var releaseCount: Int = 0
        override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray? = FloatArray(512)
        override suspend fun embedText(query: String): FloatArray = FloatArray(512)
        override suspend fun release() {
            releaseCount++
            onRelease(providerId)
        }
    }

    private class TrackingSceneProvider(
        override val providerId: String,
        override val requiresSemanticEmbedding: Boolean = false,
        private val onRelease: (String) -> Unit = {},
    ) : SceneProvider, AnchorCacheableSceneProvider {
        override val displayName: String = providerId
        override val labels: List<String> = listOf("nature", "food")
        var releaseCount: Int = 0
        var anchorInvalidateCount: Int = 0
        override suspend fun classify(file: File): SceneProvider.SceneResult =
            SceneProvider.SceneResult("nature", 0.9f)
        override suspend fun release() {
            releaseCount++
            onRelease(providerId)
        }
        override suspend fun invalidateAnchors(spaceId: String?) {
            anchorInvalidateCount++
        }
    }

    private class TrackingFaceProvider(
        override val providerId: String,
        private val onRelease: (String) -> Unit = {},
    ) : FaceProvider {
        override val displayName: String = providerId
        override val embeddingDim: Int = 512
        var releaseCount: Int = 0
        override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = emptyList()
        override suspend fun release() {
            releaseCount++
            onRelease(providerId)
        }
    }

    private class TrackingOcrProvider(
        override val providerId: String,
        private val onRelease: (String) -> Unit = {},
    ) : OcrProvider {
        override val displayName: String = providerId
        var releaseCount: Int = 0
        override suspend fun recognize(file: File): OcrProvider.OcrResult = OcrProvider.OcrResult("")
        override suspend fun release() {
            releaseCount++
            onRelease(providerId)
        }
    }

    private class RecordingModelManager {
        val evictedModelIds = mutableListOf<String>()
        var evictUnusedCount = 0
        val mock: ModelManager = Mockito.mock(ModelManager::class.java).also { mm ->
            Mockito.doAnswer { inv ->
                evictedModelIds += inv.getArgument<String>(0)
                Unit
            }.`when`(mm).evictModel(Mockito.anyString())
            Mockito.doAnswer {
                evictUnusedCount++
                Unit
            }.`when`(mm).evictUnusedModels()
        }
    }

    private val passthroughVerifier = object : ModelRuntimeVerifier {
        override suspend fun verifyOnnx(
            modelFile: File,
            timeoutMs: Long,
            planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) {
            val inspected = OnnxGraphInspector.inspect(modelFile)
            val inputs = inspected.inputs.map {
                ModelRuntimeVerifier.ProbedTensor(it.name, it.elemType.manifestType ?: PluginManifest.TensorDataType.FLOAT32, it.dims.map { d -> d.value ?: -1L }.toLongArray())
            }
            val outputs = inspected.outputs.map {
                ModelRuntimeVerifier.ProbedTensor(it.name, it.elemType.manifestType ?: PluginManifest.TensorDataType.FLOAT32, it.dims.map { d -> d.value ?: -1L }.toLongArray())
            }
            val feed = planInputs(inputs, outputs)
            val firstShape = when (val first = feed.values.first()) {
                is ModelRuntimeVerifier.DummyInputSpec.Float4d -> first.shape
                is ModelRuntimeVerifier.DummyInputSpec.Uint84d -> first.shape
                is ModelRuntimeVerifier.DummyInputSpec.TokenIds2d -> first.shape
            }
            validateOutputs(
                outputs.map { out ->
                    val shape = LongArray(out.shape.size) { i ->
                        when {
                            out.shape[i] > 0L -> out.shape[i]
                            i == 0 -> 1L
                            out.shape.size == 4 && i >= 2 && firstShape.size == 4 -> firstShape[i]
                            out.shape.size == 3 && i == 1 -> 8L
                            else -> 1L
                        }
                    }
                    val cnt = shape.fold(1L) { a, b -> a * b }.toInt().coerceAtMost(100_000)
                    ModelRuntimeVerifier.ProbedOutput(out.name, out.dataType, shape, FloatArray(cnt) { 0.1f })
                },
            )
        }

        override suspend fun verifyTflite(
            modelFile: File,
            timeoutMs: Long,
            planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) = Unit
    }

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(baseContext)
        filesDir = tempFolder.newFolder("files")
        codeCacheDir = tempFolder.newFolder("code_cache")
        testContext = object : ContextWrapper(baseContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = this@ModelSelectionCoordinatorTest.filesDir
            override fun getCodeCacheDir(): File = this@ModelSelectionCoordinatorTest.codeCacheDir
        }
        db = Room.inMemoryDatabaseBuilder(baseContext, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("ds"), "settings.preferences_pb")
        settingsStore = SettingsStore(PreferenceDataStoreFactory.create(scope = dsScope, produceFile = { dsFile }))
        storage = ImportedModelStorage(filesDir, codeCacheDir)
        importer = ModelPackageImporter(
            context = testContext,
            storage = storage,
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = passthroughVerifier),
        )
    }

    @After
    fun tearDown() {
        db.close()
        dsScope.cancel()
    }

    private fun buildRegistry(
        sceneRequiresSemantic: Boolean = true,
        events: MutableList<String> = mutableListOf(),
    ): CapabilityRegistryV2 {
        val reg = CapabilityRegistryV2()
        reg.registerSlot(CapabilitySlot("semantic", "语义", "", SemanticEmbedProvider::class, "builtin:eva02_clip", "🔍", false))
        reg.registerProvider("semantic", "builtin:eva02_clip", TrackingSemanticProvider("builtin:eva02_clip") { events += "release:$it" }, isDefault = true)
        reg.registerProvider("semantic", "model:mobileclip", TrackingSemanticProvider("model:mobileclip") { events += "release:$it" }, providerType = ProviderType.MODEL)
        reg.registerProviderModelIds("semantic", "model:mobileclip", listOf("model:mobileclip_image", "model:mobileclip_text"))

        reg.registerSlot(CapabilitySlot("scene", "场景", "", SceneProvider::class, "builtin:clip_zero_shot", "🏷️", false))
        reg.registerProvider(
            "scene",
            "builtin:clip_zero_shot",
            TrackingSceneProvider("builtin:clip_zero_shot", requiresSemanticEmbedding = sceneRequiresSemantic) { events += "release:$it" },
            isDefault = true,
        )
        reg.registerProvider("scene", "model:mobilenet_v2", TrackingSceneProvider("model:mobilenet_v2") { events += "release:$it" }, providerType = ProviderType.MODEL)
        reg.registerProviderModelIds("scene", "model:mobilenet_v2", listOf("model:mobilenet_v2"))

        reg.registerSlot(CapabilitySlot("face", "人脸", "", FaceProvider::class, "model:insightface", "🧑", true))
        reg.registerProvider("face", "model:insightface", TrackingFaceProvider("model:insightface") { events += "release:$it" }, isDefault = true, providerType = ProviderType.MODEL)
        reg.registerProviderModelIds("face", "model:insightface", listOf("model:insightface_det", "model:insightface_rec"))
        reg.registerProvider("face", "builtin:mlkit", TrackingFaceProvider("builtin:mlkit") { events += "release:$it" })

        reg.registerSlot(CapabilitySlot("ocr", "OCR", "", OcrProvider::class, "model:paddleocr", "📝", false))
        reg.registerProvider("ocr", "model:paddleocr", TrackingOcrProvider("model:paddleocr") { events += "release:$it" }, isDefault = true, providerType = ProviderType.MODEL)
        // Intentionally simulate PaddleOCRProvider where release() doesn't call evictModel — coordinator must evict det/rec!
        reg.registerProviderModelIds("ocr", "model:paddleocr", listOf("model:paddleocr_det", "model:paddleocr_rec"))
        reg.registerProvider("ocr", "builtin:mlkit_ocr", TrackingOcrProvider("builtin:mlkit_ocr") { events += "release:$it" })
        return reg
    }

    private fun buildDynamicPipeline(
        registry: CapabilityRegistryV2,
        progressManager: ProgressManager = ProgressManager(),
    ): PluginAnalysisPipeline {
        fun stubStage(id: String, name: String) = object : AnalysisStage {
            override val stageId: String = id
            override val stageType: StageType = StageType.BUILTIN
            override val displayName: String = name
            override val dependencies: List<String> = emptyList()
            override suspend fun execute(filePaths: List<String>, progressCallback: suspend (Int, Int) -> Unit) =
                StageResult(filePaths.size, 0)
            override suspend fun executeEnhanced(filePaths: List<String>, enhancedCallback: EnhancedProgressCallback) =
                StageResult(filePaths.size, 0)
        }
        val stages = listOf(
            stubStage(AnalysisStage.STAGE_SEMANTIC, "Semantic"),
            stubStage(AnalysisStage.STAGE_SCENE, "Scene"),
            stubStage(AnalysisStage.STAGE_FACE, "Face"),
            stubStage(AnalysisStage.STAGE_OCR, "OCR"),
        )
        val scopeParts = listOf("semantic", "scene", "face", "ocr").map { slot ->
            "$slot=${registry.getActiveProviderId(slot)}"
        } + stages.map { "${it.stageId}@${it.modelVersion}" }
        return PluginAnalysisPipeline.create(
            plan = AnalysisStagePlan(
                planType = AnalysisPlanType.ENHANCEMENT,
                stages = stages,
                scopeParts = scopeParts,
                legacyScopeParts = scopeParts,
                claimLegacyFullAnalysisTasks = false,
            ),
            analysisStateDao = db.analysisStateDao(),
            progressManager = progressManager,
        )
    }

    @Test
    fun `switchActiveProvider quiesces, activates before release, evicts models, invalidates caches, rebuilds pipeline and marks pending stages without auto-enqueue`() = runBlocking {
        val events = mutableListOf<String>()
        val registry = buildRegistry(sceneRequiresSemantic = true, events = events)
        val modelManager = RecordingModelManager()
        val vectorInvalidated = AtomicInteger(0)
        val recsInvalidated = AtomicInteger(0)
        val quiesced = AtomicInteger(0)
        val exclusiveEntered = AtomicBoolean(false)
        val sharedProgress = ProgressManager()
        val snapshotFile = File(filesDir, "recommendations_snapshot.json").apply { writeText("{\"version\":1}") }
        val snapshotStore = RecommendationSnapshotStore(snapshotFile)

        var currentPipeline = buildDynamicPipeline(registry, sharedProgress)
        val indexer = HybridIndexer(
            context = testContext,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            analysisStateDao = db.analysisStateDao(),
            analysisTaskDao = db.analysisTaskDao(),
            pluginPipelineSupplier = { currentPipeline },
            onStageRerunPrepared = { stageId -> settingsStore.clearPendingRebuildStage(stageId) },
        )

        val coordinator = ModelSelectionCoordinator(
            context = testContext,
            editionFeatures = fullFeatures,
            capabilityRegistry = registry,
            modelManager = modelManager.mock,
            settingsStore = settingsStore,
            modelPackageImporter = importer,
            rebuildPipeline = {
                events += "active_during_rebuild:${registry.getActiveProviderId("semantic")}"
                currentPipeline = buildDynamicPipeline(registry, sharedProgress)
            },
            invalidateRecommendations = {
                snapshotStore.clear()
                recsInvalidated.incrementAndGet()
            },
            invalidateVectorIndex = { vectorInvalidated.incrementAndGet() },
            quiesceAnalysis = { quiesced.incrementAndGet() },
            runExclusive = { onReq, block ->
                exclusiveEntered.set(true)
                onReq()
                block()
            },
        )

        val initialScope = indexer.getPluginPipeline()?.pipelineScope
        val initialSemanticTaskScope = indexer.getPluginPipeline()?.stageTaskScopes?.get(AnalysisStage.STAGE_SEMANTIC)

        // 1. Switch semantic -> model:mobileclip (while ClipZeroShotSceneProvider has requiresSemanticEmbedding = true)
        val semRes = coordinator.switchActiveProvider("semantic", "model:mobileclip").getOrThrow()
        assertTrue(semRes.changed)
        assertEquals("builtin:eva02_clip", semRes.previousProviderId)
        assertEquals("model:mobileclip", semRes.activeProviderId)
        assertEquals(setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE), semRes.affectedStages)
        assertEquals(1, quiesced.get())
        assertTrue(exclusiveEntered.get())
        assertEquals(1, vectorInvalidated.get())
        assertEquals(1, recsInvalidated.get())
        assertFalse(snapshotFile.exists())
        val clipScene = registry.getProvider<SceneProvider>("scene", "builtin:clip_zero_shot") as TrackingSceneProvider
        assertEquals(1, clipScene.anchorInvalidateCount)
        assertEquals("model:mobileclip", settingsStore.getActiveProviderIdsSnapshot()["semantic"])
        assertEquals(setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE), settingsStore.pendingRebuildStages.first())

        // Verify HybridIndexer immediately observes rebuilt pipeline & shared ProgressManager continuity
        val rebuiltPipeline = indexer.getPluginPipeline()!!
        assertNotEquals(initialScope, rebuiltPipeline.pipelineScope)
        assertNotEquals(initialSemanticTaskScope, rebuiltPipeline.stageTaskScopes[AnalysisStage.STAGE_SEMANTIC])
        assertSame(sharedProgress, rebuiltPipeline.progressManager)

        // 2. Switch OCR off PaddleOCR -> verify explicit model eviction for paddleocr_det & paddleocr_rec
        val ocrRes = coordinator.switchActiveProvider("ocr", "builtin:mlkit_ocr").getOrThrow()
        assertEquals(setOf(AnalysisStage.STAGE_OCR), ocrRes.affectedStages)
        assertTrue("model:paddleocr_det" in modelManager.evictedModelIds)
        assertTrue("model:paddleocr_rec" in modelManager.evictedModelIds)
        assertTrue(modelManager.evictUnusedCount >= 2)
        // VectorIndex should NOT be invalidated again for OCR
        assertEquals(1, vectorInvalidated.get())

        // 3. Switch face -> builtin:mlkit
        val faceRes = coordinator.switchActiveProvider("face", "builtin:mlkit").getOrThrow()
        assertEquals(setOf(AnalysisStage.STAGE_FACE), faceRes.affectedStages)
        assertTrue("model:insightface_det" in modelManager.evictedModelIds)
        assertTrue("model:insightface_rec" in modelManager.evictedModelIds)

        // 4. Switch scene -> model:mobilenet_v2
        val sceneRes = coordinator.switchActiveProvider("scene", "model:mobilenet_v2").getOrThrow()
        assertEquals(setOf(AnalysisStage.STAGE_SCENE), sceneRes.affectedStages)
        assertEquals(2, clipScene.anchorInvalidateCount)
        assertEquals(2, recsInvalidated.get())

        // 5. Verify ZERO auto-enqueued WorkManager jobs or tasks
        val workInfos = WorkManager.getInstance(baseContext).getWorkInfosForUniqueWork("analysis_task_queue").get()
        assertTrue("Switch must NEVER auto-enqueue AnalysisWorker", workInfos.isEmpty())
        assertEquals(0, db.analysisTaskDao().countActiveUserTasks())

        // 6. Trigger manual stage rerun for STAGE_SEMANTIC -> clears ONLY STAGE_SEMANTIC
        indexer.requestStageRerun(AnalysisStage.STAGE_SEMANTIC)
        val remainingPending = settingsStore.pendingRebuildStages.first()
        assertFalse(AnalysisStage.STAGE_SEMANTIC in remainingPending)
        assertTrue(AnalysisStage.STAGE_SCENE in remainingPending)
        assertTrue(AnalysisStage.STAGE_FACE in remainingPending)
        assertTrue(AnalysisStage.STAGE_OCR in remainingPending)

        // 7. Fallback & dismiss
        val fb = coordinator.fallbackToDefaultProvider("ocr").getOrThrow()
        assertEquals("model:paddleocr", fb.activeProviderId)
        coordinator.dismissPendingRebuildStages()
        assertTrue(settingsStore.pendingRebuildStages.first().isEmpty())
    }

    @Test
    fun `deleteImportedModelAndFallback auto-falls back when active, deletes dir and ort_opt cache, and leaves inactive untouched`() = runBlocking {
        val registry = buildRegistry(sceneRequiresSemantic = false)
        val modelManager = RecordingModelManager()
        var currentPipeline = buildDynamicPipeline(registry)
        val coordinator = ModelSelectionCoordinator(
            context = testContext,
            editionFeatures = fullFeatures,
            capabilityRegistry = registry,
            modelManager = modelManager.mock,
            settingsStore = settingsStore,
            modelPackageImporter = importer,
            rebuildPipeline = {
                currentPipeline = buildDynamicPipeline(registry)
            },
            invalidateRecommendations = {},
            quiesceAnalysis = {},
            runExclusive = { _, block -> block() },
        )

        // Import semantic + scene packages via SAF Uri
        val semZip = ModelImportUnitTestFixtures.createValidSemanticZip(tempFolder.newFile("sem_imp.zip"))
        val sceneZip = ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("sc_imp.zip"))
        val cr = Shadows.shadowOf(baseContext.contentResolver)
        val semUri = Uri.parse("content://test/sem_imp.zip")
        val sceneUri = Uri.parse("content://test/sc_imp.zip")
        cr.registerInputStream(semUri, ByteArrayInputStream(semZip.readBytes()))
        cr.registerInputStream(sceneUri, ByteArrayInputStream(sceneZip.readBytes()))

        val semRecord = coordinator.importModelPackage(semUri).getOrThrow()
        val sceneRecord = coordinator.importModelPackage(sceneUri).getOrThrow()
        // Import does NOT auto-activate
        assertEquals("builtin:eva02_clip", registry.getActiveProviderId("semantic"))
        assertEquals("builtin:clip_zero_shot", registry.getActiveProviderId("scene"))

        // Create matching ort_opt cache files to prove cleanup (matching OnnxOptimizationCache filename pattern)
        val ortDir = File(codeCacheDir, "ort_opt").apply { mkdirs() }
        val semOrtCache = File(ortDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider(semRecord.providerId)}visual_123_456.onnx").apply { writeText("x") }
        val sceneOrtCache = File(ortDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider(sceneRecord.providerId)}model_123_456.onnx").apply { writeText("y") }

        // Activate semantic imported model, leave scene imported model inactive
        coordinator.switchActiveProvider("semantic", semRecord.providerId).getOrThrow()
        assertEquals(semRecord.providerId, registry.getActiveProviderId("semantic"))
        settingsStore.clearAllPendingRebuildStages()

        // Delete INACTIVE scene imported model -> no fallback, no pending rebuild stages
        val delInactive = coordinator.deleteImportedModelAndFallback("scene", sceneRecord.providerId).getOrThrow()
        assertFalse(delInactive.fellBackToDefault)
        assertEquals("builtin:clip_zero_shot", delInactive.activeProviderId)
        assertTrue(delInactive.affectedStages.isEmpty())
        assertFalse(File(sceneRecord.storageDirPath).exists())
        assertFalse(sceneOrtCache.exists())
        assertFalse(registry.hasProvider("scene", sceneRecord.providerId))

        // Delete ACTIVE semantic imported model -> auto-fallback to builtin:eva02_clip, marks STAGE_SEMANTIC, cleans disk + ort_opt
        val delActive = coordinator.deleteImportedModelAndFallback("semantic", semRecord.providerId).getOrThrow()
        assertTrue(delActive.fellBackToDefault)
        assertEquals("builtin:eva02_clip", delActive.activeProviderId)
        assertEquals(setOf(AnalysisStage.STAGE_SEMANTIC), delActive.affectedStages)
        assertEquals("builtin:eva02_clip", registry.getActiveProviderId("semantic"))
        assertEquals("builtin:eva02_clip", settingsStore.getActiveProviderIdsSnapshot()["semantic"])
        assertEquals(setOf(AnalysisStage.STAGE_SEMANTIC), settingsStore.pendingRebuildStages.first())
        assertFalse(File(semRecord.storageDirPath).exists())
        assertFalse(semOrtCache.exists())
        assertFalse(registry.hasProvider("semantic", semRecord.providerId))

        // Refuses deleting builtin/default providers
        assertTrue(coordinator.deleteImportedModelAndFallback("semantic", "builtin:eva02_clip").isFailure)
        assertTrue(coordinator.deleteImportedModelAndFallback("face", "model:insightface").isFailure)
    }

    @Test
    fun `lite EditionFeatures fails closed for switch, fallback, delete, and import`() = runBlocking {
        val registry = buildRegistry()
        val coordinator = ModelSelectionCoordinator(
            context = testContext,
            editionFeatures = liteFeatures,
            capabilityRegistry = registry,
            modelManager = RecordingModelManager().mock,
            settingsStore = settingsStore,
            modelPackageImporter = importer,
            rebuildPipeline = {},
            invalidateRecommendations = {},
            quiesceAnalysis = {},
            runExclusive = { _, block -> block() },
        )

        assertTrue(coordinator.switchActiveProvider("scene", "model:mobilenet_v2").isFailure)
        assertTrue(coordinator.fallbackToDefaultProvider("face").isFailure)
        assertTrue(coordinator.deleteImportedModelAndFallback("face", "model:insightface").isFailure)
        assertTrue(coordinator.importModelPackage(Uri.parse("content://test/any.zip")).isFailure)
        assertEquals("builtin:clip_zero_shot", registry.getActiveProviderId("scene"))
    }

    @Test
    fun `delete inactive imported model and mid-operation failures still invoke onPipelineRebuilt after quiesceAnalysis`() = runBlocking {
        val registry = buildRegistry()
        var quiesceCalls = 0
        var rebuiltWakeCalls = 0
        val coordinator = ModelSelectionCoordinator(
            context = testContext,
            editionFeatures = fullFeatures,
            capabilityRegistry = registry,
            modelManager = RecordingModelManager().mock,
            settingsStore = settingsStore,
            modelPackageImporter = importer,
            rebuildPipeline = {},
            invalidateRecommendations = {},
            quiesceAnalysis = { quiesceCalls++ },
            runExclusive = { onRequested, block ->
                onRequested()
                block()
            },
            onPipelineRebuilt = { rebuiltWakeCalls++ },
        )

        val sceneZip = ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("sc_inactive_wake.zip"))
        val cr = Shadows.shadowOf(baseContext.contentResolver)
        val sceneUri = Uri.parse("content://test/sc_inactive_wake.zip")
        cr.registerInputStream(sceneUri, ByteArrayInputStream(sceneZip.readBytes()))
        val sceneRecord = coordinator.importModelPackage(sceneUri).getOrThrow()

        // Delete INACTIVE imported model: quiesceAnalysis cancelled AnalysisWorker, so onPipelineRebuilt MUST re-wake it
        val delRes = coordinator.deleteImportedModelAndFallback("scene", sceneRecord.providerId)
        assertTrue(delRes.isSuccess)
        assertFalse(delRes.getOrThrow().fellBackToDefault)
        assertEquals(1, quiesceCalls)
        assertEquals(1, rebuiltWakeCalls)

        // Error AFTER quiesceAnalysis during switch must ALSO invoke onPipelineRebuilt in finally
        val failingCoordinator = ModelSelectionCoordinator(
            context = testContext,
            editionFeatures = fullFeatures,
            capabilityRegistry = registry,
            modelManager = RecordingModelManager().mock,
            settingsStore = settingsStore,
            modelPackageImporter = importer,
            rebuildPipeline = { error("simulated rebuild failure") },
            invalidateRecommendations = {},
            quiesceAnalysis = { quiesceCalls++ },
            runExclusive = { onRequested, block ->
                onRequested()
                block()
            },
            onPipelineRebuilt = { rebuiltWakeCalls++ },
        )
        val failedSwitch = failingCoordinator.switchActiveProvider("scene", "model:mobilenet_v2")
        assertTrue(failedSwitch.isFailure)
        assertEquals(2, quiesceCalls)
        assertEquals(2, rebuiltWakeCalls)
    }
}
