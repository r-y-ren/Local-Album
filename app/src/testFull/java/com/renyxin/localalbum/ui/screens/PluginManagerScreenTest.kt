package com.renyxin.localalbum.ui.screens

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.core.app.ActivityOptionsCompat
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
import com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline
import com.renyxin.localalbum.core.pipeline.ProgressManager
import com.renyxin.localalbum.core.pipeline.StageResult
import com.renyxin.localalbum.core.pipeline.StageType
import android.graphics.Bitmap
import com.renyxin.localalbum.core.plugin.FeatureSchema
import com.renyxin.localalbum.core.plugin.GenerativePlugin
import com.renyxin.localalbum.core.plugin.PluginContext
import com.renyxin.localalbum.core.plugin.PluginInput
import com.renyxin.localalbum.core.plugin.PluginLoader
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.plugin.PluginOutput
import com.renyxin.localalbum.core.plugin.capability.AnchorCacheableSceneProvider
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.ModelReadiness
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.extension.ExtensionPluginRegistry
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportUnitTestFixtures
import com.renyxin.localalbum.core.plugin.modelimport.ModelPackageImporter
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.ModelSelectionCoordinator
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.edition.EditionFeatures
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.ui.vm.PluginViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    application = Application::class,
    qualifiers = "w412dp-h915dp-xhdpi",
)
class PluginManagerScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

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
    private lateinit var registry: CapabilityRegistryV2
    private lateinit var coordinator: ModelSelectionCoordinator
    private lateinit var viewModel: PluginViewModel
    private lateinit var activityResultRegistryOwner: TestOpenDocumentRegistryOwner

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

    private class TestOpenDocumentRegistryOwner : ActivityResultRegistryOwner {
        val openDocumentQueue = ArrayDeque<Uri?>()
        var lastMimeTypes: Array<String>? = null

        override val activityResultRegistry: ActivityResultRegistry = object : ActivityResultRegistry() {
            @Suppress("UNCHECKED_CAST")
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                if (contract is ActivityResultContracts.OpenDocument) {
                    lastMimeTypes = input as? Array<String>
                    val next = if (openDocumentQueue.isNotEmpty()) openDocumentQueue.removeFirst() else null
                    dispatchResult(requestCode, next as O)
                } else {
                    dispatchResult(requestCode, null as O)
                }
            }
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
        testContext = object : ContextWrapper(baseContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = this@PluginManagerScreenTest.filesDir
            override fun getCodeCacheDir(): File = this@PluginManagerScreenTest.codeCacheDir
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
        registry = buildRegistry()
        coordinator = buildCoordinator(registry)
        val extensionRegistry = ExtensionPluginRegistry(Mockito.mock(PluginLoader::class.java), testContext)
        val inswapperManifest = PluginManifest(
            pluginId = "plugin.inswapper",
            name = "InSwapper",
            taskType = PluginManifest.TaskType.GENERATIVE,
            modelFormat = PluginManifest.ModelFormat.ONNX,
            modelFilePath = "inswapper_128.onnx",
            entryClass = "com.test.InSwapper",
            inputTensors = emptyList(),
            outputTensors = emptyList(),
            description = "InSwapper",
        )
        extensionRegistry.registerBuiltin(
            object : GenerativePlugin {
                override fun getId() = "plugin.inswapper"
                override fun getManifest() = inswapperManifest
                override fun getInputSchema() = emptyList<FeatureSchema.FieldSpec>()
                override fun getOutputSchema() = FeatureSchema(
                    pluginId = "plugin.inswapper",
                    featureType = "generative",
                    fields = emptyList(),
                )
                override fun isReady() = true
                override suspend fun initialize(context: Context, pluginContext: PluginContext) = Unit
                override suspend fun release() = Unit
                override suspend fun execute(input: PluginInput): PluginOutput.ImageOutput =
                    PluginOutput.ImageOutput(
                        bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888),
                        sourcePath = "test.jpg",
                    )
            },
            inswapperManifest,
        )
        viewModel = PluginViewModel(
            appContext = testContext,
            database = db,
            capabilityRegistry = registry,
            extensionRegistry = extensionRegistry,
            modelSelectionCoordinator = coordinator,
            modelPackageImporter = importer,
            editionFeatures = fullFeatures,
            ioDispatcher = Dispatchers.IO,
        )
        activityResultRegistryOwner = TestOpenDocumentRegistryOwner()
    }

    @After
    fun tearDown() {
        db.close()
        dsScope.cancel()
    }

    private fun buildRegistry(): CapabilityRegistryV2 {
        val reg = CapabilityRegistryV2()
        reg.registerSlot(CapabilitySlot("face", "人脸检测与聚类", "", FaceProvider::class, "model:insightface", "🧑", true))
        reg.registerProvider(
            "face",
            "model:insightface",
            object : FaceProvider {
                override val providerId = "model:insightface"
                override val displayName = "InsightFace (BuffL)"
                override val embeddingDim = 512
                override val supportsFivePointLandmarks = true
                override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = emptyList()
                override suspend fun release() = Unit
            },
            isDefault = true,
            providerType = ProviderType.MODEL,
        )
        reg.updateProviderModelStatus("face", "model:insightface", ModelReadiness.READY)

        reg.registerSlot(CapabilitySlot("scene", "场景分类", "", SceneProvider::class, "builtin:clip_zero_shot", "🏷️", false))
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

        reg.registerSlot(CapabilitySlot("semantic", "语义嵌入", "", SemanticEmbedProvider::class, "builtin:eva02_clip", "🔍", false))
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

        reg.registerSlot(CapabilitySlot("ocr", "文字识别 (OCR)", "", OcrProvider::class, "model:paddleocr", "📝", false))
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
        return reg
    }

    private fun buildCoordinator(reg: CapabilityRegistryV2): ModelSelectionCoordinator {
        val mm = Mockito.mock(ModelManager::class.java)
        return ModelSelectionCoordinator(
            context = testContext,
            editionFeatures = fullFeatures,
            capabilityRegistry = reg,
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
                        scopeParts = listOf("semantic=${reg.getActiveProviderId("semantic")}"),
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

    private fun pump() {
        ShadowLooper.idleMainLooper()
        composeRule.mainClock.advanceTimeBy(100L)
        ShadowLooper.idleMainLooper()
    }

    private fun waitUntil(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            pump()
            if (predicate()) return
            if (System.nanoTime() >= deadline) {
                throw AssertionError(
                    "Timed out after ${timeoutMs}ms waiting for UI condition " +
                        "(activeSem=${registry.getActiveProviderId("semantic")}, " +
                        "pending=${viewModel.pendingRebuildStages.value}, " +
                        "busy=${viewModel.busyOperation.value}, " +
                        "msg=${viewModel.message.value})",
                )
            }
            Thread.sleep(15L)
        }
    }

    private fun waitForTag(tag: String) {
        waitUntil {
            !viewModel.busyOperation.value &&
                composeRule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes(false).isNotEmpty()
        }
    }

    private fun waitForText(text: String, substring: Boolean = false) {
        waitUntil {
            composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes(false).isNotEmpty()
        }
    }

    private fun hasVerticalScroll(): SemanticsMatcher =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)

    private fun scrollToTag(tag: String) {
        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasTestTag(tag))
        pump()
    }

    private fun scrollToClickableTag(tag: String) {
        scrollToTag(tag)
        val node = composeRule.onAllNodes(hasTestTag(tag))
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
            .firstOrNull()
        val listNodes = composeRule.onAllNodes(hasVerticalScroll())
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        if (node != null && listNodes.isNotEmpty()) {
            val listBounds = listNodes.first().boundsInRoot
            // Keep button well above bottom SnackbarHost / Scaffold padding (~88dp = ~176-264px)
            if (node.boundsInRoot.bottom > listBounds.bottom - 260f) {
                composeRule.onNode(hasVerticalScroll()).performTouchInput {
                    swipeUp(
                        startY = height * 0.65f,
                        endY = height * 0.40f,
                        durationMillis = 400L,
                    )
                }
                pump()
                if (composeRule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes(false).isEmpty()) {
                    scrollToTag(tag)
                }
            }
        }
    }

    @Test
    fun safImport_switch_rebuildBanner_deleteFallback_and_fallbackToDefault_endToEndUi() {
        var navigatedToMaintenance = false
        var navigatedToFaceSwap = false
        var navigatedBack = false

        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides activityResultRegistryOwner) {
                MaterialTheme {
                    PluginManagerScreen(
                        viewModel = viewModel,
                        onNavigateToFaceSwap = { navigatedToFaceSwap = true },
                        onNavigateToAnalysisMaintenance = { navigatedToMaintenance = true },
                        onBack = { navigatedBack = true },
                    )
                }
            }
        }

        // 1. Initial viewport: compact list layout, zero confusing labels, zero unimported ghost options
        waitForText("AI 插件管理")
        composeRule.onNodeWithContentDescription("返回").assertIsDisplayed()
        assertTrue(
            "PluginManagerScreen must use ArrowBack icon rather than Text('返回')",
            composeRule.onAllNodesWithText("返回").fetchSemanticsNodes(false).isEmpty(),
        )
        assertTrue(
            "PluginManagerScreen must remove legacy '核心功能模型状态' info dump",
            composeRule.onAllNodesWithText("核心功能模型状态").fetchSemanticsNodes(false).isEmpty(),
        )
        assertTrue(
            "PluginManagerScreen must NOT render confusing '未就绪' badge",
            composeRule.onAllNodesWithText("未就绪").fetchSemanticsNodes(false).isEmpty(),
        )
        assertTrue(
            "PluginManagerScreen must NOT render confusing '未预置模型' badge",
            composeRule.onAllNodesWithText("未预置模型").fetchSemanticsNodes(false).isEmpty(),
        )
        assertTrue(
            "PluginManagerScreen must NOT render confusing '内置模型' label",
            composeRule.onAllNodesWithText("内置模型").fetchSemanticsNodes(false).isEmpty(),
        )
        assertTrue(
            "Unimported non-default models must be hidden before import",
            composeRule.onAllNodesWithTag("provider_row_scene_model:mobilenet_v2").fetchSemanticsNodes(false).isEmpty(),
        )
        assertTrue(
            "Unimported non-default models must be hidden before import",
            composeRule.onAllNodesWithTag("provider_row_semantic_model:mobileclip").fetchSemanticsNodes(false).isEmpty(),
        )
        composeRule.onNodeWithTag("saf_import_card").assertIsDisplayed()
        composeRule.onNodeWithText("本地导入模型包 (.zip)").assertIsDisplayed()

        // Verify all 4 slots render as compact list items and quality slot is absent
        listOf(
            "semantic" to "语义检索",
            "scene" to "场景识别",
            "face" to "人脸识别与聚类",
            "ocr" to "文字识别",
        ).forEach { (slotId, title) ->
            scrollToTag("slot_card_$slotId")
            composeRule.onNodeWithTag("slot_card_$slotId").assertIsDisplayed()
            composeRule.onNodeWithText(title).assertIsDisplayed()
        }
        assertTrue(
            "quality slot card must NEVER exist in PluginManagerScreen",
            composeRule.onAllNodesWithTag("slot_card_quality").fetchSemanticsNodes(false).isEmpty(),
        )

        // Tapping a default-only slot reveals a concise import hint (no fake options)
        scrollToClickableTag("slot_card_ocr")
        composeRule.onNodeWithTag("slot_card_ocr").performClick()
        pump()
        assertEquals("ocr", viewModel.selectedSlotId.value)
        waitForText("当前仅使用默认内置模型", substring = true)

        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasText("进入换脸"))
        pump()
        composeRule.onNodeWithText("换脸功能").assertIsDisplayed()
        composeRule.onNodeWithText("进入换脸").assertIsDisplayed().assertIsEnabled()

        // 2. Invalid SAF .zip -> shows error banner and leaves zero residue
        val cr = Shadows.shadowOf(baseContext.contentResolver)
        val badZip = ModelImportUnitTestFixtures.createCustomOpOnnxZipPackage(tempFolder.newFile("bad_custom.zip"))
        val badUri = Uri.parse("content://saf/bad_custom.zip")
        cr.registerInputStream(badUri, ByteArrayInputStream(badZip.readBytes()))
        activityResultRegistryOwner.openDocumentQueue.addLast(badUri)

        scrollToClickableTag("saf_import_button")
        waitUntil { !viewModel.busyOperation.value }
        composeRule.onNodeWithTag("saf_import_button").assertIsEnabled().performClick()
        waitForTag("saf_import_error")
        composeRule.onNodeWithTag("saf_import_error").assertIsDisplayed()
        assertTrue(importer.listImportedModels().isEmpty())

        // 3. Valid semantic SAF .zip -> shows success banner & new model row (not auto-activated)
        val semZip = ModelImportUnitTestFixtures.createValidSemanticZip(tempFolder.newFile("ui_sem.zip"))
        val semUri = Uri.parse("content://saf/ui_sem.zip")
        cr.registerInputStream(semUri, ByteArrayInputStream(semZip.readBytes()))
        activityResultRegistryOwner.openDocumentQueue.addLast(semUri)

        scrollToClickableTag("saf_import_button")
        composeRule.onNodeWithTag("saf_import_button").assertIsEnabled().performClick()
        waitForTag("saf_import_success")
        val importedId = (viewModel.importState.value as PluginViewModel.ModelImportUiState.Success).record.providerId
        assertEquals("builtin:eva02_clip", registry.getActiveProviderId("semantic"))

        // 4. Switch semantic slot to imported model -> active updates, rebuild banner shows exact stages, zero WorkManager auto-enqueue
        val switchTag = "switch_semantic_$importedId"
        scrollToClickableTag(switchTag)
        composeRule.onNodeWithTag(switchTag).assertIsEnabled().performClick()
        waitUntil {
            !viewModel.busyOperation.value &&
                registry.getActiveProviderId("semantic") == importedId &&
                viewModel.pendingRebuildStages.value.isNotEmpty()
        }

        waitForTag("pending_rebuild_banner")
        composeRule.onNodeWithText("模型已变更，建议手动重建受影响阶段").assertIsDisplayed()
        composeRule.onNode(
            hasText("语义索引", substring = true) and hasAnyAncestor(hasTestTag("pending_rebuild_banner")),
        ).assertIsDisplayed()
        composeRule.onNode(
            hasText("场景识别", substring = true) and hasAnyAncestor(hasTestTag("pending_rebuild_banner")),
        ).assertIsDisplayed()
        composeRule.onNodeWithText("不会自动重跑", substring = true).assertIsDisplayed()

        // Zero auto-enqueue in WorkManager
        val workInfos = WorkManager.getInstance(baseContext).getWorkInfosForUniqueWork("analysis_task_queue").get()
        assertTrue(workInfos.isEmpty())

        // Clicking "前往按阶段重建" invokes maintenance navigation callback
        composeRule.onNodeWithText("前往按阶段重建").performClick()
        assertTrue(navigatedToMaintenance)

        // Clicking "暂不提示" dismisses the banner
        composeRule.onNodeWithText("暂不提示").performClick()
        waitUntil {
            composeRule.onAllNodes(hasTestTag("pending_rebuild_banner")).fetchSemanticsNodes(false).isEmpty()
        }

        // 5. Delete active imported model -> confirmation dialog -> confirms -> auto-fallback to builtin:eva02_clip + rebuild banner
        val deleteTag = "delete_semantic_$importedId"
        scrollToClickableTag(deleteTag)
        composeRule.onNodeWithTag(deleteTag).assertIsEnabled().performClick()
        waitForText("删除已导入模型？")
        composeRule.onNodeWithText("确认删除").assertIsEnabled().performClick()

        waitUntil {
            !viewModel.busyOperation.value &&
                registry.getActiveProviderId("semantic") == "builtin:eva02_clip" &&
                importer.listImportedModels().isEmpty()
        }
        waitForTag("pending_rebuild_banner")
        composeRule.onNodeWithText("暂不提示").performClick()
        waitUntil {
            composeRule.onAllNodes(hasTestTag("pending_rebuild_banner")).fetchSemanticsNodes(false).isEmpty()
        }

        // 6. Import a scene .zip, switch to it, then click "恢复默认" -> restores default
        val sceneZip = ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("ui_scene.zip"))
        val sceneUri = Uri.parse("content://saf/ui_scene.zip")
        cr.registerInputStream(sceneUri, ByteArrayInputStream(sceneZip.readBytes()))
        activityResultRegistryOwner.openDocumentQueue.addLast(sceneUri)

        scrollToClickableTag("saf_import_button")
        waitUntil { !viewModel.busyOperation.value }
        composeRule.onNodeWithTag("saf_import_button").assertIsEnabled().performClick()
        waitUntil {
            !viewModel.busyOperation.value &&
                viewModel.managedSlots.value.first { it.slotId == "scene" }.importedCount == 1
        }
        val importedSceneId = viewModel.managedSlots.value
            .first { it.slotId == "scene" }
            .providers.first { it.isImported }
            .providerId
        val switchSceneTag = "switch_scene_$importedSceneId"
        scrollToClickableTag(switchSceneTag)
        composeRule.onNodeWithTag(switchSceneTag).assertIsEnabled().performClick()
        waitUntil {
            !viewModel.busyOperation.value &&
                registry.getActiveProviderId("scene") == importedSceneId
        }
        waitForTag("pending_rebuild_banner")
        scrollToClickableTag("fallback_scene")
        composeRule.onNodeWithTag("fallback_scene").assertIsEnabled().performClick()
        waitUntil {
            !viewModel.busyOperation.value &&
                registry.getActiveProviderId("scene") == "builtin:clip_zero_shot"
        }

        // 7. Existing navigation callbacks work cleanly
        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasText("进入换脸"))
        pump()
        composeRule.onNodeWithText("进入换脸").performClick()
        assertTrue(navigatedToFaceSwap)
        composeRule.onNodeWithContentDescription("返回").performClick()
        assertTrue(navigatedBack)
        assertTrue(navigatedToMaintenance)
    }

    private fun assertSingleLineNotTruncated(text: String) {
        val node = composeRule.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode()
        val textLayoutResults = mutableListOf<TextLayoutResult>()
        val action = node.config[SemanticsActions.GetTextLayoutResult].action
            ?: throw AssertionError("Missing GetTextLayoutResult semantics action for '$text'")
        assertTrue("GetTextLayoutResult failed for '$text'", action.invoke(textLayoutResults))
        assertTrue("Empty TextLayoutResult for '$text'", textLayoutResults.isNotEmpty())
        val layout = textLayoutResults.first()
        val renderedLineWidth = layout.getLineRight(0) - layout.getLineLeft(0)
        assertEquals("Expected lineCount == 1 for '$text'", 1, layout.lineCount)
        assertEquals(
            "Expected full string on line 0 without truncation for '$text'",
            text.length,
            layout.getLineEnd(0),
        )
        assertFalse("Expected !isLineEllipsized(0) for '$text'", layout.isLineEllipsized(0))
        assertFalse("Expected !didOverflowHeight for '$text'", layout.didOverflowHeight)
        assertTrue(
            "Expected rendered line width ($renderedLineWidth) <= layout width (${layout.size.width}) for '$text'",
            renderedLineWidth <= layout.size.width + 0.5f,
        )
        val rootBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected '$text' left (${node.boundsInRoot.left}) >= root left (${rootBounds.left})",
            node.boundsInRoot.left >= rootBounds.left - 1f,
        )
        assertTrue(
            "Expected '$text' right (${node.boundsInRoot.right}) <= root right (${rootBounds.right})",
            node.boundsInRoot.right <= rootBounds.right + 1f,
        )
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-xhdpi")
    fun faceSwapExtensionCard_narrow360dpAndLargeFontScale_neverTruncatesStatusPill() {
        registry.registerProvider(
            "face",
            "builtin:mlkit",
            object : FaceProvider {
                override val providerId = "builtin:mlkit"
                override val displayName = "ML Kit 人脸检测"
                override val embeddingDim = 0
                override val supportsFivePointLandmarks = false
                override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = emptyList()
                override suspend fun release() = Unit
            },
            providerType = ProviderType.BUILTIN,
        )

        var fontScaleState by mutableFloatStateOf(1.0f)
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides activityResultRegistryOwner,
                LocalDensity provides Density(density = baseDensity.density, fontScale = fontScaleState),
            ) {
                MaterialTheme {
                    PluginManagerScreen(
                        viewModel = viewModel,
                        onNavigateToFaceSwap = {},
                        onBack = {},
                    )
                }
            }
        }

        // 1. Default READY state ("按需可用") at 360dp, fontScale = 1.0f and 1.3f
        waitForText("按需可用")
        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasText("进入换脸"))
        pump()
        assertSingleLineNotTruncated("换脸功能")
        assertSingleLineNotTruncated("按需可用")
        assertSingleLineNotTruncated("进入换脸")

        fontScaleState = 1.3f
        pump()
        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasText("进入换脸"))
        pump()
        assertSingleLineNotTruncated("换脸功能")
        assertSingleLineNotTruncated("按需可用")
        assertSingleLineNotTruncated("进入换脸")

        // 2. Switch face slot to builtin:mlkit -> incompatible state ("需兼容人脸模型") at 360dp, fontScale = 1.3f and 1.0f
        viewModel.switchProvider("face", "builtin:mlkit")
        waitUntil {
            !viewModel.busyOperation.value &&
                registry.getActiveProviderId("face") == "builtin:mlkit" &&
                viewModel.faceSwapExtensionState.value.statusText == "需兼容人脸模型"
        }

        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasText("进入换脸"))
        pump()
        assertSingleLineNotTruncated("换脸功能")
        assertSingleLineNotTruncated("需兼容人脸模型")
        assertSingleLineNotTruncated("进入换脸")

        fontScaleState = 1.0f
        pump()
        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasText("进入换脸"))
        pump()
        assertSingleLineNotTruncated("换脸功能")
        assertSingleLineNotTruncated("需兼容人脸模型")
        assertSingleLineNotTruncated("进入换脸")
    }

    @Test
    fun textCompanionSection_rendersInModelList_importsViaDedicatedOrUnifiedSaf_andDeletesCleanly() {
        val modelsRoot = tempFolder.newFolder("companion_models")
        val companionRegistry = TextCompanionRegistry(
            modelsRootDir = modelsRoot,
            sessionFactory = object : TextCompanionRegistry.CompanionSessionFactory {
                override fun openSession(spaceId: String, textModelFile: File) =
                    object : TextCompanionRegistry.CompanionSessionHandle {
                        override val inputNames = setOf("input_ids", "attention_mask")
                        override fun inputDataType(inputName: String) = PluginManifest.TensorDataType.INT64
                        override fun run(inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>) =
                            Array(1) { FloatArray(768) { 0.1f } }
                        override fun close() = Unit
                    }
            },
            zipValidator = ZipModelSecurityValidator(),
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = passthroughVerifier),
            tempStagingRootDir = tempFolder.newFolder("companion_staging"),
        )
        val extensionRegistry = ExtensionPluginRegistry(Mockito.mock(PluginLoader::class.java), testContext)
        val companionVm = PluginViewModel(
            appContext = testContext,
            database = db,
            capabilityRegistry = registry,
            extensionRegistry = extensionRegistry,
            modelSelectionCoordinator = coordinator,
            modelPackageImporter = importer,
            editionFeatures = fullFeatures,
            ioDispatcher = Dispatchers.IO,
            textCompanionLookup = companionRegistry,
        )

        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides activityResultRegistryOwner) {
                MaterialTheme {
                    PluginManagerScreen(
                        viewModel = companionVm,
                        onNavigateToFaceSwap = {},
                        onBack = {},
                    )
                }
            }
        }

        scrollToTag("slot_card_text_companion")
        composeRule.onNodeWithTag("slot_card_text_companion").assertIsDisplayed()
        composeRule.onNodeWithText("文本伴侣").assertIsDisplayed()

        // Expand empty companion card and verify unified SAF guide (no redundant inner import button)
        scrollToClickableTag("slot_card_text_companion")
        composeRule.onNodeWithTag("slot_card_text_companion").performClick()
        pump()
        waitForText("点击上方「本地导入模型包 (.zip)」导入", substring = true)
        assertTrue(
            "Redundant inner companion import button must not exist in empty state",
            composeRule.onAllNodes(hasTestTag("import_text_companion_button")).fetchSemanticsNodes(false).isEmpty(),
        )

        // Import companion via top unified SAF button (auto-routes mode=text_only_companion to TextCompanionRegistry)
        val companionZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("xlmr_companion.zip"),
            providerId = "imported:semantic:xlmr_large",
            modelId = "xlmr-large-vith14",
            displayName = "XLM-R Large Companion",
        )
        val cr = Shadows.shadowOf(baseContext.contentResolver)
        val companionUri = Uri.parse("content://saf/xlmr_companion.zip")
        cr.registerInputStream(companionUri, ByteArrayInputStream(companionZip.readBytes()))
        activityResultRegistryOwner.openDocumentQueue.addLast(companionUri)

        scrollToClickableTag("saf_import_button")
        composeRule.onNodeWithTag("saf_import_button").assertIsEnabled().performClick()
        waitUntil {
            !companionVm.busyOperation.value &&
                companionVm.importState.value !is PluginViewModel.ModelImportUiState.Idle &&
                companionVm.importState.value !is PluginViewModel.ModelImportUiState.Importing
        }
        val stateAfterImport = companionVm.importState.value
        assertTrue(
            "Expected CompanionSuccess, got $stateAfterImport (msg=${companionVm.message.value})",
            stateAfterImport is PluginViewModel.ModelImportUiState.CompanionSuccess,
        )

        val installed = companionVm.textCompanions.value.single()
        assertEquals("XLM-R Large Companion", installed.displayName)
        assertTrue(installed.storageBytes > 0L)
        assertTrue(companionVm.totalImportedBytes.value >= installed.storageBytes)
        assertEquals(listOf("semantic", "scene", "face", "ocr"), companionVm.managedSlots.value.map { it.slotId })
        assertEquals("builtin:eva02_clip", registry.getActiveProviderId("semantic"))
        assertTrue(companionVm.pendingRebuildStages.value.isEmpty())

        waitForTag("companion_row_${installed.spaceId}")
        composeRule.onNodeWithTag("companion_row_${installed.spaceId}").assertIsDisplayed()
        assertTrue(
            "Redundant inner companion import button must not exist when companions are installed",
            composeRule.onAllNodes(hasTestTag("import_text_companion_button")).fetchSemanticsNodes(false).isEmpty(),
        )

        // Delete companion via confirmation dialog
        scrollToClickableTag("delete_companion_${installed.spaceId}")
        composeRule.onNodeWithTag("delete_companion_${installed.spaceId}").performClick()
        pump()
        waitForText("删除文本伴侣？")
        composeRule.onNodeWithText("确认删除").performClick()
        waitUntil {
            !companionVm.busyOperation.value && companionVm.textCompanions.value.isEmpty()
        }
        assertTrue(companionRegistry.activeCompanionSpaces().isEmpty())
    }
}
