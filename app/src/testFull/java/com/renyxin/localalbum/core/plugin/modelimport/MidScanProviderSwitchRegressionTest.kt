package com.renyxin.localalbum.core.plugin.modelimport

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedClipSemanticProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxRunResult
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxSessionFactory
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxSessionHandle
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxTensorInput
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.data.db.entity.AnalysisTaskEntity
import com.renyxin.localalbum.data.db.entity.CoreScanState
import com.renyxin.localalbum.data.db.entity.EnhancementOutboxEntity
import com.renyxin.localalbum.data.db.entity.EnhancementState
import com.renyxin.localalbum.data.db.entity.IndexAvailability
import com.renyxin.localalbum.data.db.entity.LibraryPipelineStage
import com.renyxin.localalbum.data.db.entity.ScanRunEntity
import com.renyxin.localalbum.data.repo.SemanticSearchState
import com.renyxin.localalbum.data.worker.AnalysisWorker
import com.renyxin.localalbum.data.worker.EnhancementHandoffWorker
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import java.io.File
import androidx.work.ListenableWorker as WorkResult

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class MidScanProviderSwitchRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var harness: FullSimulatedUserAppHarness? = null

    private fun createHarness(): FullSimulatedUserAppHarness =
        FullSimulatedUserAppHarness().also { harness = it }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    private fun buildTest512ImportedSemanticProvider(
        h: FullSimulatedUserAppHarness,
        providerId: String,
        imageVectorsByPath: Map<String, FloatArray>,
        textVector: FloatArray,
    ): ImportedClipSemanticProvider {
        val rec = h.modelPackageImporter.listImportedModels("semantic")
            .first { it.providerId == providerId }
        val visualFactory = object : ImportedOnnxSessionFactory {
            override fun createSession(
                cacheKey: String,
                modelFile: File,
                disableXnnpack: Boolean,
                intraOpThreads: Int,
            ): ImportedOnnxSessionHandle = object : ImportedOnnxSessionHandle {
                override val inputNames: Set<String> = if (modelFile.name.contains("visual")) {
                    setOf("image")
                } else {
                    setOf("text")
                }

                override fun inputDataType(inputName: String): TensorDataType =
                    if (inputName == "text") TensorDataType.INT64 else TensorDataType.FLOAT32

                override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                    val outVec = if ("text" in inputs) {
                        textVector
                    } else {
                        // Visual batch input
                        imageVectorsByPath.values.firstOrNull() ?: textVector
                    }
                    return object : ImportedOnnxRunResult {
                        override val outputs: Map<String, Any> = mapOf("output" to arrayOf(outVec))
                        override val firstOutputValue: Any = arrayOf(outVec)
                        override fun close() = Unit
                    }
                }

                override fun close() = Unit
            }
        }
        return ImportedClipSemanticProvider(rec, visualFactory) { _, size ->
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        }
    }

    private suspend fun runAnalysisWorkerPass(h: FullSimulatedUserAppHarness): WorkResult.Result {
        val worker = TestListenableWorkerBuilder<AnalysisWorker>(h.context).build()
        return worker.executeForDependencies(
            database = h.database,
            pipelineProvider = { h.currentPluginAnalysisPipeline() },
            isCoreScanActive = { h.albumRepository.isCoreScanActive() },
            libraryPipelineCoordinator = h.libraryPipelineCoordinator,
            settingsStore = h.settingsStore,
        )
    }

    @Test
    fun midIncrementalAnalysis_prefixedStrandedOcrAndUnaffectedOcr_switchUnblocksAndManualRerunClearsSpaceMismatch() = runBlocking {
        val h = createHarness()
        h.registerClipZeroShotSceneProvider(asDefault = true)

        val beachPhoto = h.seeder.seedPhoto("DCIM/Camera/photo_001.png", color = Color.rgb(240, 180, 90))
        val deskPhoto = h.seeder.seedPhoto("DCIM/Camera/photo_002.png", color = Color.rgb(80, 80, 90))
        val oldVecBeach = h.fakeSemanticProvider.basisVector(1)
        val oldVecDesk = h.fakeSemanticProvider.basisVector(2)
        h.seedDeterministicSemanticCorpus(
            mediaToVector = mapOf(beachPhoto to oldVecBeach, deskPhoto to oldVecDesk),
            queryToVector = mapOf("ocean" to oldVecBeach),
        )
        h.seeder.commitAndPublish(generation = 2L)

        // Seed active INCREMENTAL_ANALYSIS run with:
        // 1) a pre-fix stranded core:ocr@4 task containing semantic=builtin:eva02_clip
        // 2) a post-fix unaffected core:ocr@4 task (per-stage scope without semantic=)
        // 3) an affected core:semantic@3 task under old provider
        val scanId = "scan-inc-1"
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

        val preSwitchPipeline = h.currentPluginAnalysisPipeline()
        val postFixOcrScope = preSwitchPipeline.stageTaskScopes.getValue(AnalysisStage.STAGE_OCR)
        val oldSemanticScope = preSwitchPipeline.stageTaskScopes.getValue(AnalysisStage.STAGE_SEMANTIC)
        val preFixStrandedOcrScope = PluginAnalysisPipeline.buildStageTaskScope(
            pipelineScope = preSwitchPipeline.pipelineScope, // embeds semantic=...
            stageId = AnalysisStage.STAGE_OCR,
            modelVersion = 4,
        )

        h.database.analysisTaskDao().enqueueAllForScan(
            listOf(
                AnalysisTaskEntity(
                    filePath = beachPhoto.filePath,
                    sourceVersion = "${beachPhoto.modifiedAtMs}:${beachPhoto.fileSize}",
                    pipelineScope = preFixStrandedOcrScope,
                    scanId = scanId,
                    createdAt = now,
                    updatedAt = now,
                ),
                AnalysisTaskEntity(
                    filePath = deskPhoto.filePath,
                    sourceVersion = "${deskPhoto.modifiedAtMs}:${deskPhoto.fileSize}",
                    pipelineScope = postFixOcrScope,
                    scanId = scanId,
                    createdAt = now,
                    updatedAt = now,
                ),
                AnalysisTaskEntity(
                    filePath = beachPhoto.filePath,
                    sourceVersion = "${beachPhoto.modifiedAtMs}:${beachPhoto.fileSize}",
                    pipelineScope = oldSemanticScope,
                    scanId = scanId,
                    createdAt = now,
                    updatedAt = now,
                ),
            ),
            scanId = scanId,
        )

        // Import & activate new semantic model mid-INCREMENTAL_ANALYSIS
        val semZip = ModelImportTestFixtures.createValidSemanticZip(tempFolder.newFile("eva02_b16.zip"))
        val importedRec = h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()
        val switchOutcome = h.modelSelectionCoordinator
            .switchActiveProvider("semantic", importedRec.providerId)
            .getOrThrow()

        assertTrue(switchOutcome.changed)
        assertEquals(
            setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE),
            switchOutcome.affectedStages,
        )
        assertEquals(
            setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE),
            h.settingsStore.pendingRebuildStages.first(),
        )

        // R3: zero user rebuild tasks auto-enqueued
        assertEquals(0, h.database.analysisTaskDao().countActiveUserTasks())

        // Pre-fix stranded OCR and old semantic tasks were superseded; post-fix unaffected OCR survived!
        assertEquals(1, h.database.analysisTaskDao().countActiveForScan(scanId))
        assertEquals(1, h.database.analysisTaskDao().countActive(postFixOcrScope))
        assertEquals(0, h.database.analysisTaskDao().countActive(preFixStrandedOcrScope))
        assertEquals(0, h.database.analysisTaskDao().countActive(oldSemanticScope))
        assertTrue(
            "Unaffected scan OCR work should re-wake AnalysisWorker after quiesce",
            h.workManagerHelper.hasEnqueuedUniqueWork(h.context, "analysis_task_queue"),
        )

        // Bind deterministic 512-D session so both search and SemanticStage use aligned 512-D embeddings
        val vec512Beach = FloatArray(512) { idx -> if (idx == 7) 1f else 0f }
        val deterministicImported = buildTest512ImportedSemanticProvider(
            h = h,
            providerId = importedRec.providerId,
            imageVectorsByPath = mapOf(beachPhoto.filePath to vec512Beach, deskPhoto.filePath to vec512Beach),
            textVector = vec512Beach,
        )
        h.capabilityRegistry.registerProvider(
            slotId = "semantic",
            providerId = importedRec.providerId,
            provider = deterministicImported,
            isDefault = false,
            providerType = ProviderType.IMPORTED,
        )
        h.capabilityRegistry.activateProvider("semantic", importedRec.providerId)

        // Verify SPACE_MISMATCH right after switching (before manual rerun executes)
        h.albumRepository.semanticSearch("ocean")
        assertEquals(SemanticSearchState.SPACE_MISMATCH, h.albumRepository.semanticSearchState.value)

        // Run AnalysisWorker pass to finish the remaining unaffected post-fix OCR task -> pipeline settles out of INCREMENTAL_ANALYSIS
        assertEquals(WorkResult.Result.success(), runAnalysisWorkerPass(h))
        assertEquals(0, h.database.analysisTaskDao().countActiveForScan(scanId))
        val settledPipeline = h.database.libraryPipelineDao().get()!!
        assertEquals(LibraryPipelineStage.READY.name, settledPipeline.stage)
        assertNull(settledPipeline.activeRunId)
        assertEquals(
            EnhancementState.COMPLETED.name,
            h.database.scanRunDao().getById(scanId)?.enhancementState,
        )

        // Manual user rebuild: requestStageRerun("core:semantic") -> 2 user tasks -> execute AnalysisWorker
        val newSemanticScope = h.currentPluginAnalysisPipeline().stageTaskScopes.getValue(AnalysisStage.STAGE_SEMANTIC)
        h.hybridIndexer.requestStageRerun(AnalysisStage.STAGE_SEMANTIC)
        assertEquals(2, h.database.analysisTaskDao().countActiveUserTasks())
        assertEquals(2, h.database.analysisTaskDao().countActive(newSemanticScope))
        assertFalse(AnalysisStage.STAGE_SEMANTIC in h.settingsStore.pendingRebuildStages.first())

        assertEquals(WorkResult.Result.success(), runAnalysisWorkerPass(h))
        assertEquals(0, h.database.analysisTaskDao().countActiveUserTasks())

        // Verify 512-D embeddings committed and SPACE_MISMATCH transitioned to SUCCESS
        val spaceId = SemanticVectorSpace.from(deterministicImported).spaceId
        assertEquals(2, h.database.embeddingDao().getCountInSpace(spaceId))
        val activeMeta = h.database.semanticDao().getActiveIndexMeta()
        assertNotNull(activeMeta)
        assertEquals(spaceId, activeMeta?.spaceId)
        assertEquals(512, activeMeta?.dimension)

        h.albumRepository.semanticSearch("ocean")
        assertEquals(SemanticSearchState.SUCCESS, h.albumRepository.semanticSearchState.value)
        assertTrue(h.albumRepository.semanticSearchResults.value.isNotEmpty())
    }

    @Test
    fun midInitialAndRebuildAnalysis_andDeleteFallback_settlePipelineImmediatelyWithoutAutoEnqueue() = runBlocking {
        val h = createHarness()
        val photo = h.seeder.seedPhoto("DCIM/Camera/initial_mid.png")
        h.seeder.commitAndPublish(generation = 1L)

        val semZip = ModelImportTestFixtures.createValidSemanticZip(tempFolder.newFile("eva_init.zip"))
        val importedRec = h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()

        // Variant 1: INITIAL_ANALYSIS with only core:semantic pending -> switch settles immediately
        val initScanId = "scan-init-1"
        val now = System.currentTimeMillis()
        h.database.scanRunDao().insert(
            ScanRunEntity(
                scanId = initScanId,
                generation = 2L,
                scanType = ScanRunEntity.TYPE_FULL,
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
            stage = LibraryPipelineStage.INITIAL_ANALYSIS,
            activeRunId = initScanId,
            candidateGeneration = 2L,
            publishedGeneration = 2L,
        )
        val initSemScope = h.currentPluginAnalysisPipeline().stageTaskScopes.getValue(AnalysisStage.STAGE_SEMANTIC)
        h.database.analysisTaskDao().enqueueAllForScan(
            listOf(
                AnalysisTaskEntity(
                    filePath = photo.filePath,
                    sourceVersion = "${photo.modifiedAtMs}:${photo.fileSize}",
                    pipelineScope = initSemScope,
                    scanId = initScanId,
                    createdAt = now,
                    updatedAt = now,
                ),
            ),
            scanId = initScanId,
        )

        h.modelSelectionCoordinator.switchActiveProvider("semantic", importedRec.providerId).getOrThrow()
        assertEquals(0, h.database.analysisTaskDao().countActiveForScan(initScanId))
        assertEquals(0, h.database.analysisTaskDao().countActiveUserTasks())
        assertEquals(LibraryPipelineStage.READY.name, h.database.libraryPipelineDao().get()?.stage)
        assertNull(h.database.libraryPipelineDao().get()?.activeRunId)
        assertEquals(EnhancementState.COMPLETED.name, h.database.scanRunDao().getById(initScanId)?.enhancementState)

        // Variant 2: REBUILD_ANALYSIS with active imported semantic model -> deleteImportedModelAndFallback settles immediately
        val rebuildScanId = "scan-rebuild-1"
        h.database.scanRunDao().insert(
            ScanRunEntity(
                scanId = rebuildScanId,
                generation = 3L,
                scanType = ScanRunEntity.TYPE_RECONCILIATION,
                status = ScanRunEntity.STATUS_COMPLETED,
                mediaStoreCompleted = true,
                fileSystemCompleted = true,
                indexAvailability = IndexAvailability.PUBLISHED.name,
                coreScanState = CoreScanState.COMPLETED.name,
                enhancementState = EnhancementState.QUEUED.name,
                startedAt = now + 10L,
                completedAt = now + 10L,
                coreCompletedAt = now + 10L,
            ),
        )
        h.seeder.setPipelineState(
            stage = LibraryPipelineStage.REBUILD_ANALYSIS,
            activeRunId = rebuildScanId,
            candidateGeneration = 3L,
            publishedGeneration = 3L,
            rebuildRequired = true,
        )
        val rebuildSemScope = h.currentPluginAnalysisPipeline().stageTaskScopes.getValue(AnalysisStage.STAGE_SEMANTIC)
        h.database.analysisTaskDao().enqueueAllForScan(
            listOf(
                AnalysisTaskEntity(
                    filePath = photo.filePath,
                    sourceVersion = "${photo.modifiedAtMs}:${photo.fileSize}",
                    pipelineScope = rebuildSemScope,
                    scanId = rebuildScanId,
                    createdAt = now + 10L,
                    updatedAt = now + 10L,
                ),
            ),
            scanId = rebuildScanId,
        )

        val delOutcome = h.modelSelectionCoordinator
            .deleteImportedModelAndFallback("semantic", importedRec.providerId)
            .getOrThrow()
        assertTrue(delOutcome.fellBackToDefault)
        assertEquals(0, h.database.analysisTaskDao().countActiveForScan(rebuildScanId))
        assertEquals(0, h.database.analysisTaskDao().countActiveUserTasks())
        val afterDelete = h.database.libraryPipelineDao().get()!!
        assertEquals(LibraryPipelineStage.NEEDS_REBUILD.name, afterDelete.stage)
        assertNull(afterDelete.activeRunId)
        assertEquals(EnhancementState.COMPLETED.name, h.database.scanRunDao().getById(rebuildScanId)?.enhancementState)

        // User manual rerun works immediately afterwards
        h.hybridIndexer.requestStageRerun(AnalysisStage.STAGE_SEMANTIC)
        assertEquals(1, h.database.analysisTaskDao().countActiveUserTasks())
        assertEquals(WorkResult.Result.success(), runAnalysisWorkerPass(h))
        assertEquals(0, h.database.analysisTaskDao().countActiveUserTasks())
    }

    @Test
    fun needsRebuild_baselineSwitchPreservesRebuildRequiredAndUserRerunExecutes() = runBlocking {
        val h = createHarness()
        h.seeder.seedPhoto("DCIM/Camera/needs_rebuild.png")
        h.seeder.commitAndPublish(generation = 1L)
        h.seeder.setPipelineState(
            stage = LibraryPipelineStage.NEEDS_REBUILD,
            activeRunId = null,
            candidateGeneration = 0L,
            publishedGeneration = 1L,
            rebuildRequired = true,
            rebuildRequested = false,
        )

        val semZip = ModelImportTestFixtures.createValidSemanticZip(tempFolder.newFile("eva_nr.zip"))
        val importedRec = h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()
        h.modelSelectionCoordinator.switchActiveProvider("semantic", importedRec.providerId).getOrThrow()

        val vec512 = FloatArray(512) { idx -> if (idx == 0) 1f else 0f }
        val testProvider = buildTest512ImportedSemanticProvider(
            h = h,
            providerId = importedRec.providerId,
            imageVectorsByPath = emptyMap(),
            textVector = vec512,
        )
        h.capabilityRegistry.registerProvider(
            slotId = "semantic",
            providerId = importedRec.providerId,
            provider = testProvider,
            isDefault = false,
            providerType = ProviderType.IMPORTED,
        )
        h.capabilityRegistry.activateProvider("semantic", importedRec.providerId)

        val pipelineRow = h.database.libraryPipelineDao().get()!!
        assertEquals(LibraryPipelineStage.NEEDS_REBUILD.name, pipelineRow.stage)
        assertTrue(pipelineRow.rebuildRequired)
        assertEquals(0, h.database.analysisTaskDao().countActiveUserTasks())

        h.hybridIndexer.requestStageRerun(AnalysisStage.STAGE_SEMANTIC)
        assertEquals(1, h.database.analysisTaskDao().countActiveUserTasks())
        assertEquals(WorkResult.Result.success(), runAnalysisWorkerPass(h))
        assertEquals(0, h.database.analysisTaskDao().countActiveUserTasks())
    }

    @Test
    fun midIncrementalAnalysis_pendingEnhancementOutbox_expandsOnlyUnaffectedStagesAndSettles() = runBlocking {
        val h = createHarness()
        h.registerClipZeroShotSceneProvider(asDefault = true)
        val photo = h.seeder.seedPhoto("DCIM/Camera/outbox_mid.png")
        h.seeder.commitAndPublish(generation = 2L)

        val scanId = "scan-outbox-mid"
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

        val preSwitchScope = h.currentPluginAnalysisPipeline().pipelineScope
        h.database.enhancementOutboxDao().enqueueAll(
            listOf(
                EnhancementOutboxEntity(
                    scanId = scanId,
                    profileId = "full",
                    filePath = photo.filePath,
                    sourceVersion = "${photo.modifiedAtMs}:${photo.fileSize}",
                    mediaType = MediaType.IMAGE.name,
                    pipelineScope = preSwitchScope,
                    enqueueAnalysis = true,
                    enqueueThumbnail = false,
                    parentPath = photo.parentPath,
                    createdAt = now,
                    updatedAt = now,
                ),
            ),
        )

        val semZip = ModelImportTestFixtures.createValidSemanticZip(tempFolder.newFile("eva_outbox.zip"))
        val importedRec = h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()
        h.modelSelectionCoordinator.switchActiveProvider("semantic", importedRec.providerId).getOrThrow()

        // R3: zero user tasks created, handoff worker woken to expand remaining outbox
        assertEquals(0, h.database.analysisTaskDao().countActiveUserTasks())
        assertTrue(
            h.workManagerHelper.hasEnqueuedUniqueWork(h.context, "enhancement_handoff_queue"),
        )

        // Run real EnhancementHandoffWorker.seedClaimedEntries + startOrFinishAnalysis
        val claimed = h.database.enhancementOutboxDao().claimBatchForScan(
            scanId = scanId,
            now = now + 10L,
            limit = 10,
            leaseToken = "test-handoff-lease",
            leaseDurationMs = 60_000L,
        )
        assertEquals(1, claimed.size)
        val seedOutcome = EnhancementHandoffWorker.seedClaimedEntries(
            database = h.database,
            pipeline = h.currentPluginAnalysisPipeline(),
            entries = claimed,
            leaseToken = "test-handoff-lease",
            now = now + 10L,
            includeThumbnails = false,
        )
        assertTrue(seedOutcome.analysis)
        assertEquals(0, h.database.enhancementOutboxDao().countActiveForScan(scanId))

        // Only unaffected stages (face, quality, ocr) were seeded; switched semantic and semantic-dependent scene were NOT
        val seededScopes = h.database.openHelper.writableDatabase.query(
            "SELECT pipelineScope FROM analysis_tasks WHERE scanId = ?",
            arrayOf(scanId),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
        val rebuiltScopes = h.currentPluginAnalysisPipeline().stageTaskScopes
        assertEquals(
            setOf(
                rebuiltScopes.getValue(AnalysisStage.STAGE_FACE),
                rebuiltScopes.getValue(AnalysisStage.STAGE_QUALITY),
                rebuiltScopes.getValue(AnalysisStage.STAGE_OCR),
            ),
            seededScopes.toSet(),
        )

        h.libraryPipelineCoordinator.startOrFinishAnalysis(scanId)
        // Execute the 3 unaffected stages via AnalysisWorker passes
        repeat(3) {
            assertEquals(WorkResult.Result.success(), runAnalysisWorkerPass(h))
        }
        assertEquals(0, h.database.analysisTaskDao().countActiveForScan(scanId))
        assertEquals(LibraryPipelineStage.READY.name, h.database.libraryPipelineDao().get()?.stage)
        assertNull(h.database.libraryPipelineDao().get()?.activeRunId)
    }

    @Test
    fun analysisWorker_standaloneRecovery_supersedesPreFixStrandedTasksAndUnblocksWaitingUserRerun() = runBlocking {
        val h = createHarness()
        val photo = h.seeder.seedPhoto("DCIM/Camera/upgrade_recovery.png")
        h.seeder.commitAndPublish(generation = 2L)

        // First import & switch while idle so pipeline already holds imported semantic
        val semZip = ModelImportTestFixtures.createValidSemanticZip(tempFolder.newFile("eva_upgrade.zip"))
        val importedRec = h.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()
        val preSwitchPipelineScope = h.currentPluginAnalysisPipeline().pipelineScope
        h.modelSelectionCoordinator.switchActiveProvider("semantic", importedRec.providerId).getOrThrow()

        val vec512 = FloatArray(512) { idx -> if (idx == 0) 1f else 0f }
        val testProvider = buildTest512ImportedSemanticProvider(
            h = h,
            providerId = importedRec.providerId,
            imageVectorsByPath = emptyMap(),
            textVector = vec512,
        )
        h.capabilityRegistry.registerProvider(
            slotId = "semantic",
            providerId = importedRec.providerId,
            provider = testProvider,
            isDefault = false,
            providerType = ProviderType.IMPORTED,
        )
        h.capabilityRegistry.activateProvider("semantic", importedRec.providerId)

        // Simulate pre-fix stranded INCREMENTAL_ANALYSIS state + already-queued user core:semantic rerun
        val scanId = "scan-stranded-upgrade"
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
        val strandedOcrScope = PluginAnalysisPipeline.buildStageTaskScope(
            pipelineScope = preSwitchPipelineScope,
            stageId = AnalysisStage.STAGE_OCR,
            modelVersion = 4,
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
        h.hybridIndexer.requestStageRerun(AnalysisStage.STAGE_SEMANTIC)
        assertEquals(1, h.database.analysisTaskDao().countActiveUserTasks())

        // Run AnalysisWorker directly WITHOUT reconcileActiveAnalysisScopes():
        // Pass 1 supersedes stranded scan task -> settles INCREMENTAL_ANALYSIS -> READY and wakes waiting user tasks
        assertEquals(WorkResult.Result.success(), runAnalysisWorkerPass(h))
        assertEquals(0, h.database.analysisTaskDao().countActiveForScan(scanId))
        assertEquals(LibraryPipelineStage.READY.name, h.database.libraryPipelineDao().get()?.stage)
        assertEquals(EnhancementState.COMPLETED.name, h.database.scanRunDao().getById(scanId)?.enhancementState)
        assertEquals(1, h.database.analysisTaskDao().countActiveUserTasks())

        // Pass 2 runs in READY and executes the waiting user core:semantic task
        assertEquals(WorkResult.Result.success(), runAnalysisWorkerPass(h))
        assertEquals(0, h.database.analysisTaskDao().countActiveUserTasks())
    }
}
