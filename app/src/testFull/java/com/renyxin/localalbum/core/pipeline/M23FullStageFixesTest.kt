package com.renyxin.localalbum.core.pipeline

import android.graphics.RectF
import android.os.PowerManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.analysis.AiAnalysisPreferences
import com.renyxin.localalbum.core.analysis.AiAnalysisPreferencesRuntime
import com.renyxin.localalbum.core.analysis.OcrAnalysisScope
import com.renyxin.localalbum.core.concurrent.ThermalGuard
import com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException
import com.renyxin.localalbum.core.pipeline.stages.FaceStage
import com.renyxin.localalbum.core.pipeline.stages.OcrStage
import com.renyxin.localalbum.core.pipeline.stages.SemanticStage
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class M23FullStageFixesTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File
    private lateinit var savedStatusProvider: () -> Int
    private lateinit var savedSleeper: suspend (Long) -> Unit
    private lateinit var savedPrefs: AiAnalysisPreferences

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = Files.createTempDirectory("m23_full_stage_test").toFile()
        savedStatusProvider = ThermalGuard.statusProvider
        savedSleeper = ThermalGuard.sleeper
        savedPrefs = AiAnalysisPreferencesRuntime.current
        ThermalGuard.statusProvider = { PowerManager.THERMAL_STATUS_NONE }
        ThermalGuard.sleeper = {}
        AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences())
    }

    @After
    fun tearDown() {
        ThermalGuard.statusProvider = savedStatusProvider
        ThermalGuard.sleeper = savedSleeper
        AiAnalysisPreferencesRuntime.update(savedPrefs)
        db.close()
        tempDir.deleteRecursively()
    }

    private suspend fun seedMedia(
        name: String,
        mediaDomain: String? = null,
        aigcModel: String? = null,
        aigcPrompt: String? = null,
        isTrashed: Boolean = false,
    ): File {
        val f = File(tempDir, name).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = f.absolutePath,
                    fileName = f.name,
                    mediaType = com.renyxin.localalbum.core.model.MediaType.IMAGE,
                    capturedAtMs = System.currentTimeMillis(),
                    modifiedAtMs = System.currentTimeMillis(),
                    parentPath = tempDir.absolutePath,
                    fileSize = 4L,
                    mediaDomain = mediaDomain,
                    aigcModel = aigcModel,
                    aigcPrompt = aigcPrompt,
                    isTrashed = isTrashed,
                ),
            ),
        )
        return f
    }

    @Test
    fun semanticStage_wiresModelVersion3_preservesFailedOldEmbedding_andGuardsOrphanResurrection() = runTest {
        val okFile = seedMedia("ok.jpg")
        val failFile = seedMedia("fail.jpg")
        val deletedFile = seedMedia("deleted.jpg")

        val fakeProvider = object : SemanticEmbedProvider {
            override val providerId = "fake:eva02"
            override val modelId = "fake-eva02"
            override val modelVersion = 5
            override val displayName = "Fake EVA02"
            override val embeddingDim = 4
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray? {
                if (file.absolutePath == failFile.absolutePath) return null
                if (file.absolutePath == deletedFile.absolutePath) {
                    // Simulate concurrent media deletion while inference is running
                    db.mediaDao().deleteByPaths(listOf(deletedFile.absolutePath))
                }
                return floatArrayOf(1f, 0f, 0f, 0f)
            }
            override suspend fun embedText(query: String): FloatArray = floatArrayOf(1f, 0f, 0f, 0f)
            override suspend fun release() = Unit
        }
        val space = SemanticVectorSpace.from(fakeProvider)
        // Pre-populate an existing valid embedding for failFile
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(
                    filePath = failFile.absolutePath,
                    embedding = "",
                    embeddingBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(0f, 1f, 0f, 0f)),
                    modelVersion = 5,
                    generatedAtMs = 100L,
                    source = "fake",
                    providerId = space.providerId,
                    modelId = space.modelId,
                    dimension = space.dimension,
                    spaceId = space.spaceId,
                    generation = 1,
                    codecId = EmbeddingCodec.CODEC_ID_SQ8,
                    formatVersion = space.formatVersion,
                ),
            ),
        )

        val stage = SemanticStage(
            embedProvider = fakeProvider,
            mediaDao = db.mediaDao(),
            embeddingDao = db.embeddingDao(),
            semanticDao = db.semanticDao(),
            database = db,
        )
        assertEquals(SemanticStage.MODEL_VERSION, stage.modelVersion)

        val pipeline = PluginAnalysisPipeline(stages = listOf(stage), analysisStateDao = db.analysisStateDao())
        val paths = listOf(okFile.absolutePath, failFile.absolutePath, deletedFile.absolutePath)
        val result = pipeline.runFullScan(paths)[stage.stageId]!!

        assertEquals(1, result.successCount)
        assertEquals(setOf(failFile.absolutePath), result.failedPaths)
        // okFile has new embedding
        assertNotNull(db.embeddingDao().getByFilePathInSpace(okFile.absolutePath, space.spaceId))
        // failFile MUST preserve its previous valid embedding (partial-batch delete fix!)
        assertNotNull(
            "Failed file's old embedding must NOT be deleted in partial batch failure",
            db.embeddingDao().getByFilePathInSpace(failFile.absolutePath, space.spaceId),
        )
        // deletedFile MUST NOT have an orphan embedding OR orphan analysis_state row!
        assertNull(
            "Concurrently deleted file must not resurrect orphan embedding",
            db.embeddingDao().getByFilePathInSpace(deletedFile.absolutePath, space.spaceId),
        )
        val done = db.analysisStateDao().getDonePathsInBatch(stage.stageId, stage.modelVersion, paths)
        assertEquals(listOf(okFile.absolutePath), done)
    }

    @Test
    fun semanticStage_activatesIndexMetaInFinallyEvenOnThermalPauseAfterBatch1() = runTest {
        val files = (0 until 34).map { seedMedia("sem_%02d.jpg".format(it)) }
        val calls = AtomicInteger(0)
        ThermalGuard.statusProvider = {
            if (calls.get() >= 33) PowerManager.THERMAL_STATUS_SEVERE else PowerManager.THERMAL_STATUS_NONE
        }
        val fakeProvider = object : SemanticEmbedProvider {
            override val providerId = "fake:eva02"
            override val modelId = "fake-eva02"
            override val modelVersion = 5
            override val displayName = "Fake EVA02"
            override val embeddingDim = 4
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray {
                calls.incrementAndGet()
                return floatArrayOf(1f, 0f, 0f, 0f)
            }
            override suspend fun embedText(query: String): FloatArray = floatArrayOf(1f, 0f, 0f, 0f)
            override suspend fun release() = Unit
        }
        val space = SemanticVectorSpace.from(fakeProvider)
        val stage = SemanticStage(
            embedProvider = fakeProvider,
            mediaDao = db.mediaDao(),
            embeddingDao = db.embeddingDao(),
            semanticDao = db.semanticDao(),
            database = db,
        )
        val pipeline = PluginAnalysisPipeline(stages = listOf(stage), analysisStateDao = db.analysisStateDao())

        try {
            pipeline.runFullScan(files.map { it.absolutePath })
            fail("Expected ThermalThrottlePauseException in batch 2")
        } catch (_: ThermalThrottlePauseException) {
            // expected
        }

        // Index metadata MUST be activated even though batch 2 paused, so batch 1's 32 vectors are searchable!
        val activeMeta = db.semanticDao().getActiveIndexMeta()
        assertNotNull("semantic_index_meta must be activated in finally after batch 1 commits", activeMeta)
        assertEquals(space.spaceId, activeMeta!!.spaceId)
        assertEquals(32L, activeMeta.vectorCount)
    }

    @Test
    fun faceStage_skipsRender3dAndAigc_cleansOldAvatars_andGuardsOrphanResurrection() = runTest {
        AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences(skipNonPhotoFaceDetection = true))
        val realPhoto = seedMedia("real.jpg", mediaDomain = "photo")
        val render3d = seedMedia("cg.jpg", mediaDomain = "render3d")
        val aigcPortrait = seedMedia("sdxl.jpg", mediaDomain = "photo", aigcModel = "SDXL 1.0")
        val deletedPhoto = seedMedia("gone.jpg", mediaDomain = "photo")

        val thumbDir = File(tempDir, "face_thumbs").apply { mkdirs() }
        val oldAvatar = File(thumbDir, "face_old_0.jpg").apply { writeBytes(byteArrayOf(9, 9, 9)) }
        db.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    filePath = realPhoto.absolutePath,
                    embedding = "1.0,0.0,0.0,0.0",
                    boxLeft = 0.1f,
                    boxTop = 0.1f,
                    boxRight = 0.5f,
                    boxBottom = 0.5f,
                    thumbnailPath = oldAvatar.absolutePath,
                ),
            ),
        )

        val detectedFiles = java.util.Collections.synchronizedList(mutableListOf<String>())
        val fakeFaceProvider = object : FaceProvider {
            override val providerId = "fake:face"
            override val displayName = "Fake Face"
            override val embeddingDim = 4
            override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> {
                detectedFiles += file.absolutePath
                if (file.absolutePath == deletedPhoto.absolutePath) {
                    db.mediaDao().deleteByPaths(listOf(deletedPhoto.absolutePath))
                }
                return listOf(
                    FaceProvider.DetectedFace(
                        box = RectF(0.1f, 0.1f, 0.5f, 0.5f),
                        embedding = floatArrayOf(1f, 0f, 0f, 0f),
                    ),
                )
            }
            override suspend fun release() = Unit
        }

        val stage = FaceStage(
            faceProvider = fakeFaceProvider,
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            faceClusterDao = db.faceClusterDao(),
            database = db,
            faceThumbDir = thumbDir,
        )
        val pipeline = PluginAnalysisPipeline(stages = listOf(stage), analysisStateDao = db.analysisStateDao())
        val allPaths = listOf(realPhoto, render3d, aigcPortrait, deletedPhoto).map { it.absolutePath }
        pipeline.runFullScan(allPaths)

        // render3d and AIGC portrait must be skipped
        assertFalse("render3d should be skipped", render3d.absolutePath in detectedFiles)
        assertFalse("AIGC portrait should be skipped", aigcPortrait.absolutePath in detectedFiles)
        assertTrue("realPhoto should be detected", realPhoto.absolutePath in detectedFiles)
        // Old avatar file in managed faceThumbDir must be deleted after re-detection
        assertFalse("Old replaced face avatar file must be cleaned up", oldAvatar.exists())
        // Concurrently deleted photo must not resurrect faces or analysis_state
        assertTrue(
            "Concurrently deleted photo must not resurrect faces",
            db.faceDao().getByFilePath(deletedPhoto.absolutePath).isEmpty(),
        )
        val done = db.analysisStateDao().getDonePathsInBatch(stage.stageId, stage.modelVersion, allPaths)
        assertFalse("Deleted photo must not resurrect analysis_state", deletedPhoto.absolutePath in done)
        assertTrue(realPhoto.absolutePath in done)
        assertTrue(render3d.absolutePath in done)
        assertTrue(aigcPortrait.absolutePath in done)
    }

    @Test
    fun ocrStage_rejectsErrorSentinelsAndMarksFailedWithoutPollutingOcrText() = runTest {
        AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences(ocrAnalysisScope = OcrAnalysisScope.ALL_MEDIA))
        val badFile = seedMedia("doc_bad.jpg", mediaDomain = "document")
        val goodFile = seedMedia("doc_good.jpg", mediaDomain = "document")

        val fakeOcr = object : OcrProvider {
            override val providerId = "fake:ocr"
            override val displayName = "Fake OCR"
            override suspend fun recognize(file: File): OcrProvider.OcrResult =
                if (file.absolutePath == badFile.absolutePath) {
                    OcrProvider.OcrResult(fullText = "OCR检测模型未就绪", blocks = emptyList(), averageConfidence = 0f)
                } else {
                    OcrProvider.OcrResult(
                        fullText = "Invoice 2026",
                        blocks = listOf(OcrProvider.TextBlock("Invoice 2026", listOf("Invoice 2026"), 0.95f)),
                        averageConfidence = 0.95f,
                    )
                }
            override suspend fun release() = Unit
        }

        val stage = OcrStage(fakeOcr, db.mediaDao())
        val pipeline = PluginAnalysisPipeline(stages = listOf(stage), analysisStateDao = db.analysisStateDao())
        val res = pipeline.runFullScan(listOf(badFile.absolutePath, goodFile.absolutePath))[stage.stageId]!!

        assertEquals(setOf(badFile.absolutePath), res.failedPaths)
        assertNull("Sentinel text must NEVER be persisted to ocrText", db.mediaDao().getByFilePathLight(badFile.absolutePath)!!.ocrText)
        assertEquals("Invoice 2026", db.mediaDao().getByFilePathLight(goodFile.absolutePath)!!.ocrText)
    }
}
