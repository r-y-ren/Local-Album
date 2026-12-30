package com.renyxin.localalbum.data.worker

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Operation
import androidx.work.WorkInfo
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.AnalysisTaskEntity
import com.renyxin.localalbum.data.db.entity.LibraryPipelineEntity
import com.renyxin.localalbum.data.db.entity.LibraryPipelineStage
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailLaneWakeEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailTaskEntity
import com.renyxin.localalbum.data.repo.ThumbnailWakeDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M24WorkersAndCoordinatorFixesTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .build()
    }

    @After
    fun tearDown() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        AnalysisResumePrefs.setPcOnlyAiMode(context, false)
        AnalysisResumePrefs.setUserPaused(context, false)
        CoreScanPausePrefs.setRequested(context, false)
        db.close()
    }

    @Test
    fun preparePipelineRunScopeForMediaTypes_seedsImageAndVideoWithoutSupersedingImage() = runTest {
        val now = 1_700_000_000_000L
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = "/DCIM/photo1.jpg",
                    fileName = "photo1.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = now,
                    modifiedAtMs = now,
                    parentPath = "/DCIM",
                    fileSize = 1000L,
                ),
                MediaEntity(
                    filePath = "/DCIM/clip1.mp4",
                    fileName = "clip1.mp4",
                    mediaType = MediaType.VIDEO,
                    capturedAtMs = now + 1000L,
                    modifiedAtMs = now + 1000L,
                    parentPath = "/DCIM",
                    fileSize = 5000L,
                ),
                MediaEntity(
                    filePath = "/DCIM/trashed.mp4",
                    fileName = "trashed.mp4",
                    mediaType = MediaType.VIDEO,
                    capturedAtMs = now + 2000L,
                    modifiedAtMs = now + 2000L,
                    parentPath = "/DCIM",
                    fileSize = 4000L,
                    isTrashed = true,
                ),
            ),
        )

        val scope = "pipeline:v1|stage-task:v1=core:semantic@3"
        val res = db.analysisTaskDao().preparePipelineRunScopeForMediaTypes(
            scope = scope,
            scanId = "scan-1",
            mediaTypes = listOf(MediaType.IMAGE.name, MediaType.VIDEO.name),
            priority = 0,
            now = now,
        )
        assertEquals(2, res.inserted)
        assertEquals(0, res.superseded)
        assertEquals(2, db.analysisTaskDao().countActive(scope))

        // Re-running preparePipelineRunScopeForMediaTypes for the SAME scanId must be idempotent
        val second = db.analysisTaskDao().preparePipelineRunScopeForMediaTypes(
            scope = scope,
            scanId = "scan-1",
            mediaTypes = listOf(MediaType.IMAGE.name, MediaType.VIDEO.name),
            priority = 0,
            now = now + 500L,
        )
        assertEquals(0, second.superseded)
        assertEquals(0, second.inserted)
        assertEquals(2, db.analysisTaskDao().countActive(scope))
    }

    @Test
    fun analysisWorker_shouldReplaceForConstraintRefresh_neverInterruptsRunningWorker() {
        assertFalse(
            "Must NOT replace while a worker is RUNNING",
            AnalysisWorker.shouldReplaceForConstraintRefresh(listOf(WorkInfo.State.RUNNING)),
        )
        assertFalse(
            "Must NOT replace when a worker is RUNNING even if another is ENQUEUED",
            AnalysisWorker.shouldReplaceForConstraintRefresh(listOf(WorkInfo.State.RUNNING, WorkInfo.State.ENQUEUED)),
        )
        assertTrue(
            "Should replace when work is ENQUEUED and none RUNNING",
            AnalysisWorker.shouldReplaceForConstraintRefresh(listOf(WorkInfo.State.ENQUEUED)),
        )
        assertTrue(
            "Should replace when work is BLOCKED and none RUNNING",
            AnalysisWorker.shouldReplaceForConstraintRefresh(listOf(WorkInfo.State.BLOCKED)),
        )
        assertFalse(
            "Should NOT replace when queue is idle/finished",
            AnalysisWorker.shouldReplaceForConstraintRefresh(listOf(WorkInfo.State.SUCCEEDED)),
        )
        assertFalse(
            "Should NOT replace when queue is empty",
            AnalysisWorker.shouldReplaceForConstraintRefresh(emptyList()),
        )
    }

    @Test
    fun videoAnalysisStages_matchesSemanticSceneFaceParity() {
        assertEquals(
            setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE, AnalysisStage.STAGE_FACE),
            EnhancementHandoffWorker.VIDEO_ANALYSIS_STAGE_IDS,
        )
    }

    @Test
    fun thumbnailWakeDispatcher_duplicateKickWhileEnqueued_doesNotBlockNextBatchFor60Seconds() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scanId = "scan-thumb-race"
        var clock = 1_000_000L
        db.libraryPipelineDao().ensureInitialized(
            hasCanonicalMedia = false,
            hasPublishedSnapshot = false,
            publishedGeneration = 0L,
            now = clock,
        )
        assertTrue(
            db.libraryPipelineDao().transition(
                from = setOf(LibraryPipelineStage.UNINITIALIZED),
                to = LibraryPipelineStage.INITIAL_THUMBNAILS,
                activeRunId = scanId,
                candidateGeneration = 1L,
                now = clock,
            ),
        )
        db.thumbnailTaskDao().enqueueAll(
            listOf(
                ThumbnailTaskEntity(
                    filePath = "/DCIM/a.jpg",
                    sourceVersion = "sv1|m=1|s=10|f=-",
                    mediaType = MediaType.IMAGE.name,
                    scanId = scanId,
                    createdAt = clock,
                    updatedAt = clock,
                ),
                ThumbnailTaskEntity(
                    filePath = "/DCIM/b.jpg",
                    sourceVersion = "sv1|m=2|s=20|f=-",
                    mediaType = MediaType.IMAGE.name,
                    scanId = scanId,
                    createdAt = clock,
                    updatedAt = clock,
                ),
            ),
        )

        val dispatches = mutableListOf<Triple<Long, Long, String>>()
        val immediateOp = object : Operation {
            override fun getState(): LiveData<Operation.State> = MutableLiveData(Operation.SUCCESS)
            override fun getResult(): ListenableFuture<Operation.State.SUCCESS> =
                Futures.immediateFuture(Operation.SUCCESS)
        }
        val dispatcher = ThumbnailWakeDispatcher(
            context = context,
            taskDao = db.thumbnailTaskDao(),
            scope = backgroundScope,
            processEpoch = "test-epoch",
            now = { clock },
            enqueue = { _, revision, token ->
                dispatches += Triple(clock, revision, token)
                immediateOp
            },
        )

        dispatcher.kick(ThumbnailLaneWakeEntity.AUTOMATIC_LANE_ID)
        runCurrent()
        assertEquals("Initial batch should dispatch immediately", 1, dispatches.size)

        // Duplicate kick while lane is ENQUEUED (60s dispatch lease active) — reproduces real-device stall
        clock += 5L
        advanceTimeBy(5L)
        dispatcher.kick(ThumbnailLaneWakeEntity.AUTOMATIC_LANE_ID)
        runCurrent()

        // Worker starts & finishes Batch 1 in 16s (44s BEFORE the 60s dispatch lease expires)
        clock += 16_000L
        advanceTimeBy(16_000L)
        val (_, rev1, tok1) = dispatches.first()
        val runToken = "test-epoch:run-1"
        assertEquals(
            1,
            db.thumbnailTaskDao().startRun(
                laneId = ThumbnailLaneWakeEntity.AUTOMATIC_LANE_ID,
                dispatchRevision = rev1,
                dispatchToken = tok1,
                runToken = runToken,
                runLeaseUntil = clock + 60_000L,
                now = clock,
            ),
        )
        val finalized = db.thumbnailTaskDao().finalizeRun(
            laneId = ThumbnailLaneWakeEntity.AUTOMATIC_LANE_ID,
            runToken = runToken,
            now = clock,
        )
        assertEquals(ThumbnailLaneWakeEntity.STATE_PENDING, finalized?.deliveryState)

        dispatcher.kick(ThumbnailLaneWakeEntity.AUTOMATIC_LANE_ID)
        clock += 100L
        advanceTimeBy(100L)
        runCurrent()

        assertEquals(
            "Batch 2 must dispatch immediately after Batch 1 finalizes instead of sleeping for the 60s lease",
            2,
            dispatches.size,
        )
    }

    @Test
    fun thumbnailWakeDispatcher_droppedEnqueuedJob_stillRecoversAfterDispatchLeaseExpires() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scanId = "scan-thumb-drop"
        var clock = 2_000_000L
        db.libraryPipelineDao().ensureInitialized(
            hasCanonicalMedia = false,
            hasPublishedSnapshot = false,
            publishedGeneration = 0L,
            now = clock,
        )
        assertTrue(
            db.libraryPipelineDao().transition(
                from = setOf(LibraryPipelineStage.UNINITIALIZED),
                to = LibraryPipelineStage.INITIAL_THUMBNAILS,
                activeRunId = scanId,
                candidateGeneration = 1L,
                now = clock,
            ),
        )
        db.thumbnailTaskDao().enqueueAll(
            listOf(
                ThumbnailTaskEntity(
                    filePath = "/DCIM/c.jpg",
                    sourceVersion = "sv1|m=3|s=30|f=-",
                    mediaType = MediaType.IMAGE.name,
                    scanId = scanId,
                    createdAt = clock,
                    updatedAt = clock,
                ),
            ),
        )

        val dispatches = mutableListOf<Long>()
        val immediateOp = object : Operation {
            override fun getState(): LiveData<Operation.State> = MutableLiveData(Operation.SUCCESS)
            override fun getResult(): ListenableFuture<Operation.State.SUCCESS> =
                Futures.immediateFuture(Operation.SUCCESS)
        }
        val dispatcher = ThumbnailWakeDispatcher(
            context = context,
            taskDao = db.thumbnailTaskDao(),
            scope = backgroundScope,
            processEpoch = "test-epoch",
            now = { clock },
            enqueue = { _, _, _ ->
                dispatches += clock
                immediateOp
            },
        )

        dispatcher.kick(ThumbnailLaneWakeEntity.AUTOMATIC_LANE_ID)
        runCurrent()
        assertEquals(1, dispatches.size)

        // Simulate replay/kick observing a dropped ENQUEUED job before lease expiry
        clock += 1_000L
        advanceTimeBy(1_000L)
        dispatcher.replay()
        runCurrent()
        assertEquals("Must preserve live ENQUEUED token before lease expiry", 1, dispatches.size)

        // Advance past the 60s dispatch lease without any worker starting
        clock += 60_000L
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals("Expired ENQUEUED dispatch must recover automatically after lease expiry", 2, dispatches.size)
    }

    @Test
    fun analysisTaskDao_supersedeUnclaimableForScan_onlySupersedesUnclaimablePendingTasksForScan() = runTest {
        val now = 3_000_000L
        val claimableOcr = "pipeline:v1|core:ocr@4|ocr=model:paddleocr|plan=enhancement|policy=full@1|stage-task:v1=core:ocr@4"
        val staleSem = "pipeline:v1|core:semantic@3|plan=enhancement|policy=full@1|semantic=old|stage-task:v1=core:semantic@3"
        val staleOcr = "pipeline:v1|core:ocr@4|ocr=model:paddleocr|plan=enhancement|policy=full@1|semantic=old|stage-task:v1=core:ocr@4"

        db.analysisTaskDao().enqueueAll(
            listOf(
                AnalysisTaskEntity(
                    filePath = "/DCIM/claimable_pending.jpg",
                    sourceVersion = "sv1",
                    pipelineScope = claimableOcr,
                    scanId = "scan-1",
                    createdAt = now,
                    updatedAt = now,
                ),
                AnalysisTaskEntity(
                    filePath = "/DCIM/stale_pending.jpg",
                    sourceVersion = "sv1",
                    pipelineScope = staleOcr,
                    scanId = "scan-1",
                    createdAt = now,
                    updatedAt = now,
                ),
                AnalysisTaskEntity(
                    filePath = "/DCIM/stale_backoff.jpg",
                    sourceVersion = "sv1",
                    pipelineScope = staleSem,
                    nextRetryAt = now + 60_000L,
                    scanId = "scan-1",
                    createdAt = now,
                    updatedAt = now,
                ),
                AnalysisTaskEntity(
                    filePath = "/DCIM/stale_running.jpg",
                    sourceVersion = "sv1",
                    pipelineScope = staleSem,
                    status = AnalysisTaskEntity.STATUS_RUNNING,
                    leaseToken = "live-lease",
                    leaseUntil = now + 60_000L,
                    scanId = "scan-1",
                    createdAt = now,
                    updatedAt = now,
                ),
                AnalysisTaskEntity(
                    filePath = "/DCIM/stale_failed.jpg",
                    sourceVersion = "sv1",
                    pipelineScope = staleSem,
                    status = AnalysisTaskEntity.STATUS_FAILED,
                    lastError = "boom",
                    scanId = "scan-1",
                    createdAt = now,
                    updatedAt = now,
                ),
                AnalysisTaskEntity(
                    filePath = "/DCIM/other_scan.jpg",
                    sourceVersion = "sv1",
                    pipelineScope = staleSem,
                    scanId = "scan-2",
                    createdAt = now,
                    updatedAt = now,
                ),
                AnalysisTaskEntity(
                    filePath = "/DCIM/user_task.jpg",
                    sourceVersion = "sv1",
                    pipelineScope = staleSem,
                    priority = AnalysisTaskEntity.PRIORITY_USER,
                    scanId = null,
                    createdAt = now,
                    updatedAt = now,
                ),
            ),
        )

        val superseded = db.analysisTaskDao().supersedeUnclaimableForScan(
            scanId = "scan-1",
            claimableScopes = listOf(claimableOcr),
            reason = "retired_scan_scope",
            now = now + 10L,
        )
        assertEquals(2, superseded)

        // Claimable PENDING + RUNNING in scan-1 remain active (=2); unclaimable PENDING became SUPERSEDED
        assertEquals(2, db.analysisTaskDao().countActiveForScan("scan-1"))
        assertEquals(1, db.analysisTaskDao().countActive(claimableOcr))
        assertEquals(1, db.analysisTaskDao().countFailedForScan("scan-1"))
        assertEquals(1, db.analysisTaskDao().countActiveForScan("scan-2"))
        assertEquals(1, db.analysisTaskDao().countActiveUserTasks())

        val statuses = db.openHelper.writableDatabase.query(
            "SELECT filePath, status, lastError FROM analysis_tasks ORDER BY filePath",
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    put(cursor.getString(0), cursor.getString(1) to cursor.getString(2))
                }
            }
        }
        assertEquals(AnalysisTaskEntity.STATUS_PENDING to null, statuses["/DCIM/claimable_pending.jpg"])
        assertEquals(AnalysisTaskEntity.STATUS_SUPERSEDED to "retired_scan_scope", statuses["/DCIM/stale_pending.jpg"])
        assertEquals(AnalysisTaskEntity.STATUS_SUPERSEDED to "retired_scan_scope", statuses["/DCIM/stale_backoff.jpg"])
        assertEquals(AnalysisTaskEntity.STATUS_RUNNING to null, statuses["/DCIM/stale_running.jpg"])
        assertEquals(AnalysisTaskEntity.STATUS_FAILED to "boom", statuses["/DCIM/stale_failed.jpg"])
        assertEquals(AnalysisTaskEntity.STATUS_PENDING to null, statuses["/DCIM/other_scan.jpg"])
        assertEquals(AnalysisTaskEntity.STATUS_PENDING to null, statuses["/DCIM/user_task.jpg"])

        // Empty claimableScopes supersedes remaining claimable PENDING tasks for scan-1, still preserving RUNNING/scan-2/user
        val supersededAll = db.analysisTaskDao().supersedeUnclaimableForScan(
            scanId = "scan-1",
            claimableScopes = emptyList(),
            reason = "retired_scan_scope",
            now = now + 20L,
        )
        assertEquals(1, supersededAll)
        assertEquals(1, db.analysisTaskDao().countActiveForScan("scan-1")) // only RUNNING remains
        assertEquals(1, db.analysisTaskDao().countActiveForScan("scan-2"))
        assertEquals(1, db.analysisTaskDao().countActiveUserTasks())
    }

    @Test
    fun pcOnlyAiMode_skipsAnalysisSeedingAndConvergesToReady() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val now = 1_700_000_000_000L
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = "/DCIM/pc_only_1.jpg",
                    fileName = "pc_only_1.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = now,
                    modifiedAtMs = now,
                    parentPath = "/DCIM",
                    fileSize = 1000L,
                ),
            ),
        )
        db.scanRunDao().insert(
            com.renyxin.localalbum.data.db.entity.ScanRunEntity(
                scanId = "scan-pc-only",
                generation = 10L,
                scanType = com.renyxin.localalbum.data.db.entity.ScanRunEntity.TYPE_RECONCILIATION,
                startedAt = now,
                coreScanState = com.renyxin.localalbum.data.db.entity.CoreScanState.COMPLETED.name,
                enhancementState = com.renyxin.localalbum.data.db.entity.EnhancementState.QUEUED.name,
            ),
        )
        db.libraryPipelineDao().ensureInitialized(
            hasCanonicalMedia = true,
            hasPublishedSnapshot = true,
            publishedGeneration = 1L,
            now = now,
        )
        db.libraryPipelineDao().transition(
            from = setOf(LibraryPipelineStage.READY),
            to = LibraryPipelineStage.REBUILD_ANALYSIS,
            activeRunId = "scan-pc-only",
            candidateGeneration = 10L,
            now = now,
        )
        val pipeline = com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline(
            stages = listOf(
                object : AnalysisStage {
                    override val stageId: String = AnalysisStage.STAGE_SEMANTIC
                    override val stageType: com.renyxin.localalbum.core.pipeline.StageType =
                        com.renyxin.localalbum.core.pipeline.StageType.BUILTIN
                    override val displayName: String = "语义"
                    override val dependencies: List<String> = emptyList()
                    override val modelVersion: Int = 1
                    override suspend fun execute(
                        filePaths: List<String>,
                        progressCallback: suspend (Int, Int) -> Unit,
                    ): com.renyxin.localalbum.core.pipeline.StageResult =
                        com.renyxin.localalbum.core.pipeline.StageResult(filePaths.size, 0)
                },
            ),
        )
        val indexer = com.renyxin.localalbum.core.index.HybridIndexer(
            context = context,
            profileId = "test-profile",
            mediaDao = db.mediaDao(),
            mediaSource = com.renyxin.localalbum.data.source.MediaSource(context),
            scanRunDao = db.scanRunDao(),
            scanStagingDao = db.scanStagingDao(),
            mediaChangeDao = db.mediaChangeDao(),
            enhancementOutboxDao = db.enhancementOutboxDao(),
            pluginPipeline = pipeline,
        )
        val coordinator = com.renyxin.localalbum.data.repo.LibraryPipelineCoordinator(
            context = context,
            database = db,
            indexer = indexer,
            analysisPipeline = { pipeline },
        )

        AnalysisResumePrefs.setPcOnlyAiMode(context, true)
        coordinator.startOrFinishAnalysis("scan-pc-only")

        val state = db.libraryPipelineDao().get()!!
        val run = db.scanRunDao().getById("scan-pc-only")!!
        assertEquals(
            com.renyxin.localalbum.data.db.entity.EnhancementState.COMPLETED.name,
            run.enhancementState,
        )
        assertFalse(LibraryPipelineStage.fromPersisted(state.stage).isAnalysis)
        assertEquals(0, db.analysisTaskDao().countActiveForScan("scan-pc-only"))
        assertTrue(state.activeRunId != "scan-pc-only")
    }

    @Test
    fun onPcOnlyAiModeEnabled_convergesActiveAnalysisStageWithPendingTasks() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val now = 1_700_000_000_000L
        db.scanRunDao().insert(
            com.renyxin.localalbum.data.db.entity.ScanRunEntity(
                scanId = "scan-active",
                generation = 12L,
                scanType = com.renyxin.localalbum.data.db.entity.ScanRunEntity.TYPE_FULL,
                startedAt = now,
                coreScanState = com.renyxin.localalbum.data.db.entity.CoreScanState.COMPLETED.name,
                enhancementState = com.renyxin.localalbum.data.db.entity.EnhancementState.QUEUED.name,
            ),
        )
        val scope = "pipeline:v1|stage-task:v1=core:semantic@1"
        db.analysisTaskDao().enqueueAllForScan(
            listOf(
                AnalysisTaskEntity(
                    filePath = "/DCIM/pending.jpg",
                    sourceVersion = "1:100",
                    pipelineScope = scope,
                    createdAt = now,
                    updatedAt = now,
                ),
            ),
            scanId = "scan-active",
        )
        db.libraryPipelineDao().ensureInitialized(
            hasCanonicalMedia = false,
            hasPublishedSnapshot = false,
            publishedGeneration = 0L,
            now = now,
        )
        db.libraryPipelineDao().transition(
            from = setOf(LibraryPipelineStage.UNINITIALIZED),
            to = LibraryPipelineStage.INITIAL_ANALYSIS,
            activeRunId = "scan-active",
            candidateGeneration = 12L,
            now = now,
        )
        val pipeline = com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline(stages = emptyList())
        val indexer = com.renyxin.localalbum.core.index.HybridIndexer(
            context = context,
            profileId = "test-profile",
            mediaDao = db.mediaDao(),
            mediaSource = com.renyxin.localalbum.data.source.MediaSource(context),
            scanRunDao = db.scanRunDao(),
            scanStagingDao = db.scanStagingDao(),
            mediaChangeDao = db.mediaChangeDao(),
            enhancementOutboxDao = db.enhancementOutboxDao(),
            pluginPipeline = pipeline,
        )
        val coordinator = com.renyxin.localalbum.data.repo.LibraryPipelineCoordinator(
            context = context,
            database = db,
            indexer = indexer,
            analysisPipeline = { pipeline },
        )

        AnalysisResumePrefs.setPcOnlyAiMode(context, true)
        coordinator.onPcOnlyAiModeEnabled()

        val state = db.libraryPipelineDao().get()!!
        assertEquals(LibraryPipelineStage.READY.name, state.stage)
        assertEquals(null, state.activeRunId)
        assertEquals(0, db.analysisTaskDao().countActiveForScan("scan-active"))
    }
}
