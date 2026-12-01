package com.renyxin.localalbum.data.worker

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEntity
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M24WorkersAndCoordinatorFixesTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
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
}
