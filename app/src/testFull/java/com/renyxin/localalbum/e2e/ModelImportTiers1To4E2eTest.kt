package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Color
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import com.renyxin.localalbum.core.analysis.AiAnalysisPreferences
import com.renyxin.localalbum.core.analysis.OcrAnalysisScope
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.ModelReadiness
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipBpeTokenizer
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotSceneProvider
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import com.renyxin.localalbum.core.plugin.modelimport.ModelPackageImporter
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedClipSemanticProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedImageClassifierSceneProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxRunResult
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxSessionFactory
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxSessionHandle
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxTensorInput
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedPpOcrDbCtcProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedScrfdArcFaceProvider
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.ExactPagedVectorIndex
import com.renyxin.localalbum.core.search.SemanticSearcher
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.data.db.entity.AnalysisTaskEntity
import com.renyxin.localalbum.data.db.entity.CoreScanState
import com.renyxin.localalbum.data.db.entity.EnhancementState
import com.renyxin.localalbum.data.db.entity.IndexAvailability
import com.renyxin.localalbum.data.db.entity.LibraryPipelineStage
import com.renyxin.localalbum.data.db.entity.ScanRunEntity
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.ConfigurableTestModelRuntimeVerifier
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures.ContractMismatchKind
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.nio.charset.StandardCharsets
import kotlin.math.abs

/**
 * Tiers 1–4 Opaque-Box E2E Suite (`fullDebug`).
 *
 * Covers every Kotlin/Robolectric case in `TEST_INFRA.md` (`T1-F1-04`, `T1-F3-01..05`,
 * `T1-F4-01..05`, `T1-F5-01..03`, `T1-F6-01..05`, `T1-F7-01..05`, `T1-F8-01..05`,
 * `T1-F9-01..05`, `T1-F10-01..03`, `T2-F1-01..04`, `T2-F3-01..05`, `T2-F4-01..06`,
 * `T2-F5-01..05`, `T2-F6-01..05`, `T2-F7-01..05`, `T2-F8-01..03,05`, `T2-F9-01..05`,
 * `T2-F10-01..03`, `T3-01..11`, `T4-01..06`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class ModelImportTiers1To4E2eTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var harness: FullSimulatedUserAppHarness? = null

    private fun createHarness(
        config: SimulatedUserAppHarness.HarnessConfig = SimulatedUserAppHarness.HarnessConfig(),
    ): FullSimulatedUserAppHarness = FullSimulatedUserAppHarness(config).also { harness = it }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    private fun importedModelsRoot(h: FullSimulatedUserAppHarness): File =
        File(h.context.filesDir, ImportedModelStorage.ROOT_DIR_NAME)

    private fun ortOptCacheDir(h: FullSimulatedUserAppHarness): File =
        File(h.context.codeCacheDir, "ort_opt")

    private fun assertNoStagingLeftover(h: FullSimulatedUserAppHarness) {
        val staging = File(importedModelsRoot(h), ImportedModelStorage.STAGING_DIR_NAME)
        assertTrue(
            "No leftover staging files may remain under filesDir/imported_models/.staging",
            !staging.exists() || staging.walkTopDown().none { it.isFile },
        )
    }

    private fun assertImportedStorageCompletelyClean(h: FullSimulatedUserAppHarness) {
        assertTrue(
            "imported_models must remain completely clean after rejection/cancellation",
            !importedModelsRoot(h).exists() || importedModelsRoot(h).walkTopDown().none { it.isFile },
        )
        assertNoStagingLeftover(h)
    }

    private fun assertZeroAutoEnqueue(h: FullSimulatedUserAppHarness) {
        assertTrue(
            "Model switch/delete must NEVER auto-enqueue workers: ${h.workManagerHelper.enqueuedClassNames}",
            h.workManagerHelper.enqueuedWorkers.isEmpty(),
        )
        assertTrue(
            "analysis_task_queue must remain empty without manual rebuild trigger",
            h.workManagerHelper.getWorkInfosForUniqueWork(h.context, "analysis_task_queue").isEmpty(),
        )
        val activeUserTasks = runBlocking { h.database.analysisTaskDao().countActiveUserTasks() }
        assertEquals("active user analysis_tasks must stay 0", 0, activeUserTasks)
    }

    private fun openPluginManager(h: FullSimulatedUserAppHarness, tablet: Boolean = false) {
        if (tablet) {
            h.mountTabletApp(composeRule)
        } else {
            h.mountPhoneApp(composeRule)
        }
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("saf_import_card")).assertIsDisplayed()
    }

    private fun scrollToTag(tag: String): SemanticsNodeInteraction {
        ComposeE2eUtils.scrollVerticalListToNode(composeRule, hasTestTag(tag))
        return ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag(tag))
    }

    private fun scrollToClickableTag(tag: String): SemanticsNodeInteraction {
        scrollToTag(tag)
        val node = composeRule.onAllNodes(hasTestTag(tag))
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
            .firstOrNull()
        val listNodes = composeRule.onAllNodes(ComposeE2eUtils.hasVerticalScrollAxis())
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        if (node != null && listNodes.isNotEmpty()) {
            val listBounds = listNodes.first().boundsInRoot
            // Keep button well above bottom SnackbarHost / Scaffold padding (~88dp = ~176-264px)
            if (node.boundsInRoot.bottom > listBounds.bottom - 260f) {
                composeRule.onNode(ComposeE2eUtils.hasVerticalScrollAxis()).performTouchInput {
                    swipeUp(
                        startY = height * 0.62f,
                        endY = height * 0.42f,
                        durationMillis = 400L,
                    )
                }
                ComposeE2eUtils.pumpAndSettle(composeRule)
                if (composeRule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes(false).isEmpty()) {
                    scrollToTag(tag)
                }
            }
        }
        return ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag(tag))
    }

    private fun importViaSafUi(h: FullSimulatedUserAppHarness, zipFile: File, expectSuccess: Boolean) {
        h.activityResultRegistry.enqueueOpenDocumentResult(Uri.fromFile(zipFile))
        scrollToClickableTag("saf_import_button").performClick()
        ComposeE2eUtils.waitUntilCondition(
            composeRule,
            description = "SAF import to finish for ${zipFile.name}",
        ) {
            h.requiredPluginViewModel.busyOperation.value == false &&
                composeRule.onAllNodes(hasTestTag(if (expectSuccess) "saf_import_success" else "saf_import_error"))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isNotEmpty()
        }
        scrollToTag(if (expectSuccess) "saf_import_success" else "saf_import_error").assertIsDisplayed()
    }

    private fun clickStageRerunButton(stageDisplayName: String) {
        ComposeE2eUtils.scrollVerticalListToText(composeRule, stageDisplayName)
        val labelNode = composeRule.onAllNodesWithText(stageDisplayName)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
            .firstOrNull()
            ?: error("Stage card '$stageDisplayName' not found")
        val targetY = labelNode.boundsInRoot.center.y
        val rerunMatcher = hasText("重新执行") and hasClickAction()
        val rerunNodes = composeRule.onAllNodes(rerunMatcher)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertTrue("Expected at least one '重新执行' button on AnalysisMaintenanceScreen", rerunNodes.isNotEmpty())
        val bestIdx = rerunNodes.indices.minByOrNull { idx -> abs(rerunNodes[idx].boundsInRoot.center.y - targetY) }!!
        assertTrue(
            "Closest '重新执行' button (${rerunNodes[bestIdx].boundsInRoot.center.y}) too far from '$stageDisplayName' ($targetY)",
            abs(rerunNodes[bestIdx].boundsInRoot.center.y - targetY) < 250f,
        )
        composeRule.onAllNodes(rerunMatcher)[bestIdx].performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "重新执行「$stageDisplayName」？").assertIsDisplayed()
        composeRule.onNodeWithText("开始").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
    }

    // =========================================================================
    // Tier 1: Feature Coverage (F1, F3–F10)
    // =========================================================================

    @Test
    fun tier1_f1_04_builtinDefaultProvidersExecuteBaselinePipelineWithoutImportedModels() {
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                aiAnalysisPreferences = AiAnalysisPreferences(ocrAnalysisScope = OcrAnalysisScope.ALL_MEDIA),
            ),
        )
        val seeded = runBlocking {
            val entity = h.seeder.seedPhoto("DCIM/Camera/baseline.png", color = Color.rgb(100, 180, 220))
            h.fakeSemanticProvider.setImageVector(entity.filePath, h.fakeSemanticProvider.basisVector(3))
            h.fakeSceneProvider.resultsByPath[entity.filePath] = SceneProvider.SceneResult(
                topLabel = "landscape",
                confidence = 0.92f,
                allScores = mapOf("landscape" to 0.92f),
                mediaDomain = "photo",
                aiLabels = listOf("landscape", "sky"),
            )
            h.fakeOcrProvider.textByPath[entity.filePath] = "BASELINE_OCR_TEXT"
            h.seeder.commitAndPublish()
            entity
        }

        val pipeline = h.currentPluginAnalysisPipeline()
        val results = runBlocking { pipeline.runFullScan(listOf(seeded.filePath)) }
        assertTrue("core:semantic must execute", results[AnalysisStage.STAGE_SEMANTIC]?.let { it.successCount > 0 && it.failedCount == 0 } == true)
        assertTrue("core:scene must execute", results[AnalysisStage.STAGE_SCENE]?.let { it.successCount > 0 && it.failedCount == 0 } == true)
        assertTrue("core:face must execute", results[AnalysisStage.STAGE_FACE]?.let { it.successCount > 0 && it.failedCount == 0 } == true)
        assertTrue("core:ocr must execute", results[AnalysisStage.STAGE_OCR]?.let { it.successCount > 0 && it.failedCount == 0 } == true)
        assertTrue("core:quality must execute", results[AnalysisStage.STAGE_QUALITY]?.let { it.successCount > 0 && it.failedCount == 0 } == true)

        val storedMedia = runBlocking { h.database.mediaDao().getByFilePathLight(seeded.filePath) }
        assertNotNull(storedMedia)
        assertEquals("landscape", storedMedia?.sceneType)
        assertTrue(storedMedia?.ocrText?.contains("BASELINE_OCR_TEXT") == true)
        val spaceId = h.fakeSemanticProvider.vectorSpace().spaceId
        assertEquals(1, runBlocking { h.database.embeddingDao().getCountInSpace(spaceId) })
        assertTrue(h.fakeOcrProvider.recognizedPaths.contains(seeded.filePath))
    }

    @Test
    fun tier1_f3_01_to_05_f6_01_to_05_f7_01_to_03_importAllFourSlotsInspectRuntimeAndDeleteInactiveWithOrtOptCleanup() {
        val h = createHarness()
        val zipsDir = File(h.mediaFactory.tempRoot, "valid_4_slots").apply { mkdirs() }
        val semanticZip = ModelImportTestFixtures.createValidSemanticZip(File(zipsDir, "semantic.zip"))
        val sceneOnnxZip = ModelImportTestFixtures.createValidSceneOnnxZip(File(zipsDir, "scene_onnx.zip"))
        val sceneTfliteZip = ModelImportTestFixtures.createValidSceneTfliteZip(File(zipsDir, "scene_tflite.zip"))
        val sceneTfliteEqZip = ModelImportTestFixtures.createValidSceneTfliteZip(
            File(zipsDir, "scene_tflite_eq.zip"),
            providerId = "imported:scene:mobilenet_bg_eq",
            numClasses = 4,
            hasBackgroundClass = true,
            labelsCount = 4,
        )
        val faceZip = ModelImportTestFixtures.createValidFaceZip(File(zipsDir, "face.zip"))
        val ocrZip = ModelImportTestFixtures.createValidOcrZip(File(zipsDir, "ocr.zip"))

        openPluginManager(h)

        // T1-F3-01..04, T1-F6-01..05, T1-F7-01: Import all 6 archives via SAF OpenDocument UI
        listOf(semanticZip, sceneOnnxZip, sceneTfliteZip, sceneTfliteEqZip, faceZip, ocrZip).forEach { zipFile ->
            importViaSafUi(h, zipFile, expectSuccess = true)
        }

        // Verify OpenDocument launches & zero .staging residue
        val openDocLaunches = h.activityResultRegistry.launches.filter {
            it.contractClass == ActivityResultContracts.OpenDocument::class.java
        }
        assertEquals(6, openDocLaunches.size)
        assertNoStagingLeftover(h)

        // Verify verifier actually ran ONNX and TFLite inspection + contract checks
        assertTrue(h.testModelRuntimeVerifier.onnxVerifyCount.get() >= 6)
        assertEquals(2, h.testModelRuntimeVerifier.tfliteVerifyCount.get())

        val records = h.modelPackageImporter.listImportedModels()
        assertEquals(6, records.size)
        assertTrue(records.all { File(it.storageDirPath, "manifest.json").isFile })
        assertTrue(records.all { File(it.storageDirPath, "import_meta.json").isFile })

        // Verify all 4 slots registered in CapabilityRegistryV2 with ModelReadiness.READY, built-in still active
        val slotMetaById = h.capabilityRegistry.slotMetadataList.value.associateBy { it.slotId }
        val allBySlot = h.capabilityRegistry.listAllProviders()
        val semId = "imported:semantic:eva02_b16_test"
        val sceneOnnxId = "imported:scene:places_onnx_test"
        val sceneTflId = "imported:scene:mobilenet_tflite_test"
        val sceneTflEqId = "imported:scene:mobilenet_bg_eq"
        val faceId = "imported:face:scrfd_arcface_test"
        val ocrId = "imported:ocr:ppocr_test"

        assertTrue(allBySlot.getValue("semantic").any { it.providerId == semId })
        assertEquals(ModelReadiness.READY, slotMetaById.getValue("semantic").availableProviders.first { it.providerId == semId }.modelStatus)
        assertEquals(ModelReadiness.READY, slotMetaById.getValue("scene").availableProviders.first { it.providerId == sceneOnnxId }.modelStatus)
        assertEquals(ModelReadiness.READY, slotMetaById.getValue("scene").availableProviders.first { it.providerId == sceneTflId }.modelStatus)
        assertEquals(ModelReadiness.READY, slotMetaById.getValue("scene").availableProviders.first { it.providerId == sceneTflEqId }.modelStatus)
        assertEquals(ModelReadiness.READY, slotMetaById.getValue("face").availableProviders.first { it.providerId == faceId }.modelStatus)
        assertEquals(ModelReadiness.READY, slotMetaById.getValue("ocr").availableProviders.first { it.providerId == ocrId }.modelStatus)
        assertEquals(h.fakeSemanticProvider.providerId, h.capabilityRegistry.getActiveProviderId("semantic"))

        // T1-F7-02 & T1-F7-03: Verify imported slot adapters bind to imported disk directory (not APK assets)
        val semRecord = records.first { it.providerId == semId }
        val mockSessionFactory = object : ImportedOnnxSessionFactory {
            override fun createSession(
                cacheKey: String,
                modelFile: File,
                disableXnnpack: Boolean,
                intraOpThreads: Int,
            ): ImportedOnnxSessionHandle {
                assertTrue("Session must load from isolated imported dir", modelFile.canonicalPath.startsWith(File(semRecord.storageDirPath).canonicalPath))
                return object : ImportedOnnxSessionHandle {
                    override val inputNames: Set<String> = setOf("text")
                    override fun inputDataType(inputName: String) = TensorDataType.INT64
                    override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult =
                        object : ImportedOnnxRunResult {
                            override val outputs = mapOf("out" to arrayOf(FloatArray(512) { idx -> if (idx == 0) 1f else 0f }))
                            override val firstOutputValue: Any? = outputs["out"]
                            override fun close() = Unit
                        }
                    override fun close() = Unit
                }
            }
        }
        val importedSem = ImportedClipSemanticProvider(semRecord, mockSessionFactory) { _, _ -> null }
        val textVec = runBlocking { importedSem.embedText("cat photo") }
        assertEquals(512, textVec.size)
        assertTrue("Disk-backed vocab/merges tokenization + session must produce non-zero embedding", textVec.any { it != 0f })

        val sceneRec = records.first { it.providerId == sceneTflId }
        val importedScene = h.capabilityRegistry.getProvider<SceneProvider>("scene", sceneTflId) as ImportedImageClassifierSceneProvider
        assertEquals(3, importedScene.labels.size)
        assertEquals(listOf("scene_label_1", "scene_label_2", "scene_label_3"), importedScene.labels)
        assertTrue(File(sceneRec.storageDirPath, "scene.tflite").isFile)

        val importedFace = h.capabilityRegistry.getProvider<FaceProvider>("face", faceId) as ImportedScrfdArcFaceProvider
        assertEquals(512, importedFace.embeddingDim)
        assertTrue(importedFace.supportsFivePointLandmarks)

        val importedOcr = h.capabilityRegistry.getProvider<OcrProvider>("ocr", ocrId) as ImportedPpOcrDbCtcProvider
        assertEquals(ocrId, importedOcr.providerId)

        // T1-F3-05: Seed ort_opt files matching ImportedModelStorage.ortCacheFilePrefixForProvider + unrelated file,
        // then delete INACTIVE semantic import via UI -> deletes its dir & matching ort_opt only
        val ortDir = ortOptCacheDir(h).apply { mkdirs() }
        val matchingCache1 = File(ortDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider(semId)}visual_100_1.onnx").apply { writeText("v") }
        val matchingCache2 = File(ortDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider(semId)}text_100_1.onnx").apply { writeText("t") }
        val unrelatedCache = File(ortDir, "v2_unrelated_model_100_1.onnx").apply { writeText("keep") }
        val semStorageDir = File(semRecord.storageDirPath)
        assertTrue(semStorageDir.isDirectory)

        scrollToClickableTag("delete_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除已导入模型？").assertIsDisplayed()
        composeRule.onNodeWithText("确认删除").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "inactive semantic deletion") {
            !h.requiredPluginViewModel.busyOperation.value &&
                !h.capabilityRegistry.hasProvider("semantic", semId) && !semStorageDir.exists()
        }

        assertFalse("Deleted semantic dir must be gone", semStorageDir.exists())
        assertFalse("Matching ort_opt visual cache must be deleted", matchingCache1.exists())
        assertFalse("Matching ort_opt text cache must be deleted", matchingCache2.exists())
        assertTrue("Unrelated ort_opt cache must remain intact", unrelatedCache.exists())
        assertEquals(5, h.modelPackageImporter.listImportedModels().size)
        assertEquals(h.fakeSemanticProvider.providerId, h.capabilityRegistry.getActiveProviderId("semantic"))
    }

    @Test
    fun tier1_f4_01_to_05_and_f5_01_to_03_validArchiveLayoutsAndStandardOnnxTfliteFormats() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "valid_formats").apply { mkdirs() }

        // T1-F4-01..05: Nested safe subdirectory weights/, explicit directory entries, regular mode
        val nestedZip = ModelImportTestFixtures.writeZipEntries(
            File(dir, "nested_weights.zip"),
            linkedMapOf(
                "weights/" to ByteArray(0),
                "manifest.json" to ModelImportTestFixtures.sceneOnnxManifestJson(
                    providerId = "imported:scene:nested_weights_test",
                    modelPath = "weights/scene.onnx",
                    labelsPath = "weights/labels.txt",
                ).toByteArray(StandardCharsets.UTF_8),
                "weights/scene.onnx" to ModelImportTestFixtures.buildSceneOnnxBytes(),
                "weights/labels.txt" to ModelImportTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
        // T1-F5-01/02: Standard domains "", "ai.onnx", "ai.onnx.ml"
        val stdDomainsZip = ModelImportTestFixtures.writeZipEntries(
            File(dir, "std_domains.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.sceneOnnxManifestJson(
                    providerId = "imported:scene:std_domains_test",
                ).toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to ModelImportTestFixtures.buildSceneOnnxBytes(
                    opsetDomains = listOf("" to 17L, "ai.onnx" to 17L, "ai.onnx.ml" to 3L),
                    nodeDomain = "ai.onnx.ml",
                ),
                "labels.txt" to ModelImportTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
        // T1-F5-03 & T1-F6-03: Genuine TFLite FlatBuffer UINT8 classifier
        val tflUint8Zip = ModelImportTestFixtures.createValidSceneTfliteZip(
            File(dir, "scene_tfl_u8.zip"),
            providerId = "imported:scene:tfl_uint8_test",
            inputType = 3,
        )

        val r1 = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(nestedZip)) }
        val r2 = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(stdDomainsZip)) }
        val r3 = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(tflUint8Zip)) }

        assertTrue("Nested subdir zip failed: ${r1.exceptionOrNull()}", r1.isSuccess)
        assertTrue("Standard ONNX domains zip failed: ${r2.exceptionOrNull()}", r2.isSuccess)
        assertTrue("TFLite UINT8 zip failed: ${r3.exceptionOrNull()}", r3.isSuccess)
        assertTrue(File(r1.getOrThrow().storageDirPath, "weights/scene.onnx").isFile)
        assertEquals(3, h.modelPackageImporter.listImportedModels("scene").size)
        assertNoStagingLeftover(h)
    }

    @Test
    fun tier1_f7_04_to_05_startupScanDiscoversPersistedImports_andUnregisterUpdatesMetadata() {
        val h1 = createHarness()
        val dir = File(h1.mediaFactory.tempRoot, "startup_scan").apply { mkdirs() }
        val semanticZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "sem.zip"))

        val imported = runBlocking { h1.modelPackageImporter.importFromUri(Uri.fromFile(semanticZip)) }.getOrThrow()
        assertEquals("imported:semantic:eva02_b16_test", imported.providerId)

        // T1-F7-04: Restart companion harness reusing filesDir + DataStore -> startup scan registers persisted import
        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2

        assertTrue(h2.capabilityRegistry.hasProvider("semantic", imported.providerId))
        val metaBefore = h2.capabilityRegistry.slotMetadataList.value.first { it.slotId == "semantic" }
        assertTrue(metaBefore.availableProviders.any { it.providerId == imported.providerId && it.modelStatus == ModelReadiness.READY })

        // T1-F7-05: unregisterProvider removes non-default imported provider & emits updated slotMetadataList
        assertTrue(h2.capabilityRegistry.unregisterProvider("semantic", imported.providerId))
        assertFalse(h2.capabilityRegistry.hasProvider("semantic", imported.providerId))
        val metaAfter = h2.capabilityRegistry.slotMetadataList.value.first { it.slotId == "semantic" }
        assertFalse(metaAfter.availableProviders.any { it.providerId == imported.providerId })
    }

    @Test
    fun tier1_f8_01_to_05_persistenceAcrossAllFourSlotsPendingRebuildAndResetToDefault() {
        val h1 = createHarness()
        val dir = File(h1.mediaFactory.tempRoot, "f8_persist").apply { mkdirs() }
        val semZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "sem.zip"))
        val sceneZip = ModelImportTestFixtures.createValidSceneOnnxZip(File(dir, "scene.zip"))
        val faceZip = ModelImportTestFixtures.createValidFaceZip(File(dir, "face.zip"))
        val ocrZip = ModelImportTestFixtures.createValidOcrZip(File(dir, "ocr.zip"))

        val (semRec, sceneRec, faceRec, ocrRec) = runBlocking {
            val s = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()
            val sc = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(sceneZip)).getOrThrow()
            val f = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(faceZip)).getOrThrow()
            val o = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(ocrZip)).getOrThrow()
            // T1-F8-01 & T1-F8-02: Switch all 4 slots independently
            h1.modelSelectionCoordinator.switchActiveProvider("semantic", s.providerId).getOrThrow()
            h1.modelSelectionCoordinator.switchActiveProvider("scene", sc.providerId).getOrThrow()
            h1.modelSelectionCoordinator.switchActiveProvider("face", f.providerId).getOrThrow()
            h1.modelSelectionCoordinator.switchActiveProvider("ocr", o.providerId).getOrThrow()
            listOf(s, sc, f, o)
        }

        val persisted1 = runBlocking { h1.settingsRepository.getActiveProviderIdsSnapshot() }
        assertEquals(semRec.providerId, persisted1["semantic"])
        assertEquals(sceneRec.providerId, persisted1["scene"])
        assertEquals(faceRec.providerId, persisted1["face"])
        assertEquals(ocrRec.providerId, persisted1["ocr"])

        // T1-F8-03 & T1-F8-04: Restart preserving DataStore & filesDir -> all 4 active IDs & pendingRebuildStages survive
        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2
        assertEquals(semRec.providerId, h2.capabilityRegistry.getActiveProviderId("semantic"))
        assertEquals(sceneRec.providerId, h2.capabilityRegistry.getActiveProviderId("scene"))
        assertEquals(faceRec.providerId, h2.capabilityRegistry.getActiveProviderId("face"))
        assertEquals(ocrRec.providerId, h2.capabilityRegistry.getActiveProviderId("ocr"))
        val pendingAfterRestart = runBlocking { h2.settingsRepository.pendingRebuildStages.first() }
        assertTrue(pendingAfterRestart.containsAll(setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE, AnalysisStage.STAGE_FACE, AnalysisStage.STAGE_OCR)))

        // T1-F8-05: Reset semantic back to built-in default -> next restart starts on built-in default
        runBlocking {
            h2.modelSelectionCoordinator.fallbackToDefaultProvider("semantic").getOrThrow()
        }
        val h3 = h2.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h3
        assertEquals(h3.fakeSemanticProvider.providerId, h3.capabilityRegistry.getActiveProviderId("semantic"))
        assertEquals(sceneRec.providerId, h3.capabilityRegistry.getActiveProviderId("scene"))
        assertEquals(faceRec.providerId, h3.capabilityRegistry.getActiveProviderId("face"))
        assertEquals(ocrRec.providerId, h3.capabilityRegistry.getActiveProviderId("ocr"))
    }

    @Test
    fun tier1_f9_01_to_05_runtimeSwitchInvalidatesCachesRebuildsPipelineWithoutAutoEnqueue() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        val zipsDir = File(h.mediaFactory.tempRoot, "switch_zips").apply { mkdirs() }
        val semanticZip = ModelImportTestFixtures.createValidSemanticZip(File(zipsDir, "sem_b16.zip"))

        // Enable semantic dependency on fakeSceneProvider (mirrors ClipZeroShotSceneProvider)
        h.fakeSceneProvider.requiresSemanticEmbedding = true

        // Seed real CompactQuantizedVectorIndex data so we also verify search cache consistency after invalidate
        val seededPhoto = runBlocking {
            val e = h.seeder.seedPhoto("DCIM/Camera/vec_test.png")
            val vec = h.fakeSemanticProvider.basisVector(0)
            h.seeder.seedSemanticEmbeddings(h.fakeSemanticProvider, mapOf(e.filePath to vec))
            h.seeder.commitAndPublish()
            e
        }
        val oldSpaceId = h.fakeSemanticProvider.vectorSpace().spaceId
        val vectorIndex = CompactQuantizedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            fallback = ExactPagedVectorIndex(
                embeddingDao = h.database.embeddingDao(),
                decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
                cosineSimilarity = { a, b ->
                    if (a.size != b.size) 0f else a.indices.sumOf { (a[it] * b[it]).toDouble() }.toFloat()
                },
            ),
        )
        val searchBefore = runBlocking { vectorIndex.search(oldSpaceId, h.fakeSemanticProvider.basisVector(0), 5, 0.1f) }
        assertEquals(listOf(seededPhoto.filePath), searchBefore.results.map { it.filePath })

        val originalProgressManager = h.analysisProgressManager
        val initialPipeline = h.currentPluginAnalysisPipeline()
        assertSame(originalProgressManager, initialPipeline.progressManager)

        val semRec = runBlocking { h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semanticZip)).getOrThrow() }
        val switchOutcome = runBlocking { h.modelSelectionCoordinator.switchActiveProvider("semantic", semRec.providerId).getOrThrow() }

        // T1-F9-01: Quiesce gate + outgoing provider release + model manager eviction
        assertTrue(switchOutcome.changed)
        assertTrue(h.quiesceCount.get() >= 1)
        assertTrue(h.fakeSemanticProvider.releaseCount.get() >= 1)
        assertTrue(h.testModelManager.evictUnusedCount.get() >= 1)

        // T1-F9-02: Vector index & AnchorCacheableSceneProvider invalidated
        assertTrue(h.vectorIndexInvalidationCount.get() >= 1)
        assertTrue(h.fakeSceneProvider.anchorInvalidationCount.get() >= 1)
        assertTrue(h.recommendationInvalidationCount.get() >= 1)

        // T1-F9-03: Pipeline rebuilt preserving shared ProgressManager & reflected in HybridIndexer
        val rebuiltPipeline = h.currentPluginAnalysisPipeline()
        assertSame(originalProgressManager, rebuiltPipeline.progressManager)
        assertNotEquals(initialPipeline.pipelineScope, rebuiltPipeline.pipelineScope)
        assertNotEquals(initialPipeline.stageTaskScopes, rebuiltPipeline.stageTaskScopes)
        assertSame(rebuiltPipeline, h.hybridIndexer.getPluginPipeline())

        // T1-F9-04: Zero auto-enqueue, pendingRebuildStages recorded
        assertZeroAutoEnqueue(h)
        assertEquals(setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE), switchOutcome.affectedStages)
        val pending = runBlocking { h.settingsStore.pendingRebuildStages.first() }
        assertTrue(pending.containsAll(setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE)))

        // T1-F9-05: Deleting currently active imported model auto-falls back to built-in, cleans storage + ort_opt
        val ortDir = ortOptCacheDir(h).apply { mkdirs() }
        val ortFile = File(ortDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider(semRec.providerId)}visual_100_1.onnx").apply {
            writeText("cached")
        }
        val deleteOutcome = runBlocking {
            h.modelSelectionCoordinator.deleteImportedModelAndFallback("semantic", semRec.providerId).getOrThrow()
        }
        assertTrue(deleteOutcome.fellBackToDefault)
        assertEquals(h.fakeSemanticProvider.providerId, h.capabilityRegistry.getActiveProviderId("semantic"))
        assertFalse(h.capabilityRegistry.hasProvider("semantic", semRec.providerId))
        assertFalse(File(semRec.storageDirPath).exists())
        assertFalse(ortFile.exists())
        assertNotEquals(rebuiltPipeline.pipelineScope, h.currentPluginAnalysisPipeline().pipelineScope)
        assertZeroAutoEnqueue(h)
    }

    @Test
    fun tier1_f10_01_to_03_and_t2_f3_01_pluginManagerUiListsSlotsHandlesSafImportAndManualRebuildNavigation() {
        val h = createHarness()
        val zipsDir = File(h.mediaFactory.tempRoot, "ui_f10").apply { mkdirs() }
        val validSemantic = ModelImportTestFixtures.createValidSemanticZip(File(zipsDir, "sem_ui.zip"))
        val semId = "imported:semantic:eva02_b16_test"

        openPluginManager(h)

        // T1-F10-01: Baseline controls + 4 slot cards visible when scrolled
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("saf_import_card")).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "进入换脸").assertIsDisplayed().assertIsEnabled()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").assertIsDisplayed()
        ModelImportSpec.ALLOWED_SLOTS.forEach { slotId ->
            scrollToTag("slot_card_$slotId").assertIsDisplayed()
        }

        // T2-F3-01: SAF OpenDocument cancellation (null Uri) is a clean no-op
        h.activityResultRegistry.enqueueOpenDocumentResult(null)
        scrollToTag("saf_import_button").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertImportedStorageCompletelyClean(h)
        assertTrue(composeRule.onAllNodes(hasTestTag("saf_import_error")).fetchSemanticsNodes(false).isEmpty())

        // T1-F10-02: SAF import valid zip -> MIME filter check + model listed in slot UI (not auto-activated)
        importViaSafUi(h, validSemantic, expectSuccess = true)
        val lastOpenLaunch = h.activityResultRegistry.launches.last {
            it.contractClass == ActivityResultContracts.OpenDocument::class.java
        }
        val mimeTypes = (lastOpenLaunch.input as? Array<*>)?.mapNotNull { it as? String }.orEmpty()
        assertTrue("OpenDocument MIME filter must accept application/zip", mimeTypes.contains("application/zip"))
        scrollToTag("provider_row_semantic_$semId").assertIsDisplayed()
        assertEquals(h.fakeSemanticProvider.providerId, h.capabilityRegistry.getActiveProviderId("semantic"))

        // T1-F10-03: Activate imported -> manual rebuild banner -> fallback -> switch again -> delete -> navigate to AnalysisMaintenanceScreen
        scrollToClickableTag("switch_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "imported semantic active") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("semantic") == semId
        }
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "前往按阶段重建").assertIsDisplayed()

        // Fallback to default button
        scrollToClickableTag("fallback_semantic").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "fallback to default") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("semantic") == h.fakeSemanticProvider.providerId
        }

        // Switch back to imported, then delete it via confirmation dialog
        scrollToClickableTag("switch_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "re-activate imported") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("semantic") == semId
        }
        scrollToClickableTag("delete_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除已导入模型？").assertIsDisplayed()
        composeRule.onNodeWithText("确认删除").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "delete active model & auto-fallback") {
            !h.requiredPluginViewModel.busyOperation.value &&
                !h.capabilityRegistry.hasProvider("semantic", semId) &&
                h.capabilityRegistry.getActiveProviderId("semantic") == h.fakeSemanticProvider.providerId
        }
        assertZeroAutoEnqueue(h)

        // Click "前往按阶段重建" -> navigates to AnalysisMaintenanceScreen ("分析重建")
        ComposeE2eUtils.waitUntilText(composeRule, "前往按阶段重建").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建").assertIsDisplayed()
    }

    // =========================================================================
    // Tier 2: Boundary, Security, Format, Contract & Lifecycle Corner Cases
    // =========================================================================

    @Test
    fun tier2_f1_01_to_04_builtinDefaultsUnaffectedByFailedImportsIdempotentSwitchAndDeleteRefusal() {
        val h = createHarness()
        val badDir = File(h.mediaFactory.tempRoot, "f1_boundaries").apply { mkdirs() }
        val badSemantic = ModelImportTestFixtures.createContractMismatchZipPackage(
            File(badDir, "bad_sem.zip"),
            "semantic",
            ContractMismatchKind.WRONG_TENSOR_DIM,
        )
        val badScene = ModelImportTestFixtures.createBogusOnnxMagicZipPackage(File(badDir, "bad_scene.zip"))

        // T2-F1-01 & T2-F1-02: Failed imports leave built-in defaults active & ready
        assertTrue(runBlocking { h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(badSemantic)) }.isFailure)
        assertTrue(runBlocking { h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(badScene)) }.isFailure)
        assertEquals(h.fakeSemanticProvider.providerId, h.capabilityRegistry.getActiveProviderId("semantic"))
        assertEquals(h.fakeSceneProvider.providerId, h.capabilityRegistry.getActiveProviderId("scene"))
        assertNotNull(h.capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic"))
        assertNotNull(h.capabilityRegistry.getActiveProvider<SceneProvider>("scene"))
        assertNotNull(h.capabilityRegistry.getActiveProvider<FaceProvider>("face"))
        assertNotNull(h.capabilityRegistry.getActiveProvider<OcrProvider>("ocr"))

        // T2-F1-03: Re-activating already-active built-in default is safe no-op without auto-enqueue
        val idempotent = runBlocking {
            h.modelSelectionCoordinator.switchActiveProvider("semantic", h.fakeSemanticProvider.providerId)
        }.getOrThrow()
        assertFalse(idempotent.changed)
        assertTrue(idempotent.affectedStages.isEmpty())
        assertZeroAutoEnqueue(h)

        // T2-F1-04: Attempting to unregister or delete built-in default is refused cleanly
        assertFalse(h.capabilityRegistry.unregisterProvider("semantic", h.fakeSemanticProvider.providerId))
        val delRes = runBlocking {
            h.modelSelectionCoordinator.deleteImportedModelAndFallback("semantic", h.fakeSemanticProvider.providerId)
        }
        assertTrue(delRes.isFailure)
        assertTrue(h.capabilityRegistry.hasProvider("semantic", h.fakeSemanticProvider.providerId))
    }

    @Test
    fun tier2_f3_02_to_05_emptyStreamDuplicateProviderStagingFailureAndSubdirManifest() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "f3_edge").apply { mkdirs() }
        val emptyFile = File(dir, "empty.zip").apply { writeBytes(ByteArray(0)) }
        val subdirManifestZip = ModelImportTestFixtures.createContractMismatchZipPackage(
            File(dir, "subdir_manifest.zip"),
            "scene",
            ContractMismatchKind.MANIFEST_IN_SUBDIR,
        )
        val validSemZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "valid_sem.zip"))

        // T2-F3-02: 0-byte SAF stream rejected cleanly
        val emptyRes = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(emptyFile)) }
        assertTrue("0-byte archive must fail", emptyRes.isFailure)
        assertImportedStorageCompletelyClean(h)

        // T2-F3-05: nested/manifest.json rejected cleanly
        val subdirRes = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(subdirManifestZip)) }
        assertTrue("Subdir manifest must fail", subdirRes.isFailure)
        assertImportedStorageCompletelyClean(h)

        // T2-F3-04: Simulated failure during post-extraction smoke check cleans .staging & leaves imported_models clean
        h.testModelRuntimeVerifier.failWithMessage = "Simulated smoke check failure before commit"
        val failingCheckRes = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(validSemZip)) }
        assertTrue(failingCheckRes.isFailure)
        assertImportedStorageCompletelyClean(h)
        h.testModelRuntimeVerifier.failWithMessage = null

        // T2-F3-03: Re-importing duplicate providerId handled atomically without corrupting active model dir
        val firstImport = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(validSemZip)) }.getOrThrow()
        val dupImport = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(validSemZip)) }
        assertTrue("Duplicate providerId must fail atomically", dupImport.isFailure)
        assertTrue(File(firstImport.storageDirPath, "manifest.json").isFile)
        assertTrue(File(firstImport.storageDirPath, "visual.onnx").isFile)
        assertNoStagingLeftover(h)
    }

    @Test
    fun tier2_f4_01_to_06_zipSlipSymlinkZipBombUnknownSizeExcessEntriesAndCorruptZip() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "bad_security_zips").apply { mkdirs() }

        val zipSlipDotDot = ModelImportTestFixtures.createZipSlipPackage(File(dir, "slip_dotdot.zip"), "../../evil.onnx")
        val zipSlipAbs = ModelImportTestFixtures.createZipSlipPackage(File(dir, "slip_abs.zip"), "/abs/evil.onnx")
        val zipSlipBackslash = ModelImportTestFixtures.createZipSlipPackage(File(dir, "slip_bs.zip"), "a\\..\\..\\evil.onnx")
        val zipBomb = ModelImportTestFixtures.createZipBombPackage(File(dir, "bomb.zip"))
        val zipBombUnknownSize = ModelImportTestFixtures.createZipBombUnknownSizePackage(File(dir, "bomb_unknown.zip"))
        val tooManyEntries = ModelImportTestFixtures.createTooManyEntriesZipPackage(File(dir, "many.zip"))
        val symlinkZip = ModelImportTestFixtures.createSymlinkZipPackage(File(dir, "symlink.zip"))
        val corruptZip = File(dir, "corrupt.zip").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00)) }

        listOf(
            "zipSlipDotDot" to zipSlipDotDot,
            "zipSlipAbs" to zipSlipAbs,
            "zipSlipBackslash" to zipSlipBackslash,
            "zipBomb" to zipBomb,
            "zipBombUnknownSize" to zipBombUnknownSize,
            "tooManyEntries" to tooManyEntries,
            "symlinkZip" to symlinkZip,
            "corruptZip" to corruptZip,
        ).forEach { (label, badZip) ->
            val res = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(badZip)) }
            assertTrue("Security archive '$label' MUST be rejected", res.isFailure)
        }

        // T2-F4-06 timeout guard: slow InputStream exceeding ZipModelSecurityValidator extraction timeout aborts cleanly
        val timeoutImporter = ModelPackageImporter(
            context = h.context,
            storage = h.importedModelStorage,
            zipValidator = ZipModelSecurityValidator(extractTimeoutMs = 40L),
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = h.testModelRuntimeVerifier),
        )
        val validBytes = ModelImportTestFixtures.createValidSceneOnnxZip(File(dir, "valid_for_slow.zip")).readBytes()
        val slowStream = object : FilterInputStream(ByteArrayInputStream(validBytes)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                Thread.sleep(90L)
                return super.read(b, off, len)
            }
        }
        val timeoutRes = runBlocking { timeoutImporter.importFromInputStream(slowStream) }
        assertTrue("Slow stream exceeding extractTimeoutMs must fail", timeoutRes.isFailure)
        assertFalse(File(h.context.filesDir, "evil.onnx").exists())
        assertImportedStorageCompletelyClean(h)
    }

    @Test
    fun tier2_f5_01_to_05_bogusOnnxCustomOpFunctionSubgraphExternalDataTruncatedVarintAndTfliteCustom() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "bad_model_formats").apply { mkdirs() }

        val badPackages = listOf(
            "bogusMagic" to ModelImportTestFixtures.createBogusOnnxMagicZipPackage(File(dir, "bogus.zip")),
            "customOpset" to ModelImportTestFixtures.createCustomOpOnnxZipPackage(
                File(dir, "custom_opset.zip"),
                customDomain = "com.evil.custom",
                inOpsetImport = true,
                inNodeDomain = false,
            ),
            "customNode" to ModelImportTestFixtures.createCustomOpOnnxZipPackage(
                File(dir, "custom_node.zip"),
                customDomain = "ai.onnx.contrib",
                inOpsetImport = false,
                inNodeDomain = true,
            ),
            "customFn" to ModelImportTestFixtures.createCustomOpFunctionZipPackage(File(dir, "custom_fn.zip")),
            "customSubIf" to ModelImportTestFixtures.createCustomOpSubgraphZipPackage(File(dir, "custom_if.zip"), useGraphsList = false),
            "customSubLoop" to ModelImportTestFixtures.createCustomOpSubgraphZipPackage(File(dir, "custom_loop.zip"), useGraphsList = true),
            "externalData" to ModelImportTestFixtures.createExternalDataZipPackage(File(dir, "external_data.zip")),
            "truncatedVarint" to ModelImportTestFixtures.createTruncatedVarintZipPackage(File(dir, "trunc_varint.zip"), overlong = false),
            "overlongVarint" to ModelImportTestFixtures.createTruncatedVarintZipPackage(File(dir, "overlong_varint.zip"), overlong = true),
            "badTfliteMagic" to ModelImportTestFixtures.createInvalidTfliteHeaderZipPackage(File(dir, "bad_tfl_magic.zip")),
            "tflCustom32" to ModelImportTestFixtures.createCustomOpTfliteZipPackage(File(dir, "tfl_custom32.zip"), 32, "evil_custom"),
            "tflCustomOpcodeOnly" to ModelImportTestFixtures.createCustomOpTfliteZipPackage(File(dir, "tfl_opcode32.zip"), 32, null),
            "tflCustomStrOnly" to ModelImportTestFixtures.createCustomOpTfliteZipPackage(File(dir, "tfl_custom_str.zip"), 25, "evil_custom"),
        )

        badPackages.forEach { (label, badZip) ->
            val res = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(badZip)) }
            assertTrue("Adversarial model format '$label' MUST be rejected", res.isFailure)
        }
        assertImportedStorageCompletelyClean(h)
    }

    @Test
    fun tier2_f6_01_to_05_allSlotContractMismatchesAndDummyInferenceFailureOrTimeout() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(smokeTimeoutMs = 150L))
        val dir = File(h.mediaFactory.tempRoot, "contract_mismatches").apply { mkdirs() }

        val mismatches = listOf(
            "schema" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_schema.zip"), "scene", ContractMismatchKind.UNSUPPORTED_SCHEMA_VERSION),
            "arch" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_arch.zip"), "semantic", ContractMismatchKind.SLOT_ARCH_MISMATCH),
            "prefix" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_prefix.zip"), "scene", ContractMismatchKind.INVALID_PROVIDER_PREFIX),
            "filesTrav" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_files_trav.zip"), "scene", ContractMismatchKind.MANIFEST_FILES_PATH_TRAVERSAL),
            "missingSem" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_missing_sem.zip"), "semantic", ContractMismatchKind.MISSING_AUXILIARY_FILE),
            "missingOcr" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_missing_ocr.zip"), "ocr", ContractMismatchKind.MISSING_AUXILIARY_FILE),
            "labels" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_labels.zip"), "scene", ContractMismatchKind.WRONG_LABELS_COUNT),
            "sceneBg" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_scene_bg.zip"), "scene", ContractMismatchKind.SCENE_BACKGROUND_OFF_BY_ONE),
            "dict" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_dict.zip"), "ocr", ContractMismatchKind.WRONG_DICT_SIZE),
            "dtype" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_dtype.zip"), "semantic", ContractMismatchKind.WRONG_TENSOR_DTYPE),
            "dim" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_dim.zip"), "semantic", ContractMismatchKind.WRONG_TENSOR_DIM),
            "semImg" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_sem_img.zip"), "semantic", ContractMismatchKind.SEMANTIC_IMAGE_SIZE_MISMATCH),
            "faceOut" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_face_out.zip"), "face", ContractMismatchKind.WRONG_FACE_DETECTOR_OUTPUT_COUNT),
            "faceRec" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_face_rec.zip"), "face", ContractMismatchKind.FACE_RECOGNIZER_INPUT_MISMATCH),
            "faceDim" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_face_dim.zip"), "face", ContractMismatchKind.FACE_EMBEDDING_DIM_MISMATCH),
            "faceKps" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_face_kps.zip"), "face", ContractMismatchKind.FACE_NO_FIVE_POINT_LANDMARKS),
            "faceStride" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_face_stride.zip"), "face", ContractMismatchKind.FACE_SCRFD_STRIDES_MISMATCH),
            "ocrH" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_ocr_h.zip"), "ocr", ContractMismatchKind.OCR_REC_HEIGHT_MISMATCH),
            "ocrDet" to ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "m_ocr_det.zip"), "ocr", ContractMismatchKind.OCR_DET_OUTPUT_SHAPE_MISMATCH),
        )
        mismatches.forEach { (label, badZip) ->
            val res = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(badZip)) }
            assertTrue("Contract mismatch '$label' MUST be rejected", res.isFailure)
        }
        assertImportedStorageCompletelyClean(h)

        // T2-F6-05: Valid semantic & TFLite zips rejected when ModelRuntimeVerifier throws OR times out
        val validSem = ModelImportTestFixtures.createValidSemanticZip(File(dir, "valid_sem.zip"))
        val validTfl = ModelImportTestFixtures.createValidSceneTfliteZip(File(dir, "valid_tfl.zip"))

        h.testModelRuntimeVerifier.failWithMessage = "ORT dummy run crashed"
        assertTrue(runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(validSem)) }.isFailure)
        assertTrue(runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(validTfl)) }.isFailure)
        assertImportedStorageCompletelyClean(h)

        h.testModelRuntimeVerifier.failWithMessage = null
        h.testModelRuntimeVerifier.delayMs = 500L
        val timedOutSem = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(validSem)) }
        assertTrue("Dummy inference exceeding smokeTimeoutMs must fail", timedOutSem.isFailure)
        val timedOutTfl = runBlocking { h.modelPackageImporter.importFromUri(Uri.fromFile(validTfl)) }
        assertTrue("TFLite dummy inference exceeding smokeTimeoutMs must fail", timedOutTfl.isFailure)
        assertImportedStorageCompletelyClean(h)
        assertEquals(h.fakeSemanticProvider.providerId, h.capabilityRegistry.getActiveProviderId("semantic"))
    }

    @Test
    fun tier2_f7_01_to_05_corruptedImportedSubdirUtf8BpeDeletedWeightsAndMultiVersionSlot() {
        val h1 = createHarness()
        val dir = File(h1.mediaFactory.tempRoot, "f7_dir").apply { mkdirs() }

        // Seed two valid versions in the same slot (T2-F7-05)
        val semV2Zip = ModelImportTestFixtures.createValidSemanticZip(
            File(dir, "sem_v2.zip"),
            providerId = "imported:semantic:eva02_v2",
            displayName = "EVA02 v2",
        )
        val semV3Zip = ModelImportTestFixtures.createValidSemanticZip(
            File(dir, "sem_v3.zip"),
            providerId = "imported:semantic:eva02_v3",
            displayName = "EVA02 v3",
        )
        val recV2 = runBlocking { h1.modelPackageImporter.importFromUri(Uri.fromFile(semV2Zip)) }.getOrThrow()
        val recV3 = runBlocking { h1.modelPackageImporter.importFromUri(Uri.fromFile(semV3Zip)) }.getOrThrow()

        // T2-F7-01: Seed a corrupted subdir alongside valid imports -> restart skips corrupt subdir without crashing
        val badSubdir = File(importedModelsRoot(h1), "semantic/corrupt_entry").apply { mkdirs() }
        File(badSubdir, "manifest.json").writeText("{broken json")
        File(badSubdir, "import_meta.json").writeText("{broken meta")

        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2
        assertTrue(h2.capabilityRegistry.hasProvider("semantic", recV2.providerId))
        assertTrue(h2.capabilityRegistry.hasProvider("semantic", recV3.providerId))
        assertEquals(2, h2.modelPackageImporter.listImportedModels("semantic").size)

        // T2-F7-02: Imported semantic UTF-8 CJK vocab.json & merges.txt tokenize cleanly via File-backed ClipBpeTokenizer
        val vocabFile = File(recV2.storageDirPath, "vocab.json")
        val mergesFile = File(recV2.storageDirPath, "merges.txt")
        val tokenizer = vocabFile.bufferedReader(StandardCharsets.UTF_8).use { vr ->
            mergesFile.bufferedReader(StandardCharsets.UTF_8).use { mr ->
                ClipBpeTokenizer(vr, mr, 77)
            }
        }
        val tokens = tokenizer.encode("海边 cat")
        assertEquals(77, tokens.size)
        assertEquals(49406L, tokens[0])
        assertTrue(tokens.any { it == 49407L })

        // T2-F7-03: Externally deleting imported weights file degrades gracefully without process crash
        File(recV2.storageDirPath, "visual.onnx").delete()
        val providerV2 = h2.capabilityRegistry.getProvider<SemanticEmbedProvider>("semantic", recV2.providerId)!!
        val dummyPhoto = runBlocking { h2.seeder.seedPhoto("DCIM/Camera/missing_weight.png") }
        val degradedImgVec = runBlocking { providerV2.embedImage(File(dummyPhoto.filePath)) }
        assertNull("Missing weight file must degrade to null instead of crashing process", degradedImgVec)

        // T2-F7-04 & T2-F7-05: unregister unknown returns false; unregister v2 leaves v3 intact
        assertFalse(h2.capabilityRegistry.unregisterProvider("unknown_slot", "imported:semantic:nope"))
        assertFalse(h2.capabilityRegistry.unregisterProvider("semantic", "imported:semantic:missing"))
        assertTrue(h2.capabilityRegistry.unregisterProvider("semantic", recV2.providerId))
        assertFalse(h2.capabilityRegistry.hasProvider("semantic", recV2.providerId))
        assertTrue(h2.capabilityRegistry.hasProvider("semantic", recV3.providerId))
    }

    @Test
    fun tier2_f8_01_to_03_and_05_missingDiskAutoFallbackBlankIdCorruptPendingAndRapidSwitchRestart() {
        val h1 = createHarness()
        val dir = File(h1.mediaFactory.tempRoot, "f8_edge").apply { mkdirs() }
        val semAZip = ModelImportTestFixtures.createValidSemanticZip(
            File(dir, "sem_a.zip"),
            providerId = "imported:semantic:model_a",
            displayName = "Model A",
        )
        val semBZip = ModelImportTestFixtures.createValidSemanticZip(
            File(dir, "sem_b.zip"),
            providerId = "imported:semantic:model_b",
            displayName = "Model B",
        )
        val sceneZip = ModelImportTestFixtures.createValidSceneOnnxZip(File(dir, "scene_missing.zip"))

        val (recA, recB, recScene) = runBlocking {
            val a = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semAZip)).getOrThrow()
            val b = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semBZip)).getOrThrow()
            val sc = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(sceneZip)).getOrThrow()
            // T2-F8-05: Rapid consecutive switches A -> B -> A before restart
            h1.modelSelectionCoordinator.switchActiveProvider("semantic", a.providerId).getOrThrow()
            h1.modelSelectionCoordinator.switchActiveProvider("semantic", b.providerId).getOrThrow()
            h1.modelSelectionCoordinator.switchActiveProvider("semantic", a.providerId).getOrThrow()
            // Also activate scene, then delete its directory on disk before restart (T2-F8-01)
            h1.modelSelectionCoordinator.switchActiveProvider("scene", sc.providerId).getOrThrow()
            // Seed blank/unknown legacy ID on face & empty pending stage (T2-F8-02, T2-F8-03)
            h1.settingsStore.setActiveProviderId("face", "legacy:unknown:dead_id")
            h1.settingsStore.addPendingRebuildStages(listOf("", "   "))
            listOf(a, b, sc)
        }
        File(recScene.storageDirPath).deleteRecursively()

        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2

        // T2-F8-05: Final rapid switch A wins deterministically
        assertEquals(recA.providerId, h2.capabilityRegistry.getActiveProviderId("semantic"))
        assertTrue(h2.capabilityRegistry.hasProvider("semantic", recB.providerId))
        // T2-F8-01: Missing disk dir for scene auto-falls back to default & clears stale DataStore key
        assertEquals(h2.fakeSceneProvider.providerId, h2.capabilityRegistry.getActiveProviderId("scene"))
        val persistedAfter = runBlocking { h2.settingsRepository.getActiveProviderIdsSnapshot() }
        assertFalse("Stale scene key must be cleared after auto-fallback", "scene" in persistedAfter)
        // T2-F8-02: Unknown legacy ID on face falls back to built-in default
        assertEquals(h2.fakeFaceProvider.providerId, h2.capabilityRegistry.getActiveProviderId("face"))
        // T2-F8-03: Blank pending rebuild stages filtered cleanly; UI opens without crash
        openPluginManager(h2)
        ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
    }

    @Test
    fun tier2_f9_01_to_05_quiesceGateBadSwitchStageIsolationAnchorInvalidationAndInactiveDelete() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "f9_edge").apply { mkdirs() }
        val semZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "sem.zip"))
        val sem2Zip = ModelImportTestFixtures.createValidSemanticZip(
            File(dir, "sem2.zip"),
            providerId = "imported:semantic:inactive_sem",
            displayName = "Inactive Sem",
        )
        val faceZip = ModelImportTestFixtures.createValidFaceZip(File(dir, "face.zip"))
        val ocrZip = ModelImportTestFixtures.createValidOcrZip(File(dir, "ocr.zip"))

        // T2-F9-04: Register real ClipZeroShotSceneProvider & compute/cache anchors on initial space
        val clipSceneProvider: ClipZeroShotSceneProvider = h.registerClipZeroShotSceneProvider(asDefault = true)
        val computedBefore = runBlocking { clipSceneProvider.getOrComputeAnchors() }
        assertNotNull(computedBefore)
        val modelsDir = File(h.context.filesDir, "models")
        val anchorFilesBefore = modelsDir.listFiles { f -> f.name.startsWith("clip_anchors_v") && f.name.endsWith(".bin") }.orEmpty()
        assertTrue("ClipZeroShotSceneProvider must write clip_anchors_*.bin", anchorFilesBefore.isNotEmpty())

        val (semRec, sem2Rec, faceRec, ocrRec) = runBlocking {
            val s1 = h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()
            val s2 = h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(sem2Zip)).getOrThrow()
            val f = h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(faceZip)).getOrThrow()
            val o = h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(ocrZip)).getOrThrow()
            listOf(s1, s2, f, o)
        }

        // T2-F9-01: Switching while EnhancementResourceGate is held waits cleanly before releasing old session
        runBlocking {
            val gateEntered = CompletableDeferred<Unit>()
            val allowGateRelease = CompletableDeferred<Unit>()
            val activeWork = async(Dispatchers.Default) {
                EnhancementResourceGate.withInteractiveAi {
                    gateEntered.complete(Unit)
                    allowGateRelease.await()
                }
            }
            gateEntered.await()
            val switchDeferred = async(Dispatchers.Default) {
                h.modelSelectionCoordinator.switchActiveProvider("semantic", semRec.providerId)
            }
            // Wait until coordinator signals quiesce/maintenance gate
            val deadline = System.nanoTime() + 3_000_000_000L
            while (!EnhancementResourceGate.isMaintenanceRequested && System.nanoTime() < deadline) {
                kotlinx.coroutines.delay(10L)
            }
            assertTrue("Coordinator must request exclusive maintenance gate", EnhancementResourceGate.isMaintenanceRequested)
            assertEquals("Old provider must NOT be released while gate is held", 0, h.fakeSemanticProvider.releaseCount.get())
            allowGateRelease.complete(Unit)
            activeWork.await()
            assertTrue(switchDeferred.await().isSuccess)
            assertEquals("Old provider released cleanly after gate drained", 1, h.fakeSemanticProvider.releaseCount.get())
        }

        // Verify ClipZeroShotSceneProvider disk anchors were invalidated on semantic switch (T2-F9-04)
        val anchorFilesAfter = modelsDir.listFiles { f -> f.name.startsWith("clip_anchors_v") && f.name.endsWith(".bin") }.orEmpty()
        assertTrue("ClipZeroShotSceneProvider disk anchors must be deleted on semantic switch", anchorFilesAfter.isEmpty())

        // T2-F9-02: Switching to non-existent providerId or mismatched slotId fails cleanly
        val badProviderSwitch = runBlocking { h.modelSelectionCoordinator.switchActiveProvider("semantic", "imported:semantic:does_not_exist") }
        val badSlotSwitch = runBlocking { h.modelSelectionCoordinator.switchActiveProvider("quality", "fake:quality") }
        assertTrue(badProviderSwitch.isFailure)
        assertTrue(badSlotSwitch.isFailure)
        assertEquals(semRec.providerId, h.capabilityRegistry.getActiveProviderId("semantic"))

        // T2-F9-03: Switching face / ocr records only core:face / core:ocr (clear previous pending first)
        runBlocking { h.modelSelectionCoordinator.dismissPendingRebuildStages() }
        val faceOutcome = runBlocking { h.modelSelectionCoordinator.switchActiveProvider("face", faceRec.providerId).getOrThrow() }
        assertEquals(setOf(AnalysisStage.STAGE_FACE), faceOutcome.affectedStages)
        assertEquals(setOf(AnalysisStage.STAGE_FACE), runBlocking { h.settingsStore.pendingRebuildStages.first() })

        runBlocking { h.modelSelectionCoordinator.dismissPendingRebuildStages() }
        val ocrOutcome = runBlocking { h.modelSelectionCoordinator.switchActiveProvider("ocr", ocrRec.providerId).getOrThrow() }
        assertEquals(setOf(AnalysisStage.STAGE_OCR), ocrOutcome.affectedStages)
        assertEquals(setOf(AnalysisStage.STAGE_OCR), runBlocking { h.settingsStore.pendingRebuildStages.first() })

        // T2-F9-05: Deleting INACTIVE imported model leaves active imported model active, no release on active, no rebuild prompt
        runBlocking { h.modelSelectionCoordinator.dismissPendingRebuildStages() }
        val activeSemReleaseBefore = h.fakeSemanticProvider.releaseCount.get()
        val delInactive = runBlocking {
            h.modelSelectionCoordinator.deleteImportedModelAndFallback("semantic", sem2Rec.providerId).getOrThrow()
        }
        assertFalse(delInactive.fellBackToDefault)
        assertTrue(delInactive.affectedStages.isEmpty())
        assertEquals(semRec.providerId, h.capabilityRegistry.getActiveProviderId("semantic"))
        assertEquals(activeSemReleaseBefore, h.fakeSemanticProvider.releaseCount.get())
        assertTrue(runBlocking { h.settingsStore.pendingRebuildStages.first() }.isEmpty())
        assertZeroAutoEnqueue(h)
    }

    @Test
    fun tier2_f10_01_to_03_longDisplayNameDoubleTapGuardAndNoRemoteDownloadPhone() {
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                modelRuntimeVerifier = ConfigurableTestModelRuntimeVerifier(delayMs = 200L),
            ),
        )
        val dir = File(h.mediaFactory.tempRoot, "f10_phone").apply { mkdirs() }
        val longNameZip = ModelImportTestFixtures.createValidSemanticZip(
            File(dir, "long_name.zip"),
            providerId = "imported:semantic:long_cjk_special",
            displayName = "超长模型名称_EVA02-CLIP-B/16@224【二次元/写实/漫画/全栈测试版_v1.0.2026】#special!",
        )

        openPluginManager(h, tablet = false)

        // T2-F10-03: Zero remote download UI + "进入换脸" -> FaceSwapScreen -> "返回"
        scrollToTag("saf_import_card").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "不支持应用内远程下载", substring = true).assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("开始下载", substring = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "进入换脸").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()

        // T2-F10-02: Double-tapping import button while SAF operation is deferred/in-flight executes only once
        h.activityResultRegistry.deferDispatch = true
        h.activityResultRegistry.enqueueOpenDocumentResult(Uri.fromFile(longNameZip))
        h.activityResultRegistry.enqueueOpenDocumentResult(Uri.fromFile(longNameZip))
        scrollToTag("saf_import_button").performClick()
        h.activityResultRegistry.dispatchNextPending()
        // Immediately trigger second import call at VM level while busyOperation == true
        h.requiredPluginViewModel.importModelPackage(Uri.fromFile(longNameZip))
        h.activityResultRegistry.deferDispatch = false
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "guarded import finishes") {
            !h.requiredPluginViewModel.busyOperation.value &&
                composeRule.onAllNodes(hasTestTag("saf_import_success")).fetchSemanticsNodes(false).isNotEmpty()
        }
        assertEquals("Double-tap guard must prevent duplicate import", 1, h.modelPackageImporter.listImportedModels("semantic").size)

        // T2-F10-01 (phone 412dp): Long CJK/special displayName renders cleanly without Compose crash
        scrollToTag("provider_row_semantic_imported:semantic:long_cjk_special").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = ComposeE2eUtils.TABLET_QUALIFIERS)
    fun tier2_f10_01_tabletLayout_longDisplayNameRendersCleanly() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "f10_tablet").apply { mkdirs() }
        val longNameZip = ModelImportTestFixtures.createValidSemanticZip(
            File(dir, "long_name_tab.zip"),
            providerId = "imported:semantic:tablet_long_cjk",
            displayName = "平板端超长测试模型_EVA02-CLIP-B/16@224_中文特殊字符@#￥%……&*",
        )
        runBlocking { h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(longNameZip)).getOrThrow() }

        openPluginManager(h, tablet = true)
        scrollToTag("provider_row_semantic_imported:semantic:tablet_long_cjk").assertIsDisplayed()
        scrollToTag("slot_card_ocr").assertIsDisplayed()
    }

    // =========================================================================
    // Tier 3: Cross-Feature Pairwise Combinations (T3-01 .. T3-11; T3-12 in ModelFlavorIsolationE2eTest)
    // =========================================================================

    @Test
    fun tier3_01_to_03_safValidVsCustomOpZipSlipRecoveryAndAllFourSlotsSimultaneous() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "t3_01_03").apply { mkdirs() }
        val zipSlip = ModelImportTestFixtures.createZipSlipPackage(File(dir, "slip.zip"))
        val customOp = ModelImportTestFixtures.createCustomOpOnnxZipPackage(File(dir, "custom.zip"))
        val semanticZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "sem.zip"))
        val sceneTfliteZip = ModelImportTestFixtures.createValidSceneTfliteZip(File(dir, "scene_tfl.zip"))
        val faceZip = ModelImportTestFixtures.createValidFaceZip(File(dir, "face.zip"))
        val ocrZip = ModelImportTestFixtures.createValidOcrZip(File(dir, "ocr.zip"))

        openPluginManager(h)

        // T3-01 & T3-02: Zip Slip + custom-op rejected via SAF UI with zero residue, followed immediately by valid SAF imports
        importViaSafUi(h, zipSlip, expectSuccess = false)
        assertImportedStorageCompletelyClean(h)
        importViaSafUi(h, customOp, expectSuccess = false)
        assertImportedStorageCompletelyClean(h)

        // T3-03: Import all 4 slots into same app session
        listOf(semanticZip, sceneTfliteZip, faceZip, ocrZip).forEach { zip ->
            importViaSafUi(h, zip, expectSuccess = true)
        }
        assertEquals(4, h.modelPackageImporter.listImportedModels().size)
        assertTrue(h.capabilityRegistry.hasProvider("semantic", "imported:semantic:eva02_b16_test"))
        assertTrue(h.capabilityRegistry.hasProvider("scene", "imported:scene:mobilenet_tflite_test"))
        assertTrue(h.capabilityRegistry.hasProvider("face", "imported:face:scrfd_arcface_test"))
        assertTrue(h.capabilityRegistry.hasProvider("ocr", "imported:ocr:ppocr_test"))
        assertNoStagingLeftover(h)
    }

    @Test
    fun tier3_04_to_06_switchInvalidationManualRebuildAndRestartDeleteFallback() {
        val h1 = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        val zipsDir = File(h1.mediaFactory.tempRoot, "t3_lifecycle").apply { mkdirs() }
        val semanticZip = ModelImportTestFixtures.createValidSemanticZip(File(zipsDir, "sem.zip"))

        val photo = runBlocking {
            val e = h1.seeder.seedPhoto("DCIM/Camera/t3_photo.png")
            h1.seeder.commitAndPublish()
            e
        }
        val clipScene = h1.registerClipZeroShotSceneProvider(asDefault = true)
        runBlocking { clipScene.getOrComputeAnchors() }

        openPluginManager(h1)

        // T3-04 + T3-05: Import & activate semantic via UI -> invalidates vector index + CLIP anchors -> manual rebuild via AnalysisMaintenanceScreen
        importViaSafUi(h1, semanticZip, expectSuccess = true)
        val semId = "imported:semantic:eva02_b16_test"
        val pipelineBeforeSwitch = h1.currentPluginAnalysisPipeline()
        scrollToClickableTag("switch_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "semantic switch in UI") {
            !h1.requiredPluginViewModel.busyOperation.value &&
                h1.capabilityRegistry.getActiveProviderId("semantic") == semId
        }
        assertTrue(h1.vectorIndexInvalidationCount.get() >= 1)
        assertNotEquals(pipelineBeforeSwitch.pipelineScope, h1.currentPluginAnalysisPipeline().pipelineScope)
        assertSame(h1.currentPluginAnalysisPipeline(), h1.hybridIndexer.getPluginPipeline())
        assertZeroAutoEnqueue(h1)

        // T3-05: Manual rebuild banner -> AnalysisMaintenanceScreen -> "语义索引" "重新执行" -> "开始"
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "前往按阶段重建").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建").assertIsDisplayed()
        clickStageRerunButton("语义索引")

        ComposeE2eUtils.waitUntilCondition(composeRule, description = "manual core:semantic task enqueued") {
            h1.workManagerHelper.hasEnqueuedUniqueWork(h1.context, "analysis_task_queue") &&
                !runBlocking { h1.settingsStore.pendingRebuildStages.first() }.contains(AnalysisStage.STAGE_SEMANTIC)
        }
        assertTrue(h1.workManagerHelper.hasEnqueuedUniqueWork(h1.context, "analysis_task_queue"))
        val activeUserTasks = runBlocking { h1.database.analysisTaskDao().countActiveUserTasks() }
        assertTrue("Manual stage rerun must insert user analysis task for seeded photo ${photo.filePath}", activeUserTasks >= 1)

        // T3-06: Restart preserving persisted semantic selection -> delete active -> auto-fallback -> restart again
        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2
        assertEquals(semId, h2.capabilityRegistry.getActiveProviderId("semantic"))
        val ortDir = ortOptCacheDir(h2).apply { mkdirs() }
        val ortCache = File(ortDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider(semId)}visual_100_1.onnx").apply { writeText("c") }
        val delRes = runBlocking { h2.modelSelectionCoordinator.deleteImportedModelAndFallback("semantic", semId).getOrThrow() }
        assertTrue(delRes.fellBackToDefault)
        assertFalse(ortCache.exists())

        val h3 = h2.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h3
        assertEquals(h3.fakeSemanticProvider.providerId, h3.capabilityRegistry.getActiveProviderId("semantic"))
        assertTrue(h3.modelPackageImporter.listImportedModels("semantic").isEmpty())
    }

    @Test
    fun tier3_07_corruptOrDeletedActiveModelOnDiskAutoFallsBackInPluginManagerUiOnRestart() {
        val h1 = createHarness()
        val zipsDir = File(h1.mediaFactory.tempRoot, "t3_07").apply { mkdirs() }
        val sceneZip = ModelImportTestFixtures.createValidSceneOnnxZip(File(zipsDir, "scene.zip"))

        val sceneRec = runBlocking {
            val rec = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(sceneZip)).getOrThrow()
            h1.modelSelectionCoordinator.switchActiveProvider("scene", rec.providerId).getOrThrow()
            rec
        }
        assertEquals(sceneRec.providerId, h1.capabilityRegistry.getActiveProviderId("scene"))
        File(sceneRec.storageDirPath).deleteRecursively()

        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2
        assertEquals(h2.fakeSceneProvider.providerId, h2.capabilityRegistry.getActiveProviderId("scene"))
        openPluginManager(h2)
        scrollToTag("slot_card_scene").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "当前启用：${h2.fakeSceneProvider.displayName}").assertIsDisplayed()
    }

    @Test
    fun tier3_08_to_10_activeSlotProtectedFromBadImportSceneSwapAndTimeoutIsolation() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true, smokeTimeoutMs = 150L))
        val dir = File(h.mediaFactory.tempRoot, "t3_08_10").apply { mkdirs() }
        val sceneOnnxZip = ModelImportTestFixtures.createValidSceneOnnxZip(File(dir, "scene_onnx.zip"))
        val sceneTfliteZip = ModelImportTestFixtures.createValidSceneTfliteZip(File(dir, "scene_tfl.zip"))
        val badSceneZip = ModelImportTestFixtures.createCustomOpOnnxZipPackage(File(dir, "bad_scene.zip"))

        val originalPm = h.analysisProgressManager
        val sceneOnnxRec = runBlocking { h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(sceneOnnxZip)).getOrThrow() }
        val sceneTflRec = runBlocking { h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(sceneTfliteZip)).getOrThrow() }

        // T3-09: Switch scene ONNX -> switch scene TFLite -> fallback to built-in default
        runBlocking {
            h.modelSelectionCoordinator.switchActiveProvider("scene", sceneOnnxRec.providerId).getOrThrow()
            h.modelSelectionCoordinator.switchActiveProvider("scene", sceneTflRec.providerId).getOrThrow()
        }
        assertSame(originalPm, h.currentPluginAnalysisPipeline().progressManager)

        // T3-08: Import bad archive while imported model is active in that slot -> rejected, active model stays intact
        val badRes = runBlocking { h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(badSceneZip)) }
        assertTrue(badRes.isFailure)
        assertEquals(sceneTflRec.providerId, h.capabilityRegistry.getActiveProviderId("scene"))

        // T3-10: Dummy-inference timeout during import does not hang UI or poison CapabilityRegistryV2
        val validSem = ModelImportTestFixtures.createValidSemanticZip(File(dir, "sem_timeout.zip"))
        h.testModelRuntimeVerifier.delayMs = 500L
        openPluginManager(h)
        importViaSafUi(h, validSem, expectSuccess = false)
        assertFalse(h.capabilityRegistry.hasProvider("semantic", "imported:semantic:eva02_b16_test"))
        assertEquals(sceneTflRec.providerId, h.capabilityRegistry.getActiveProviderId("scene"))
        h.testModelRuntimeVerifier.delayMs = 0L

        // Complete T3-09 fallback to built-in
        scrollToClickableTag("fallback_scene").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "scene fallback to built-in") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("scene") == h.fakeSceneProvider.providerId
        }
        assertSame(originalPm, h.currentPluginAnalysisPipeline().progressManager)
        assertZeroAutoEnqueue(h)
    }

    @Test
    fun tier3_11_phoneLayout_persistedSelectionsAndPendingRebuildSurviveRestart() {
        val h1 = createHarness()
        val dir = File(h1.mediaFactory.tempRoot, "t3_11_phone").apply { mkdirs() }
        val semZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "sem.zip"))
        val rec = runBlocking {
            val r = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()
            h1.modelSelectionCoordinator.switchActiveProvider("semantic", r.providerId).getOrThrow()
            r
        }

        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2
        openPluginManager(h2, tablet = false)
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        scrollToTag("slot_card_semantic").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "当前启用：${rec.displayName}").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = ComposeE2eUtils.TABLET_QUALIFIERS)
    fun tier3_11_tabletLayout_persistedSelectionsAndPendingRebuildSurviveRestart() {
        val h1 = createHarness()
        val dir = File(h1.mediaFactory.tempRoot, "t3_11_tablet").apply { mkdirs() }
        val semZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "sem.zip"))
        val rec = runBlocking {
            val r = h1.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()
            h1.modelSelectionCoordinator.switchActiveProvider("semantic", r.providerId).getOrThrow()
            r
        }

        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2
        openPluginManager(h2, tablet = true)
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        scrollToTag("slot_card_semantic").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "当前启用：${rec.displayName}").assertIsDisplayed()
    }

    // =========================================================================
    // Tier 4: Real-World End-User Scenarios (T4-01 .. T4-06)
    // =========================================================================

    @Test
    fun tier4_01_upgradeSemanticSearchModelEndToEndUserJourney() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        val sunsetPhoto = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/sunset_beach.png", color = Color.rgb(240, 140, 60))
            h.seeder.seedPhoto("DCIM/Camera/office_desk.png", color = Color.rgb(90, 90, 100))
            h.seeder.commitAndPublish()
            p
        }
        val zipsDir = File(h.mediaFactory.tempRoot, "t4_01").apply { mkdirs() }
        val validSemantic = ModelImportTestFixtures.createValidSemanticZip(File(zipsDir, "eva02_b16.zip"))
        val semId = "imported:semantic:eva02_b16_test"

        openPluginManager(h)
        importViaSafUi(h, validSemantic, expectSuccess = true)

        // Activate imported semantic provider in UI
        scrollToClickableTag("switch_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "imported semantic active") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("semantic") == semId
        }
        assertZeroAutoEnqueue(h)

        // Manual rebuild prompt -> AnalysisMaintenanceScreen -> manual core:semantic rerun
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "前往按阶段重建").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建").assertIsDisplayed()
        clickStageRerunButton("语义索引")
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "core:semantic manually enqueued") {
            h.workManagerHelper.hasEnqueuedUniqueWork(h.context, "analysis_task_queue") &&
                !runBlocking { h.settingsStore.pendingRebuildStages.first() }.contains(AnalysisStage.STAGE_SEMANTIC)
        }
        assertTrue(runBlocking { h.database.analysisTaskDao().countActiveUserTasks() } >= 1)

        // Bind deterministic 512D session to imported record so search tab exercises ClipBpeTokenizer + 512D space on JVM
        val semRec = h.modelPackageImporter.listImportedModels("semantic").first { it.providerId == semId }
        val vecSunset = FloatArray(512) { idx -> if (idx == 0) 1f else 0f }
        val testSessionFactory = object : ImportedOnnxSessionFactory {
            override fun createSession(
                cacheKey: String,
                modelFile: File,
                disableXnnpack: Boolean,
                intraOpThreads: Int,
            ): ImportedOnnxSessionHandle = object : ImportedOnnxSessionHandle {
                override val inputNames: Set<String> = setOf("text")
                override fun inputDataType(inputName: String) = TensorDataType.INT64
                override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult =
                    object : ImportedOnnxRunResult {
                        override val outputs = mapOf("text_embeddings" to arrayOf(vecSunset))
                        override val firstOutputValue: Any? = outputs["text_embeddings"]
                        override fun close() = Unit
                    }
                override fun close() = Unit
            }
        }
        val jvmTestableImportedSemantic = ImportedClipSemanticProvider(semRec, testSessionFactory) { _, _ -> null }
        h.capabilityRegistry.registerProvider("semantic", semId, jvmTestableImportedSemantic, isDefault = false, providerType = ProviderType.IMPORTED)
        h.capabilityRegistry.activateProvider("semantic", semId)
        runBlocking {
            h.seeder.seedSemanticEmbeddings(
                provider = jvmTestableImportedSemantic,
                vectorsByPath = mapOf(sunsetPhoto.filePath to vecSunset),
                activateMeta = true,
            )
            h.seeder.commitAndPublish()
        }

        // Navigate back to Main -> "搜索" tab -> toggle semantic search -> query "sunset"
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        val semanticSwitchMatcher = isToggleable() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ComposeE2eUtils.waitUntilExists(composeRule, semanticSwitchMatcher).performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("sunset")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 500L, cycles = 3)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "sunset_beach.png").assertIsDisplayed()
    }

    @Test
    fun tier4_01b_midIncrementalAnalysisSwitchThenManualSemanticRerunClearsSpaceMismatch() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/mid_scan_beach.png", color = Color.rgb(240, 150, 70))
            h.seeder.commitAndPublish(generation = 2L)
            p
        }
        val scanId = "scan-e2e-mid-inc"
        val preSwitchPipelineScope = h.currentPluginAnalysisPipeline().pipelineScope
        val strandedOcrScope = com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline.buildStageTaskScope(
            pipelineScope = preSwitchPipelineScope,
            stageId = AnalysisStage.STAGE_OCR,
            modelVersion = 4,
        )
        runBlocking {
            val now = System.currentTimeMillis()
            h.database.scanRunDao().insert(
                ScanRunEntity(
                    scanId = scanId,
                    generation = 2L,
                    scanType = ScanRunEntity.TYPE_INCREMENTAL,
                    status = ScanRunEntity.STATUS_COMPLETED,
                    mediaStoreCompleted = true,
                    fileSystemCompleted = true,
                    indexAvailability = IndexAvailability.PUBLISHED.name,
                    coreScanState = CoreScanState.COMPLETED.name,
                    enhancementState = EnhancementState.QUEUED.name,
                    startedAt = now,
                    completedAt = now,
                    coreCompletedAt = now,
                ),
            )
            h.seeder.setPipelineState(
                stage = LibraryPipelineStage.INCREMENTAL_ANALYSIS,
                activeRunId = scanId,
                candidateGeneration = 2L,
                publishedGeneration = 2L,
            )
            h.database.analysisTaskDao().enqueueAllForScan(
                listOf(
                    AnalysisTaskEntity(
                        filePath = photo.filePath,
                        sourceVersion = "${photo.modifiedAtMs}:${photo.fileSize}",
                        pipelineScope = strandedOcrScope,
                        scanId = scanId,
                        createdAt = now,
                        updatedAt = now,
                    ),
                ),
                scanId = scanId,
            )
        }

        val zipsDir = File(h.mediaFactory.tempRoot, "t4_01b").apply { mkdirs() }
        val validSemantic = ModelImportTestFixtures.createValidSemanticZip(File(zipsDir, "eva02_b16.zip"))
        val semId = "imported:semantic:eva02_b16_test"

        openPluginManager(h)
        importViaSafUi(h, validSemantic, expectSuccess = true)

        scrollToClickableTag("switch_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "mid-scan semantic switch complete") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("semantic") == semId
        }

        // Pipeline must exit INCREMENTAL_ANALYSIS without auto-enqueuing core:semantic user work
        val settledPipeline = runBlocking { h.database.libraryPipelineDao().get()!! }
        assertTrue(
            "Pipeline must settle out of INCREMENTAL_ANALYSIS after stranded tasks are superseded: ${settledPipeline.stage}",
            settledPipeline.stage == LibraryPipelineStage.READY.name ||
                settledPipeline.stage == LibraryPipelineStage.NEEDS_REBUILD.name,
        )
        assertNull(settledPipeline.activeRunId)
        assertEquals(0, runBlocking { h.database.analysisTaskDao().countActiveForScan(scanId) })
        assertEquals(0, runBlocking { h.database.analysisTaskDao().countActiveUserTasks() })
        assertTrue(
            "analysis_task_queue must remain empty before manual trigger",
            h.workManagerHelper.getWorkInfosForUniqueWork(h.context, "analysis_task_queue").isEmpty(),
        )

        // PendingRebuildBanner -> AnalysisMaintenanceScreen -> manual "语义索引" rerun
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "前往按阶段重建").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建").assertIsDisplayed()
        clickStageRerunButton("语义索引")

        val expectedNewScope = h.currentPluginAnalysisPipeline().stageTaskScopes.getValue(AnalysisStage.STAGE_SEMANTIC)
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "manual core:semantic rerun enqueued under new scope") {
            h.workManagerHelper.hasEnqueuedUniqueWork(h.context, "analysis_task_queue") &&
                runBlocking { h.database.analysisTaskDao().countActive(expectedNewScope) } >= 1
        }
        assertTrue(runBlocking { h.database.analysisTaskDao().countActiveUserTasks() } >= 1)
    }

    @Test
    fun tier4_02_swapSceneClassifierOnnxAndTfliteThenFallbackToBuiltin() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "t4_02").apply { mkdirs() }
        val sceneOnnx = ModelImportTestFixtures.createValidSceneOnnxZip(File(dir, "scene_onnx.zip"))
        val sceneTflite = ModelImportTestFixtures.createValidSceneTfliteZip(File(dir, "scene_tflite.zip"))

        val clipScene = h.registerClipZeroShotSceneProvider(asDefault = true)
        runBlocking { clipScene.getOrComputeAnchors() }

        openPluginManager(h)
        importViaSafUi(h, sceneOnnx, expectSuccess = true)
        importViaSafUi(h, sceneTflite, expectSuccess = true)

        val onnxId = "imported:scene:places_onnx_test"
        val tflId = "imported:scene:mobilenet_tflite_test"

        scrollToClickableTag("switch_scene_$onnxId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "scene ONNX active") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("scene") == onnxId
        }
        assertTrue(h.currentPluginAnalysisPipeline().stageTaskScopes.getValue(AnalysisStage.STAGE_SCENE).contains(onnxId))

        scrollToClickableTag("switch_scene_$tflId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "scene TFLite active") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("scene") == tflId
        }
        assertTrue(h.currentPluginAnalysisPipeline().stageTaskScopes.getValue(AnalysisStage.STAGE_SCENE).contains(tflId))

        scrollToClickableTag("fallback_scene").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "scene fallback to ClipZeroShotSceneProvider") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("scene") == ClipZeroShotSceneProvider.PROVIDER_ID
        }
        assertZeroAutoEnqueue(h)
    }

    @Test
    fun tier4_03_replaceFaceAndOcrModelsSimultaneouslyAndVerifyRestartPersistence() {
        val h1 = createHarness()
        val dir = File(h1.mediaFactory.tempRoot, "t4_03").apply { mkdirs() }
        val faceZip = ModelImportTestFixtures.createValidFaceZip(File(dir, "face.zip"))
        val ocrZip = ModelImportTestFixtures.createValidOcrZip(File(dir, "ocr.zip"))
        val faceId = "imported:face:scrfd_arcface_test"
        val ocrId = "imported:ocr:ppocr_test"

        openPluginManager(h1)
        importViaSafUi(h1, faceZip, expectSuccess = true)
        importViaSafUi(h1, ocrZip, expectSuccess = true)

        scrollToClickableTag("switch_face_$faceId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "face imported active") {
            !h1.requiredPluginViewModel.busyOperation.value &&
                h1.capabilityRegistry.getActiveProviderId("face") == faceId
        }
        scrollToClickableTag("switch_ocr_$ocrId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "ocr imported active") {
            !h1.requiredPluginViewModel.busyOperation.value &&
                h1.capabilityRegistry.getActiveProviderId("ocr") == ocrId
        }

        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2
        assertEquals(faceId, h2.capabilityRegistry.getActiveProviderId("face"))
        assertEquals(ocrId, h2.capabilityRegistry.getActiveProviderId("ocr"))
        val importedMap = h2.modelPackageImporter.listImportedModels().associateBy { it.providerId }
        assertTrue(File(importedMap.getValue(faceId).storageDirPath, "det_10g.onnx").isFile)
        assertTrue(File(importedMap.getValue(ocrId).storageDirPath, "dict.txt").isFile)
    }

    @Test
    fun tier4_04_defenseAgainstUntrustedCommunityZipsPreservesActiveSearchAndCleanDisk() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "t4_04").apply { mkdirs() }
        val untrustedZips = listOf(
            ModelImportTestFixtures.createZipSlipPackage(File(dir, "slip.zip")),
            ModelImportTestFixtures.createSymlinkZipPackage(File(dir, "sym.zip")),
            ModelImportTestFixtures.createZipBombUnknownSizePackage(File(dir, "bomb.zip")),
            ModelImportTestFixtures.createBogusOnnxMagicZipPackage(File(dir, "bogus.zip")),
            ModelImportTestFixtures.createCustomOpOnnxZipPackage(File(dir, "custom.zip")),
            ModelImportTestFixtures.createCustomOpFunctionZipPackage(File(dir, "fn.zip")),
            ModelImportTestFixtures.createCustomOpSubgraphZipPackage(File(dir, "sub.zip")),
            ModelImportTestFixtures.createExternalDataZipPackage(File(dir, "ext.zip")),
            ModelImportTestFixtures.createCustomOpTfliteZipPackage(File(dir, "tfl32.zip")),
            ModelImportTestFixtures.createContractMismatchZipPackage(File(dir, "ocr_dict.zip"), "ocr", ContractMismatchKind.WRONG_DICT_SIZE),
        )

        val photo = runBlocking {
            val e = h.seeder.seedPhoto("DCIM/Camera/safe_search.png")
            val vec = h.fakeSemanticProvider.basisVector(2)
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(e to vec),
                queryToVector = mapOf("safe query" to vec),
            )
            h.seeder.commitAndPublish()
            e
        }

        openPluginManager(h)
        untrustedZips.forEach { badZip ->
            importViaSafUi(h, badZip, expectSuccess = false)
        }
        assertImportedStorageCompletelyClean(h)
        assertEquals(h.fakeSemanticProvider.providerId, h.capabilityRegistry.getActiveProviderId("semantic"))

        // Active semantic search continues working seamlessly
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        val semanticSwitchMatcher = isToggleable() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ComposeE2eUtils.waitUntilExists(composeRule, semanticSwitchMatcher).performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("safe query")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 500L, cycles = 3)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).assertIsDisplayed()
    }

    @Test
    fun tier4_05_storageReclamationViaActiveModelDeletionWithRestartHealth() {
        val h1 = createHarness()
        val dir = File(h1.mediaFactory.tempRoot, "t4_05").apply { mkdirs() }
        val semZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "sem.zip"))
        val semId = "imported:semantic:eva02_b16_test"

        openPluginManager(h1)
        importViaSafUi(h1, semZip, expectSuccess = true)
        scrollToClickableTag("switch_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "semantic activated") {
            !h1.requiredPluginViewModel.busyOperation.value &&
                h1.capabilityRegistry.getActiveProviderId("semantic") == semId
        }

        val rec = h1.modelPackageImporter.listImportedModels("semantic").first { it.providerId == semId }
        val ortDir = ortOptCacheDir(h1).apply { mkdirs() }
        val ortCache = File(ortDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider(semId)}visual_100_1.onnx").apply {
            writeText("cache")
        }

        scrollToClickableTag("delete_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除已导入模型？").assertIsDisplayed()
        composeRule.onNodeWithText("确认删除").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "active semantic deleted & fallback complete") {
            !h1.requiredPluginViewModel.busyOperation.value &&
                !h1.capabilityRegistry.hasProvider("semantic", semId) &&
                h1.capabilityRegistry.getActiveProviderId("semantic") == h1.fakeSemanticProvider.providerId
        }

        assertFalse(File(rec.storageDirPath).exists())
        assertFalse(ortCache.exists())
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        assertZeroAutoEnqueue(h1)

        // Restart remains healthy on built-in default
        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2
        assertEquals(h2.fakeSemanticProvider.providerId, h2.capabilityRegistry.getActiveProviderId("semantic"))
        assertTrue(h2.modelPackageImporter.listImportedModels("semantic").isEmpty())
    }

    @Test
    fun tier4_06_dualFlavorReleaseConfidenceFullRetainsNavigationWhileLiteRemainsIsolated() {
        val h = createHarness()
        openPluginManager(h)
        ComposeE2eUtils.waitUntilText(composeRule, "进入换脸").assertIsDisplayed().assertIsEnabled()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").assertIsDisplayed()
        assertNotNull(h.capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic"))
        assertNotNull(h.capabilityRegistry.getActiveProvider<SceneProvider>("scene"))
        assertNotNull(h.capabilityRegistry.getActiveProvider<FaceProvider>("face"))
        assertNotNull(h.capabilityRegistry.getActiveProvider<OcrProvider>("ocr"))

        composeRule.onNodeWithText("进入换脸").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
    }
}
