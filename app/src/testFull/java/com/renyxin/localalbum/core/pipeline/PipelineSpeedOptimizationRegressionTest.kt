package com.renyxin.localalbum.core.pipeline

import android.app.Application
import android.os.PowerManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.concurrent.AnalysisDeviceCapabilities
import com.renyxin.localalbum.core.concurrent.AnalysisSchedulingMode
import com.renyxin.localalbum.core.concurrent.AnalysisSchedulingResolver
import com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
import com.renyxin.localalbum.core.concurrent.AutomaticWorkPreemptedException
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import com.renyxin.localalbum.core.concurrent.ThermalGuard
import com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.stages.SceneStage
import com.renyxin.localalbum.core.pipeline.stages.SemanticStage
import com.renyxin.localalbum.core.plugin.capability.PipelinedSemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotSceneProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotTaxonomy
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PipelineSpeedOptimizationRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var db: AppDatabase
    private lateinit var originalProfile: com.renyxin.localalbum.core.concurrent.AnalysisSchedulingProfile

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        originalProfile = AnalysisSchedulingRuntime.profile
        AnalysisSchedulingRuntime.update(
            AnalysisSchedulingResolver.resolve(
                AnalysisSchedulingMode.PERFORMANCE,
                AnalysisDeviceCapabilities(
                    logicalCpuCores = 8,
                    totalMemoryBytes = 12L * 1024 * 1024 * 1024,
                    availableMemoryBytes = 6L * 1024 * 1024 * 1024,
                    lowMemory = false,
                    thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                ),
            ),
        )
        ThermalGuard.statusProvider = { PowerManager.THERMAL_STATUS_NONE }
        ThermalGuard.sleeper = {}
    }

    @After
    fun tearDown() {
        ThermalGuard.statusProvider = { PowerManager.THERMAL_STATUS_NONE }
        ThermalGuard.sleeper = { delay(it) }
        AnalysisSchedulingRuntime.update(originalProfile)
        db.close()
    }

    private suspend fun seedPhotos(count: Int): List<String> {
        val dir = tempFolder.newFolder("photos_${System.nanoTime()}")
        val paths = (0 until count).map { i ->
            val f = File(dir, "img_$i.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, i.toByte())) }
            f.absolutePath
        }
        db.mediaDao().insertAll(
            paths.mapIndexed { idx, p ->
                MediaEntity(
                    filePath = p,
                    fileName = "img_$idx.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1_700_000_000_000L + idx * 1_000L,
                    modifiedAtMs = 1_700_000_000_000L + idx * 1_000L,
                    parentPath = dir.absolutePath,
                    fileSize = 4L,
                )
            },
        )
        return paths
    }

    @Test
    fun `SemanticStage pipelines prepareImageInput with embedPreparedInput and isolates per-file failures`() = runBlocking {
        val paths = seedPhotos(5)
        val missingPath = File(tempFolder.root, "does_not_exist.jpg").absolutePath
        val inputPaths = listOf(paths[0], paths[1], missingPath, paths[2], paths[3], paths[4])

        val embed0Entered = CompletableDeferred<Unit>()
        val prepare1CompletedWhileEmbed0Active = AtomicBoolean(false)
        val embed0Active = AtomicBoolean(false)
        val prepareCalls = AtomicInteger(0)
        val embedCalls = AtomicInteger(0)

        val provider = object : PipelinedSemanticEmbedProvider {
            override val providerId = "test:pipelined_clip"
            override val displayName = "Test Pipelined CLIP"
            override val embeddingDim = 8

            override suspend fun prepareImageInput(
                file: File,
                context: SemanticEmbedProvider.ImageContext?,
            ): Any? {
                val idx = prepareCalls.incrementAndGet()
                if (file.absolutePath == paths[1]) {
                    // Wait until consumer has entered embedPreparedInput on photo 0 to prove real overlap
                    embed0Entered.await()
                    if (embed0Active.get()) {
                        prepare1CompletedWhileEmbed0Active.set(true)
                    }
                }
                if (file.absolutePath == paths[2]) {
                    // Simulate corrupt JPEG decode returning null -> must fail ONLY photo 2 without stalling batch
                    return null
                }
                return FloatArray(8) { (idx + it + 1).toFloat() }
            }

            override suspend fun embedPreparedInput(
                preparedInput: Any,
                file: File,
                context: SemanticEmbedProvider.ImageContext?,
            ): FloatArray {
                embedCalls.incrementAndGet()
                if (file.absolutePath == paths[0]) {
                    embed0Active.set(true)
                    embed0Entered.complete(Unit)
                    // Give producer time to overlap prepareImageInput for photo 1
                    val deadline = System.currentTimeMillis() + 2_000L
                    while (!prepare1CompletedWhileEmbed0Active.get() && System.currentTimeMillis() < deadline) {
                        delay(10)
                    }
                    embed0Active.set(false)
                }
                return preparedInput as FloatArray
            }

            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray? {
                fail("Pipelined path should call prepareImageInput + embedPreparedInput, not embedImage")
                return null
            }

            override suspend fun embedText(query: String): FloatArray = FloatArray(8) { 1f }
            override suspend fun release() = Unit
        }

        val committed = mutableListOf<String>()
        val stage = SemanticStage(
            embedProvider = provider,
            mediaDao = db.mediaDao(),
            embeddingDao = db.embeddingDao(),
            semanticDao = db.semanticDao(),
            database = db,
        )
        val result = stage.executeWithCommitTracking(
            filePaths = inputPaths,
            enhancedCallback = { _, _, _, _ -> },
            onBatchCommitted = { committed.addAll(it) },
        )

        assertTrue(
            "Expected prepareImageInput(photo 1) to run concurrently while embedPreparedInput(photo 0) is active",
            prepare1CompletedWhileEmbed0Active.get(),
        )
        // paths[0], paths[1], paths[3], paths[4] succeed (4); missingPath & paths[2] fail (2)
        assertEquals(4, result.successCount)
        assertEquals(2, result.failedCount)
        assertEquals(setOf(missingPath, paths[2]), result.failedPaths)
        assertEquals(setOf(paths[0], paths[1], paths[3], paths[4]), committed.toSet())
        assertEquals(4, embedCalls.get())
    }

    @Test
    fun `SemanticStage pipelined batch propagates thermal pause and interactive preemption cleanly`() = runBlocking {
        val paths = seedPhotos(4)
        val embedCount = AtomicInteger(0)
        ThermalGuard.statusProvider = {
            if (embedCount.get() >= 1) PowerManager.THERMAL_STATUS_SEVERE
            else PowerManager.THERMAL_STATUS_NONE
        }

        val provider = object : PipelinedSemanticEmbedProvider {
            override val providerId = "test:pipelined_clip"
            override val displayName = "Test Pipelined CLIP"
            override val embeddingDim = 8
            override suspend fun prepareImageInput(file: File, context: SemanticEmbedProvider.ImageContext?): Any =
                FloatArray(8) { 1f }
            override suspend fun embedPreparedInput(
                preparedInput: Any,
                file: File,
                context: SemanticEmbedProvider.ImageContext?,
            ): FloatArray {
                embedCount.incrementAndGet()
                return preparedInput as FloatArray
            }
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray =
                FloatArray(8) { 1f }
            override suspend fun embedText(query: String): FloatArray = FloatArray(8) { 1f }
            override suspend fun release() = Unit
        }

        val stage = SemanticStage(
            embedProvider = provider,
            mediaDao = db.mediaDao(),
            embeddingDao = db.embeddingDao(),
            semanticDao = db.semanticDao(),
            database = db,
        )
        val pipeline = PluginAnalysisPipeline(
            stages = listOf(stage),
            analysisStateDao = db.analysisStateDao(),
        )

        try {
            pipeline.runFullScan(paths)
            fail("Expected ThermalThrottlePauseException")
        } catch (_: ThermalThrottlePauseException) {
            // expected
        }
        assertTrue(
            "Uncommitted pipelined batch must not mark paths done on thermal pause",
            db.analysisStateDao().getDonePathsInBatch(stage.stageId, stage.modelVersion, paths).isEmpty(),
        )

        // Verify interactive preemption aborts pipelined batch immediately and lets interactive AI acquire the lane
        ThermalGuard.statusProvider = { PowerManager.THERMAL_STATUS_NONE }
        val firstEmbedStarted = CompletableDeferred<Unit>()
        val allowFirstEmbedFinish = CompletableDeferred<Unit>()
        val slowProvider = object : PipelinedSemanticEmbedProvider {
            override val providerId = "test:pipelined_slow"
            override val displayName = "Slow Pipelined CLIP"
            override val embeddingDim = 8
            override suspend fun prepareImageInput(file: File, context: SemanticEmbedProvider.ImageContext?): Any =
                FloatArray(8) { 1f }
            override suspend fun embedPreparedInput(
                preparedInput: Any,
                file: File,
                context: SemanticEmbedProvider.ImageContext?,
            ): FloatArray {
                firstEmbedStarted.complete(Unit)
                allowFirstEmbedFinish.await()
                return preparedInput as FloatArray
            }
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray =
                FloatArray(8) { 1f }
            override suspend fun embedText(query: String): FloatArray = FloatArray(8) { 1f }
            override suspend fun release() = Unit
        }
        val slowStage = SemanticStage(
            embedProvider = slowProvider,
            mediaDao = db.mediaDao(),
            embeddingDao = db.embeddingDao(),
            semanticDao = db.semanticDao(),
            database = db,
        )
        val preempted = AtomicBoolean(false)
        val bgJob = async(Dispatchers.Default) {
            EnhancementResourceGate.tryWithAutomaticEnhancement {
                try {
                    slowStage.executeWithCommitTracking(paths, { _, _, _, _ -> })
                } catch (_: AutomaticWorkPreemptedException) {
                    preempted.set(true)
                }
            }
        }
        firstEmbedStarted.await()
        val interactiveAcquired = async(Dispatchers.Default) {
            EnhancementResourceGate.withInteractiveAi { "acquired" }
        }
        delay(50)
        allowFirstEmbedFinish.complete(Unit)
        assertEquals("acquired", interactiveAcquired.await())
        bgJob.await()
        assertTrue("Expected AutomaticWorkPreemptedException when interactive AI arrives mid-pipelined batch", preempted.get())
    }

    @Test
    fun `ClipZeroShotSceneProvider batch path fetches embeddings in one batch isolates spaces and checks thermal once per batch`() = runBlocking {
        val paths = seedPhotos(6)
        val dim = 8
        val fakeSemantic = object : SemanticEmbedProvider {
            override val providerId = "test:clip_space"
            override val displayName = "Test CLIP"
            override val embeddingDim = dim
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray? = null
            override suspend fun embedText(query: String): FloatArray {
                // Deterministic non-zero unit vector per prompt
                val h = query.hashCode()
                val v = FloatArray(dim) { i -> ((h ushr (i * 3)) and 0x7) + 1f }
                val norm = kotlin.math.sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
                return FloatArray(dim) { v[it] / norm }
            }
            override suspend fun release() = Unit
        }
        val space = SemanticVectorSpace.from(fakeSemantic)

        // Seed 4 embeddings in active space, 1 in wrong space, 1 missing -> 4 zero-shot hits + 2 fallbacks
        val sampleVec = fakeSemantic.embedText(ClipZeroShotTaxonomy.orderedPrompts().first().second)
        val embeddings = listOf(0, 1, 2, 3).map { idx ->
            MediaEmbedding(
                filePath = paths[idx],
                embedding = "",
                embeddingBlob = EmbeddingCodec.encodeQuantized(sampleVec),
                modelVersion = fakeSemantic.modelVersion,
                generatedAtMs = 1_000L,
                source = "test",
                providerId = space.providerId,
                modelId = space.modelId,
                dimension = space.dimension,
                spaceId = space.spaceId,
                generation = 1,
                codecId = EmbeddingCodec.CODEC_ID_SQ8,
                formatVersion = space.formatVersion,
            )
        } + MediaEmbedding(
            filePath = paths[4],
            embedding = "",
            embeddingBlob = EmbeddingCodec.encodeQuantized(sampleVec),
            modelVersion = 1,
            generatedAtMs = 1_000L,
            source = "old",
            providerId = "other:provider",
            modelId = "other:model",
            dimension = dim,
            spaceId = "wrong-space",
            generation = 1,
            codecId = EmbeddingCodec.CODEC_ID_SQ8,
            formatVersion = 1,
        )
        db.embeddingDao().insertEmbeddings(embeddings)

        val fallbackPaths = mutableListOf<String>()
        val fallbackProvider = object : SceneProvider {
            override val providerId = "test:fallback_scene"
            override val displayName = "Fallback"
            override val labels = listOf("fallback_label")
            override suspend fun classify(file: File): SceneProvider.SceneResult {
                fallbackPaths += file.absolutePath
                return SceneProvider.SceneResult(
                    topLabel = "fallback_label",
                    confidence = 0.7f,
                    allScores = mapOf("fallback_label" to 0.7f),
                    mediaDomain = "photo",
                )
            }
            override suspend fun release() = Unit
        }

        val thermalChecks = AtomicInteger(0)
        ThermalGuard.statusProvider = {
            thermalChecks.incrementAndGet()
            PowerManager.THERMAL_STATUS_NONE
        }

        val clipSceneProvider = ClipZeroShotSceneProvider(
            context = context,
            embeddingDao = db.embeddingDao(),
            semanticProviderFactory = { fakeSemantic },
            fallbackProvider = fallbackProvider,
        )
        try {
            val stage = SceneStage(clipSceneProvider, db.mediaDao())
            val committed = mutableListOf<String>()
            val result = stage.executeWithCommitTracking(
                filePaths = paths,
                enhancedCallback = { _, _, _, _ -> },
                onBatchCommitted = { committed.addAll(it) },
            )

            assertEquals(6, result.successCount)
            assertEquals(0, result.failedCount)
            assertEquals(paths.toSet(), committed.toSet())
            // Only paths[4] (wrong space) and paths[5] (missing embedding) should hit fallback!
            assertEquals(setOf(paths[4], paths[5]), fallbackPaths.toSet())
            // Batch path invokes ThermalGuard ONCE for the entire 6-item batch (<= 32), not 3..6 times!
            assertEquals(1, thermalChecks.get())
            // Verify zero-shot classifications were persisted for hits and fallback label for misses
            val hitRow = db.mediaDao().getByFilePathLight(paths[0])!!
            assertFalse(hitRow.sceneType.isNullOrBlank())
            assertFalse(hitRow.sceneType == "fallback_label")
            assertEquals("fallback_label", db.mediaDao().getByFilePathLight(paths[4])!!.sceneType)
            assertEquals("fallback_label", db.mediaDao().getByFilePathLight(paths[5])!!.sceneType)
        } finally {
            clipSceneProvider.invalidateAnchors(space.spaceId)
        }
    }
}
