package com.renyxin.localalbum.core.pipeline

import android.os.PowerManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.concurrent.ThermalGuard
import com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException
import com.renyxin.localalbum.core.pipeline.stages.QualityStage
import com.renyxin.localalbum.core.pipeline.stages.SceneStage
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.QualityProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M23PipelineFixesTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File
    private lateinit var savedStatusProvider: () -> Int
    private lateinit var savedSleeper: suspend (Long) -> Unit

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = Files.createTempDirectory("m23_pipeline_test").toFile()
        savedStatusProvider = ThermalGuard.statusProvider
        savedSleeper = ThermalGuard.sleeper
        ThermalGuard.statusProvider = { PowerManager.THERMAL_STATUS_NONE }
        ThermalGuard.sleeper = {}
    }

    @After
    fun tearDown() {
        ThermalGuard.statusProvider = savedStatusProvider
        ThermalGuard.sleeper = savedSleeper
        db.close()
        tempDir.deleteRecursively()
    }

    private suspend fun seedTempPhotos(count: Int): List<String> {
        val paths = mutableListOf<String>()
        val entities = mutableListOf<MediaEntity>()
        for (i in 0 until count) {
            val f = File(tempDir, "img_%03d.jpg".format(i)).apply { writeBytes(byteArrayOf(1, 2, 3)) }
            paths += f.absolutePath
            entities += MediaEntity(
                filePath = f.absolutePath,
                fileName = f.name,
                mediaType = com.renyxin.localalbum.core.model.MediaType.IMAGE,
                capturedAtMs = 1_700_000_000_000L + i * 1000L,
                modifiedAtMs = 1_700_000_000_000L + i * 1000L,
                parentPath = tempDir.absolutePath,
                fileSize = 3L,
            )
        }
        db.mediaDao().insertAll(entities)
        return paths
    }

    @Test
    fun thermalPauseMidBatch_neverMarksUncommittedSceneOrQualityPathsDone() = runTest {
        val paths = seedTempPhotos(6)
        val waveCalls = AtomicInteger(0)
        // Allow wave 1 (files 0..1), then trigger SEVERE thermal pause before wave 2 (files 2..3),
        // which occurs BEFORE SceneStage's 32-item DB batch commits!
        ThermalGuard.statusProvider = {
            if (waveCalls.incrementAndGet() >= 2) PowerManager.THERMAL_STATUS_SEVERE
            else PowerManager.THERMAL_STATUS_NONE
        }

        val sceneProvider = object : SceneProvider {
            override val providerId = "fake:scene"
            override val displayName = "Fake Scene"
            override val labels = listOf("nature")
            override suspend fun classify(file: File): SceneProvider.SceneResult =
                SceneProvider.SceneResult(topLabel = "nature", confidence = 0.9f, allScores = mapOf("nature" to 0.9f))
            override suspend fun release() = Unit
        }

        val stage = SceneStage(sceneProvider, db.mediaDao())
        val pipeline = PluginAnalysisPipeline(
            stages = listOf(stage),
            analysisStateDao = db.analysisStateDao(),
        )

        try {
            pipeline.runFullScan(paths)
            fail("Expected ThermalThrottlePauseException on wave 2")
        } catch (_: ThermalThrottlePauseException) {
            // expected
        }

        // Because the 32-item DB batch NEVER committed, ZERO paths may be marked STATUS_DONE in analysis_state!
        val donePaths = db.analysisStateDao().getDonePathsInBatch(stage.stageId, stage.modelVersion, paths)
        assertTrue("Uncommitted paths must NOT be marked STATUS_DONE on thermal pause: $donePaths", donePaths.isEmpty())
    }

    @Test
    fun thermalPauseAfterFirstCommittedBatch_marksOnlyBatch1DoneInAnalysisState() = runTest {
        // 36 photos -> Batch 1 is 32 photos (committed), Batch 2 is 4 photos (interrupted before wave 1 commits)
        val paths = seedTempPhotos(36)
        val processedCount = AtomicInteger(0)
        ThermalGuard.statusProvider = {
            // Trigger pause right after batch 1 (32 photos) has finished and committed, at batch 2's wave boundary
            if (processedCount.get() >= 32) PowerManager.THERMAL_STATUS_SEVERE
            else PowerManager.THERMAL_STATUS_NONE
        }

        val qualityProvider = object : QualityProvider {
            override val providerId = "fake:quality"
            override val displayName = "Fake Quality"
            override suspend fun assess(file: File): QualityProvider.QualityResult {
                processedCount.incrementAndGet()
                return QualityProvider.QualityResult(0.85f, 0.8f, 0.8f, 0.8f, 0.8f, false)
            }
            override suspend fun release() = Unit
        }

        val stage = QualityStage(qualityProvider, db.mediaDao())
        val pipeline = PluginAnalysisPipeline(
            stages = listOf(stage),
            analysisStateDao = db.analysisStateDao(),
        )

        try {
            pipeline.runFullScan(paths)
            fail("Expected ThermalThrottlePauseException in batch 2")
        } catch (_: ThermalThrottlePauseException) {
            // expected
        }

        val donePaths = db.analysisStateDao().getDonePathsInBatch(stage.stageId, stage.modelVersion, paths).toSet()
        assertEquals("Exactly the 32 committed batch-1 paths must be marked STATUS_DONE", 32, donePaths.size)
        assertEquals(paths.take(32).toSet(), donePaths)
        // Batch 2 paths must remain uncommitted so resume will retry them
        for (p in paths.drop(32)) {
            assertTrue("Uncommitted batch-2 path $p must not be done", p !in donePaths)
        }
    }

    @Test
    fun analysisStageFactory_resolvesActiveProviderDynamicallyWhenRegistrySwitches() = runTest {
        val paths = seedTempPhotos(1)
        val registry = CapabilityRegistryV2().apply {
            registerSlot(
                CapabilitySlot(
                    slotId = "quality",
                    displayName = "质量",
                    description = "desc",
                    interfaceClass = QualityProvider::class,
                    defaultProviderId = "q1",
                    icon = "Q",
                    required = false,
                ),
            )
            registerProvider(
                slotId = "quality",
                providerId = "q1",
                provider = object : QualityProvider {
                    override val providerId = "q1"
                    override val displayName = "Q1"
                    override suspend fun assess(file: File) = QualityProvider.QualityResult(0.25f, 0f, 0f, 0f, 0f, false)
                    override suspend fun release() = Unit
                },
                isDefault = true,
            )
            registerProvider(
                slotId = "quality",
                providerId = "q2",
                provider = object : QualityProvider {
                    override val providerId = "q2"
                    override val displayName = "Q2"
                    override suspend fun assess(file: File) = QualityProvider.QualityResult(0.95f, 0f, 0f, 0f, 0f, false)
                    override suspend fun release() = Unit
                },
                isDefault = false,
            )
        }

        val factory = AnalysisStageFactory(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            faceClusterDao = db.faceClusterDao(),
            embeddingDao = db.embeddingDao(),
            capabilityRegistry = registry,
            semanticDao = db.semanticDao(),
            database = db,
        )
        val qualityOnlyPolicy = object : ScanFeaturePolicy by LiteScanFeaturePolicy {
            override fun stageIds(planType: AnalysisPlanType): List<String> = listOf(AnalysisStage.STAGE_QUALITY)
        }
        val plan = factory.createPlan(
            inclusionPolicy = StageInclusionPolicy(qualityOnlyPolicy),
            planType = AnalysisPlanType.ENHANCEMENT,
        )
        val qualityStage = plan.stages.first { it.stageId == AnalysisStage.STAGE_QUALITY }

        val r1 = qualityStage.execute(paths)
        assertEquals("q1", r1.extra["providerId"])
        assertEquals(0.25f, db.mediaDao().getByFilePathLight(paths.single())!!.qualityScore, 0.001f)

        // Switch active provider at runtime WITHOUT rebuilding stage/pipeline
        assertTrue(registry.activateProvider("quality", "q2"))
        val r2 = qualityStage.execute(paths)
        assertEquals("q2", r2.extra["providerId"])
        assertEquals(0.95f, db.mediaDao().getByFilePathLight(paths.single())!!.qualityScore, 0.001f)
    }
}
