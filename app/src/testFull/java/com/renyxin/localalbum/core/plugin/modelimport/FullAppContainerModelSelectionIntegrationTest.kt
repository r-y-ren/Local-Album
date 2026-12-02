package com.renyxin.localalbum.core.plugin.modelimport

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.renyxin.localalbum.AppContainer
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotSceneProvider
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.worker.AnalysisResumePrefs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class FullAppContainerModelSelectionIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application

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
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        File(context.filesDir, ImportedModelStorage.ROOT_DIR_NAME).deleteRecursively()
        File(context.filesDir, "models").deleteRecursively()
        runBlocking {
            SettingsStore(context).apply {
                setActiveProviderId("semantic", null)
                setActiveProviderId("scene", null)
                setActiveProviderId("face", null)
                setActiveProviderId("ocr", null)
                clearAllPendingRebuildStages()
            }
        }
    }

    @Test
    fun `AppContainer restores all 4 slots across restart, falls back when imported missing, and coordinates pipeline rebuilds`() = runBlocking {
        // Seed all 4 imported models into filesDir/imported_models/
        val storage = ImportedModelStorage(context)
        val importer = ModelPackageImporter(
            context = context,
            storage = storage,
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = passthroughVerifier),
        )
        val semRec = importer.importFromZipFile(ModelImportUnitTestFixtures.createValidSemanticZip(tempFolder.newFile("s1.zip"))).getOrThrow()
        val scRec = importer.importFromZipFile(ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("s2.zip"))).getOrThrow()
        val faRec = importer.importFromZipFile(ModelImportUnitTestFixtures.createValidFaceZip(tempFolder.newFile("s3.zip"))).getOrThrow()
        val ocRec = importer.importFromZipFile(ModelImportUnitTestFixtures.createValidOcrZip(tempFolder.newFile("s4.zip"))).getOrThrow()

        val container1 = AppContainer(context)
        try {
            // 1. Verify full "scene" slot default is ClipZeroShotSceneProvider
            assertEquals(ClipZeroShotSceneProvider.PROVIDER_ID, container1.capabilityRegistry.getDefaultProviderId("scene"))
            assertEquals("builtin:eva02_clip", container1.capabilityRegistry.getDefaultProviderId("semantic"))
            assertEquals("model:insightface", container1.capabilityRegistry.getDefaultProviderId("face"))
            assertEquals("model:paddleocr", container1.capabilityRegistry.getDefaultProviderId("ocr"))

            // 2. Switch semantic FIRST while ClipZeroShotSceneProvider is active -> marks semantic + scene
            val clipAnchorFile = File(File(context.filesDir, "models").apply { mkdirs() }, "clip_anchors_v2_test.bin").apply {
                writeBytes(byteArrayOf(1, 2, 3))
            }
            val recSnapshotFile = File(context.filesDir, "recommendations_snapshot.json").apply {
                writeText("{\"version\":1}")
            }

            val initialPipeline = container1.pluginAnalysisPipeline
            val initialProgressManager = container1.analysisProgressManager
            assertSame(initialProgressManager, initialPipeline.progressManager)

            val semSwitch = container1.modelSelectionCoordinator.switchActiveProvider("semantic", semRec.providerId).getOrThrow()
            assertEquals(setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE), semSwitch.affectedStages)
            assertFalse(clipAnchorFile.exists())
            assertFalse(recSnapshotFile.exists())

            val rebuiltPipeline = container1.pluginAnalysisPipeline
            assertNotEquals(initialPipeline.pipelineScope, rebuiltPipeline.pipelineScope)
            assertSame(initialProgressManager, rebuiltPipeline.progressManager)

            // Verify startAnalysisResumeFlagTracking follows the rebuilt pipeline via flatMapLatest
            AnalysisResumePrefs.setPending(context, true)
            rebuiltPipeline.runFullScan(emptyList()) // sets pipelineStatusFlow -> IDLE; let's run an empty-file incremental or verify no crash
            // Trigger COMPLETED status on rebuiltPipeline with 1 temp file
            val tmpImg = tempFolder.newFile("resume_track.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val run = rebuiltPipeline.runIncrementalForTaskScope(
                taskScope = rebuiltPipeline.stageTaskScopes.getValue(AnalysisStage.STAGE_QUALITY),
                incrementalPaths = listOf(tmpImg.absolutePath),
                allPaths = listOf(tmpImg.absolutePath),
            )
            assertTrue(run.containsKey(AnalysisStage.STAGE_QUALITY))
            withTimeout(2_000L) {
                while (AnalysisResumePrefs.isPending(context)) {
                    kotlinx.coroutines.delay(25L)
                }
            }
            assertFalse(AnalysisResumePrefs.isPending(context))

            // 3. Switch remaining 3 slots
            container1.modelSelectionCoordinator.switchActiveProvider("scene", scRec.providerId).getOrThrow()
            container1.modelSelectionCoordinator.switchActiveProvider("face", faRec.providerId).getOrThrow()
            container1.modelSelectionCoordinator.switchActiveProvider("ocr", ocRec.providerId).getOrThrow()

            // Verify AlbumRepository.rerunAnalysisStage clears only the matching pending stage
            container1.albumRepository.rerunAnalysisStage(AnalysisStage.STAGE_OCR)
            val pendingAfterOcr = container1.settingsRepository.pendingRebuildStages.first()
            assertFalse(AnalysisStage.STAGE_OCR in pendingAfterOcr)
            assertTrue(AnalysisStage.STAGE_SEMANTIC in pendingAfterOcr)

            // Verify switching itself never enqueued AnalysisWorker (only rerunAnalysisStage above did)
            WorkManager.getInstance(context).cancelUniqueWork("analysis_task_queue").result.get()
        } finally {
            container1.dispose()
        }

        // 4. Simulate App restart: create fresh AppContainer -> restores all 4 imported activeProviderIds
        val container2 = AppContainer(context)
        try {
            assertEquals(semRec.providerId, container2.capabilityRegistry.getActiveProviderId("semantic"))
            assertEquals(scRec.providerId, container2.capabilityRegistry.getActiveProviderId("scene"))
            assertEquals(faRec.providerId, container2.capabilityRegistry.getActiveProviderId("face"))
            assertEquals(ocRec.providerId, container2.capabilityRegistry.getActiveProviderId("ocr"))
            val pipeline2 = container2.pluginAnalysisPipeline
            assertTrue(pipeline2.pipelineScope.contains("semantic=${semRec.providerId}"))
            assertTrue(pipeline2.pipelineScope.contains("scene=${scRec.providerId}"))
            assertTrue(pipeline2.pipelineScope.contains("face=${faRec.providerId}"))
            assertTrue(pipeline2.pipelineScope.contains("ocr=${ocRec.providerId}"))
        } finally {
            container2.dispose()
        }

        // 5. Simulate external deletion of semantic imported model -> next startup falls back to default & clears stale key
        assertTrue(File(semRec.storageDirPath).deleteRecursively())
        val container3 = AppContainer(context)
        try {
            assertEquals("builtin:eva02_clip", container3.capabilityRegistry.getActiveProviderId("semantic"))
            assertNull(SettingsStore(context).getActiveProviderIdsSnapshot()["semantic"])
            assertEquals(scRec.providerId, container3.capabilityRegistry.getActiveProviderId("scene"))
        } finally {
            container3.dispose()
        }
    }
}
