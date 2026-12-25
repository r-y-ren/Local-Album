package com.renyxin.localalbum.ui.vm

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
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
import com.renyxin.localalbum.core.plugin.PluginLoader
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.plugin.capability.AnchorCacheableSceneProvider
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.ModelReadiness
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.QualityProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.extension.ExtensionPluginRegistry
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportUnitTestFixtures
import com.renyxin.localalbum.core.plugin.modelimport.ModelPackageImporter
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.ModelSelectionCoordinator
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedProviderRegistryHelper
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.edition.EditionFeatures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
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
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PluginViewModelModelManagementTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var baseContext: Application
    private lateinit var testContext: Context
    private lateinit var filesDir: File
    private lateinit var codeCacheDir: File
    private lateinit var dsFile: File
    private lateinit var db: AppDatabase
    private lateinit var dsScope: CoroutineScope
    private lateinit var settingsStore: SettingsStore
    private lateinit var storage: ImportedModelStorage
    private lateinit var importer: ModelPackageImporter
    private lateinit var extensionRegistry: ExtensionPluginRegistry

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

    private val passthroughVerifier = object : ModelRuntimeVerifier {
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
                    it.elemType.manifestType ?: PluginManifest.TensorDataType.FLOAT32,
                    it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                )
            }
            val outputs = inspected.outputs.map {
                ModelRuntimeVerifier.ProbedTensor(
                    it.name,
                    it.elemType.manifestType ?: PluginManifest.TensorDataType.FLOAT32,
                    it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                )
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
        dsFile = File(tempFolder.newFolder("ds"), "settings.preferences_pb")
        testContext = object : ContextWrapper(baseContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = this@PluginViewModelModelManagementTest.filesDir
            override fun getCodeCacheDir(): File = this@PluginViewModelModelManagementTest.codeCacheDir
        }
        db = Room.inMemoryDatabaseBuilder(baseContext, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        settingsStore = SettingsStore(PreferenceDataStoreFactory.create(scope = dsScope, produceFile = { dsFile }))
        storage = ImportedModelStorage(filesDir, codeCacheDir)
        importer = ModelPackageImporter(
            context = testContext,
            storage = storage,
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = passthroughVerifier),
        )
        extensionRegistry = ExtensionPluginRegistry(Mockito.mock(PluginLoader::class.java), testContext)
    }

    @After
    fun tearDown() {
        db.close()
        dsScope.cancel()
    }

    private fun buildRegistry(features: EditionFeatures = fullFeatures): CapabilityRegistryV2 {
        val reg = CapabilityRegistryV2()
        reg.registerSlot(
            CapabilitySlot("face", "人脸检测与聚类", "", FaceProvider::class, "model:insightface", "🧑", true),
        )
        reg.registerProvider(
            "face",
            "model:insightface",
            object : FaceProvider {
                override val providerId = "model:insightface"
                override val displayName = "InsightFace (BuffL)"
                override val embeddingDim = 512
                override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = emptyList()
                override suspend fun release() = Unit
            },
            isDefault = true,
            providerType = ProviderType.MODEL,
        )
        reg.registerProvider(
            "face",
            "builtin:mlkit",
            object : FaceProvider {
                override val providerId = "builtin:mlkit"
                override val displayName = "ML Kit 人脸检测"
                override val embeddingDim = 512
                override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = emptyList()
                override suspend fun release() = Unit
            },
        )

        reg.registerSlot(
            CapabilitySlot("scene", "场景分类", "", SceneProvider::class, "builtin:clip_zero_shot", "🏷️", false),
        )
        reg.registerProvider(
            "scene",
            "model:mobilenet_v2",
            object : SceneProvider {
                override val providerId = "model:mobilenet_v2"
                override val displayName = "MobileNet v3"
                override val labels = listOf("nature")
                override suspend fun classify(file: File) = SceneProvider.SceneResult("nature", 0.9f)
                override suspend fun release() = Unit
            },
            providerType = ProviderType.MODEL,
        )
        reg.registerProvider(
            "scene",
            "builtin:clip_zero_shot",
            object : SceneProvider, AnchorCacheableSceneProvider {
                override val providerId = "builtin:clip_zero_shot"
                override val displayName = "CLIP 零样本场景"
                override val labels = listOf("nature")
                override val requiresSemanticEmbedding = true
                override suspend fun classify(file: File) = SceneProvider.SceneResult("nature", 0.9f)
                override suspend fun release() = Unit
                override suspend fun invalidateAnchors(spaceId: String?) = Unit
            },
            isDefault = true,
        )

        reg.registerSlot(
            CapabilitySlot("quality", "质量评估", "", QualityProvider::class, "builtin:heuristic", "⭐", false),
        )
        reg.registerProvider(
            "quality",
            "builtin:heuristic",
            object : QualityProvider {
                override val providerId = "builtin:heuristic"
                override val displayName = "启发式画质"
                override suspend fun assess(file: File) =
                    QualityProvider.QualityResult(0.8f, 0.8f, 0.5f, 0.8f, 0.8f, false)
                override suspend fun release() = Unit
            },
            isDefault = true,
        )

        if (features.allowsCapabilitySlot("semantic")) {
            reg.registerSlot(
                CapabilitySlot("semantic", "语义嵌入", "", SemanticEmbedProvider::class, "builtin:eva02_clip", "🔍", false),
            )
            reg.registerProvider(
                "semantic",
                "builtin:eva02_clip",
                object : SemanticEmbedProvider {
                    override val providerId = "builtin:eva02_clip"
                    override val displayName = "EVA02-CLIP"
                    override val embeddingDim = 512
                    override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = FloatArray(512)
                    override suspend fun embedText(query: String) = FloatArray(512)
                    override suspend fun release() = Unit
                },
                isDefault = true,
            )
            reg.updateProviderModelStatus("semantic", "builtin:eva02_clip", ModelReadiness.READY)
            reg.registerProvider(
                "semantic",
                "model:mobileclip",
                object : SemanticEmbedProvider {
                    override val providerId = "model:mobileclip"
                    override val displayName = "MobileCLIP"
                    override val embeddingDim = 512
                    override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = FloatArray(512)
                    override suspend fun embedText(query: String) = FloatArray(512)
                    override suspend fun release() = Unit
                },
                providerType = ProviderType.MODEL,
            )
        }

        if (features.allowsCapabilitySlot("ocr")) {
            reg.registerSlot(
                CapabilitySlot("ocr", "文字识别 (OCR)", "", OcrProvider::class, "model:paddleocr", "📝", false),
            )
            reg.registerProvider(
                "ocr",
                "model:paddleocr",
                object : OcrProvider {
                    override val providerId = "model:paddleocr"
                    override val displayName = "PaddleOCR"
                    override suspend fun recognize(file: File) = OcrProvider.OcrResult("")
                    override suspend fun release() = Unit
                },
                isDefault = true,
                providerType = ProviderType.MODEL,
            )
            reg.registerProvider(
                "ocr",
                "builtin:mlkit_ocr",
                object : OcrProvider {
                    override val providerId = "builtin:mlkit_ocr"
                    override val displayName = "ML Kit OCR"
                    override suspend fun recognize(file: File) = OcrProvider.OcrResult("")
                    override suspend fun release() = Unit
                },
            )
        }
        return reg
    }

    private fun buildCoordinator(
        registry: CapabilityRegistryV2,
        features: EditionFeatures = fullFeatures,
    ): ModelSelectionCoordinator {
        val mm = Mockito.mock(ModelManager::class.java)
        return ModelSelectionCoordinator(
            context = testContext,
            editionFeatures = features,
            capabilityRegistry = registry,
            modelManager = mm,
            settingsStore = settingsStore,
            modelPackageImporter = importer,
            rebuildPipeline = {
                PluginAnalysisPipeline.create(
                    plan = AnalysisStagePlan(
                        planType = AnalysisPlanType.ENHANCEMENT,
                        stages = listOf(
                            object : AnalysisStage {
                                override val stageId = AnalysisStage.STAGE_SEMANTIC
                                override val stageType = StageType.BUILTIN
                                override val displayName = "Semantic"
                                override val dependencies = emptyList<String>()
                                override suspend fun execute(filePaths: List<String>, progressCallback: suspend (Int, Int) -> Unit) =
                                    StageResult(filePaths.size, 0)
                                override suspend fun executeEnhanced(filePaths: List<String>, enhancedCallback: EnhancedProgressCallback) =
                                    StageResult(filePaths.size, 0)
                            },
                        ),
                        scopeParts = listOf("semantic=${registry.getActiveProviderId("semantic")}"),
                        legacyScopeParts = emptyList(),
                        claimLegacyFullAnalysisTasks = false,
                    ),
                    analysisStateDao = db.analysisStateDao(),
                    progressManager = ProgressManager(),
                )
            },
            invalidateRecommendations = {},
            invalidateVectorIndex = {},
            quiesceAnalysis = {},
            runExclusive = { _, block -> block() },
        )
    }

    private suspend fun awaitIdle(vm: PluginViewModel, condition: () -> Boolean = { true }) {
        withTimeout(5_000L) {
            while (true) {
                ShadowLooper.idleMainLooper()
                if (!vm.busyOperation.value && condition()) break
                delay(15L)
            }
        }
    }

    @Test
    fun `managedSlots covers exact 4 slots, handles SAF import success and adversarial rejection without residue`() = runBlocking {
        val registry = buildRegistry()
        val coordinator = buildCoordinator(registry)
        val vm = PluginViewModel(
            appContext = testContext,
            database = db,
            capabilityRegistry = registry,
            extensionRegistry = extensionRegistry,
            modelSelectionCoordinator = coordinator,
            modelPackageImporter = importer,
            editionFeatures = fullFeatures,
            ioDispatcher = Dispatchers.IO,
        )

        // 1. Exact 4 slots in order, excluding "quality"; before importing, each slot exposes ONLY its default model
        assertEquals(
            listOf("semantic", "scene", "face", "ocr"),
            vm.managedSlots.value.map { it.slotId },
        )
        assertFalse(vm.managedSlots.value.any { it.slotId == "quality" })
        vm.managedSlots.value.forEach { slot ->
            assertEquals("Default-only slot ${slot.slotId} must show exactly 1 model", 1, slot.providers.size)
            assertTrue("Only default provider should appear before import in ${slot.slotId}", slot.providers.single().isDefault)
            assertFalse("hasSelectableOptions must be false before import in ${slot.slotId}", slot.hasSelectableOptions)
            assertEquals(0, slot.importedCount)
        }

        val cr = Shadows.shadowOf(baseContext.contentResolver)

        // 2. Adversarial Zip Slip / Custom Op ONNX -> rejected with Error and zero residue
        val customOpZip = ModelImportUnitTestFixtures.createCustomOpOnnxZipPackage(
            tempFolder.newFile("custom_op.zip"),
        )
        val badUri = Uri.parse("content://test/custom_op.zip")
        cr.registerInputStream(badUri, ByteArrayInputStream(customOpZip.readBytes()))

        vm.importModelPackage(badUri)
        awaitIdle(vm) { vm.importState.value is PluginViewModel.ModelImportUiState.Error }
        assertTrue(vm.importState.value is PluginViewModel.ModelImportUiState.Error)
        assertEquals(0L, vm.totalImportedBytes.value)
        assertTrue(importer.listImportedModels().isEmpty())

        // 3. Valid semantic .zip -> imported, NOT auto-activated, visible in managedSlots with version & size
        val validSemZip = ModelImportUnitTestFixtures.createValidSemanticZip(tempFolder.newFile("sem_valid.zip"))
        val goodUri = Uri.parse("content://test/sem_valid.zip")
        cr.registerInputStream(goodUri, ByteArrayInputStream(validSemZip.readBytes()))

        vm.importModelPackage(goodUri)
        awaitIdle(vm) { vm.importState.value is PluginViewModel.ModelImportUiState.Success }

        val success = vm.importState.value as PluginViewModel.ModelImportUiState.Success
        val importedId = success.record.providerId
        assertEquals("semantic", vm.selectedSlotId.value)
        assertEquals("builtin:eva02_clip", registry.getActiveProviderId("semantic"))
        assertTrue(vm.totalImportedBytes.value > 0L)

        val semanticSlot = vm.managedSlots.value.first { it.slotId == "semantic" }
        val importedUi = semanticSlot.providers.firstOrNull { it.providerId == importedId }
        assertNotNull(importedUi)
        assertTrue(importedUi!!.isImported)
        assertFalse(importedUi.isActive)
        assertEquals(success.record.modelVersion, importedUi.modelVersion)
        assertEquals(success.record.totalBytes, importedUi.storageBytes)
    }

    @Test
    fun `switchProvider, fallbackToDefault, deleteImportedModel, pendingRebuildStages, and persistence work without auto-enqueue`() = runBlocking {
        val registry = buildRegistry()
        val coordinator = buildCoordinator(registry)
        val vm = PluginViewModel(
            appContext = testContext,
            database = db,
            capabilityRegistry = registry,
            extensionRegistry = extensionRegistry,
            modelSelectionCoordinator = coordinator,
            modelPackageImporter = importer,
            editionFeatures = fullFeatures,
            ioDispatcher = Dispatchers.IO,
        )

        val validSemZip = ModelImportUnitTestFixtures.createValidSemanticZip(tempFolder.newFile("sem_switch.zip"))
        val cr = Shadows.shadowOf(baseContext.contentResolver)
        val semUri = Uri.parse("content://test/sem_switch.zip")
        cr.registerInputStream(semUri, ByteArrayInputStream(validSemZip.readBytes()))

        vm.importModelPackage(semUri)
        awaitIdle(vm) { vm.importState.value is PluginViewModel.ModelImportUiState.Success }
        val importedId = (vm.importState.value as PluginViewModel.ModelImportUiState.Success).record.providerId

        // 1. Activate imported semantic model -> updates active, coreFeatureStatuses, pendingRebuildStages, NO WorkManager job
        vm.switchProvider("semantic", importedId)
        awaitIdle(vm) {
            vm.managedSlots.value.first { it.slotId == "semantic" }.activeProviderId == importedId
        }
        val semSlotAfterSwitch = vm.managedSlots.value.first { it.slotId == "semantic" }
        assertFalse(semSlotAfterSwitch.isDefault)
        assertTrue(semSlotAfterSwitch.canFallbackToDefault)
        assertEquals(
            setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE),
            vm.pendingRebuildStages.value,
        )
        val semanticCore = vm.coreFeatureStatuses.value.first { it.featureId == "semantic" }
        assertEquals(semSlotAfterSwitch.activeDisplayName, semanticCore.modelDetail)

        // Verify activateProvider on NOT_DOWNLOADED model:mobileclip switches WITHOUT remote download
        vm.activateProvider("semantic", "model:mobileclip")
        awaitIdle(vm) {
            vm.managedSlots.value.first { it.slotId == "semantic" }.activeProviderId == "model:mobileclip"
        }

        // Verify ZERO WorkManager tasks enqueued
        val workInfos = WorkManager.getInstance(baseContext).getWorkInfosForUniqueWork("analysis_task_queue").get()
        assertTrue("Switching models must NEVER auto-enqueue AnalysisWorker", workInfos.isEmpty())

        // 2. Fallback to default -> restores builtin:eva02_clip
        vm.fallbackToDefault("semantic")
        awaitIdle(vm) {
            vm.managedSlots.value.first { it.slotId == "semantic" }.activeProviderId == "builtin:eva02_clip"
        }
        assertEquals("EVA02-CLIP 已就绪", vm.coreFeatureStatuses.value.first { it.featureId == "semantic" }.modelDetail)

        // 3. Switch back to imported, recreate ViewModel (simulating restart) -> persistence restores activeProviderId
        vm.switchProvider("semantic", importedId)
        awaitIdle(vm) {
            vm.managedSlots.value.first { it.slotId == "semantic" }.activeProviderId == importedId
        }

        val freshRegistry = buildRegistry()
        ImportedProviderRegistryHelper.registerImportedProviders(testContext, freshRegistry, storage, fullFeatures)
        val persisted = settingsStore.getActiveProviderIdsSnapshot()
        for ((slotId, pId) in persisted) {
            freshRegistry.activateProvider(slotId, pId)
        }
        val freshCoordinator = buildCoordinator(freshRegistry)
        val freshVm = PluginViewModel(
            appContext = testContext,
            database = db,
            capabilityRegistry = freshRegistry,
            extensionRegistry = extensionRegistry,
            modelSelectionCoordinator = freshCoordinator,
            modelPackageImporter = importer,
            editionFeatures = fullFeatures,
            ioDispatcher = Dispatchers.IO,
        )
        awaitIdle(freshVm) { freshVm.totalImportedBytes.value > 0L }
        assertEquals(importedId, freshVm.managedSlots.value.first { it.slotId == "semantic" }.activeProviderId)
        assertTrue(AnalysisStage.STAGE_SEMANTIC in freshVm.pendingRebuildStages.value)

        // 4. Delete active imported model -> auto-fallback to builtin:eva02_clip, frees storage, refuses builtin deletion
        freshVm.deleteImportedModel("semantic", "builtin:eva02_clip")
        assertTrue(freshRegistry.hasProvider("semantic", "builtin:eva02_clip"))

        freshVm.deleteImportedModel("semantic", importedId)
        awaitIdle(freshVm) {
            freshVm.managedSlots.value.first { it.slotId == "semantic" }.activeProviderId == "builtin:eva02_clip" &&
                freshVm.totalImportedBytes.value == 0L
        }
        assertFalse(freshRegistry.hasProvider("semantic", importedId))
        assertTrue(importer.listImportedModels().isEmpty())
    }

    @Test
    fun `disabled editionFeatures fails closed for managedSlots and all mutation actions`() = runBlocking {
        val registry = buildRegistry(liteFeatures)
        val coordinator = buildCoordinator(registry, liteFeatures)
        val vm = PluginViewModel(
            appContext = testContext,
            database = db,
            capabilityRegistry = registry,
            extensionRegistry = extensionRegistry,
            modelSelectionCoordinator = coordinator,
            modelPackageImporter = importer,
            editionFeatures = liteFeatures,
            ioDispatcher = Dispatchers.IO,
        )

        assertTrue(vm.managedSlots.value.isEmpty())
        vm.importModelPackage(Uri.parse("content://test/any.zip"))
        assertTrue(vm.importState.value is PluginViewModel.ModelImportUiState.Error)

        vm.switchProvider("face", "builtin:mlkit")
        assertEquals("model:insightface", registry.getActiveProviderId("face"))

        vm.fallbackToDefault("face")
        vm.deleteImportedModel("face", "model:insightface")
        assertEquals("model:insightface", registry.getActiveProviderId("face"))
    }

    @Test
    fun `refreshImportedModels serializes via operationMutex with concurrent importModelPackage`() = runBlocking {
        val registry = buildRegistry()
        val coordinator = buildCoordinator(registry)

        // Dispatch #1 = VM init refresh; Dispatch #2 = explicit refreshImportedModels() (blocked until released);
        // Dispatch #3 = refresh inside importModelPackage() after import completes.
        val dispatchCount = AtomicInteger(0)
        val firstRefreshFinished = CompletableDeferred<Unit>()
        val secondRefreshEntered = CompletableDeferred<Unit>()
        val releaseSecondRefresh = CompletableDeferred<Unit>()
        val gatedIoDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val seq = dispatchCount.incrementAndGet()
                Dispatchers.IO.dispatch(context) {
                    try {
                        if (seq == 2) {
                            secondRefreshEntered.complete(Unit)
                            runBlocking { releaseSecondRefresh.await() }
                        }
                        block.run()
                    } finally {
                        if (seq == 1) {
                            firstRefreshFinished.complete(Unit)
                        }
                    }
                }
            }
        }

        val vm = PluginViewModel(
            appContext = testContext,
            database = db,
            capabilityRegistry = registry,
            extensionRegistry = extensionRegistry,
            modelSelectionCoordinator = coordinator,
            modelPackageImporter = importer,
            editionFeatures = fullFeatures,
            ioDispatcher = gatedIoDispatcher,
        )
        withTimeout(10_000L) {
            while (!firstRefreshFinished.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        awaitIdle(vm) { dispatchCount.get() >= 1 }

        val validSemZip = ModelImportUnitTestFixtures.createValidSemanticZip(tempFolder.newFile("sem_mutex.zip"))
        val cr = Shadows.shadowOf(baseContext.contentResolver)
        val semUri = Uri.parse("content://test/sem_mutex.zip")
        cr.registerInputStream(semUri, ByteArrayInputStream(validSemZip.readBytes()))

        // Start refreshImportedModels(), pump MainLooper so coroutine enters ioDispatcher holding operationMutex
        vm.refreshImportedModels()
        withTimeout(10_000L) {
            while (!secondRefreshEntered.isCompleted) {
                ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }

        // Start importModelPackage() while refreshImportedModels() holds operationMutex
        vm.importModelPackage(semUri)
        ShadowLooper.idleMainLooper()
        delay(50L)
        // Must still be waiting on operationMutex (neither committed nor failed)
        assertTrue(importer.listImportedModels().isEmpty())
        assertTrue(vm.importState.value is PluginViewModel.ModelImportUiState.Importing)

        releaseSecondRefresh.complete(Unit)
        awaitIdle(vm) { vm.importState.value is PluginViewModel.ModelImportUiState.Success }

        assertTrue(vm.totalImportedBytes.value > 0L)
        assertEquals(1, importer.listImportedModels().size)
    }
}
