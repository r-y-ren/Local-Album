package com.renyxin.localalbum.core.plugin.capability.builtin

import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.renyxin.localalbum.core.analysis.AiAnalysisPreferences
import com.renyxin.localalbum.core.analysis.AiAnalysisPreferencesRuntime
import com.renyxin.localalbum.core.pipeline.stages.FaceStage
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.data.db.dao.FaceClusterDao
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileNotFoundException
import java.nio.FloatBuffer
import java.nio.file.Files

class InsightFaceStageIntegrationTest {

    private class StubModelManager(
        private val ensureHandler: suspend (String) -> Result<File>,
    ) : ModelManager {
        override fun registerModel(descriptor: ModelManager.ModelDescriptor) = Unit
        override suspend fun ensureModelReady(modelId: String): Result<File> = ensureHandler(modelId)
        @Deprecated("Deprecated in interface")
        override fun getInterpreter(modelId: String): Interpreter? = null
        override suspend fun <T> withInterpreter(modelId: String, block: (Interpreter) -> T): T = error("Unused")
        @Deprecated("Deprecated in interface")
        override fun getOnnxSession(modelId: String): OrtSession? = null
        override suspend fun <T> withOnnxSession(modelId: String, block: (OrtSession) -> T): T = error("Unused")
        override suspend fun runInference(modelId: String, inputs: Map<String, Any>, outputNames: List<String>): Map<String, Any> = emptyMap()
        override fun getModelState(modelId: String): StateFlow<ModelManager.ModelState> =
            MutableStateFlow(ModelManager.ModelState(modelId, ModelManager.ModelStatus.LOADED))
        override fun getAllModelStates(): StateFlow<List<ModelManager.ModelState>> =
            MutableStateFlow(emptyList())
        override fun evictModel(modelId: String) = Unit
        override fun evictModelIfUnused(modelId: String): Boolean = true
        override fun evictUnusedModels() = Unit
        override fun getTotalMemoryFootprint(): Long = 0L
        override fun registerConsumer(modelId: String, consumerId: String) = Unit
        override fun unregisterConsumer(modelId: String, consumerId: String) = Unit
        override fun getRegisteredModelIds(): List<String> = emptyList()
        override suspend fun copyBundledModels(): Int = 0
        override suspend fun prepareBundledModels(modelIds: Collection<String>): Int = 0
    }

    private fun mockBitmap(w: Int, h: Int): Bitmap = Mockito.mock(Bitmap::class.java) { inv ->
        when (inv.method.name) {
            "getWidth" -> w
            "getHeight" -> h
            else -> null
        }
    }

    private fun mockOnnxValue(value: Any?): OnnxValue = Mockito.mock(OnnxValue::class.java) { inv ->
        when (inv.method.name) {
            "getValue" -> value
            else -> null
        }
    }

    @Test
    fun `FaceStage with failing det_10g InsightFaceProvider preserves existing faces and clears nothing`() = runBlocking {
        val previousPrefs = AiAnalysisPreferencesRuntime.current
        AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences(skipNonPhotoFaceDetection = false))
        val tempDir = Files.createTempDirectory("insightface_det_stage_test").toFile()
        try {
            val photoPath = File(tempDir, "portrait.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath
            val mediaDao = Mockito.mock(MediaDao::class.java)
            val faceDao = Mockito.mock(FaceDao::class.java)
            val faceClusterDao = Mockito.mock(FaceClusterDao::class.java)

            val modelManager = StubModelManager(
                ensureHandler = { Result.failure(FileNotFoundException("模型文件不存在: det_10g.onnx")) },
            )
            val provider = InsightFaceProvider(
                modelManager = modelManager,
                context = Mockito.mock(Context::class.java),
                bitmapDecoder = { mockBitmap(640, 640) },
                sessionRunner = object : InsightFaceProvider.OnnxSessionRunner {
                    override suspend fun <T> withSession(
                        modelId: String,
                        block: (InsightFaceProvider.OnnxSessionHandle) -> T,
                    ): T = error("Should not open session when det_10g fails")
                },
                faceCropper = { _, _ -> mockBitmap(112, 112) },
            )

            val stage = FaceStage(provider, mediaDao, faceDao, faceClusterDao)
            val result = stage.executeEnhanced(listOf(photoPath)) { _, _, _, _ -> }

            assertEquals(0, result.successCount)
            assertEquals(1, result.failedCount)
            assertEquals(setOf(photoPath), result.failedPaths)
            Mockito.verify(faceDao, Mockito.never()).deleteByFilePaths(Mockito.anyList())
            Mockito.verify(faceDao, Mockito.never()).insertFaces(Mockito.anyList())
            Mockito.verify(mediaDao, Mockito.never()).clearFaceClusterId(Mockito.anyList())
        } finally {
            AiAnalysisPreferencesRuntime.update(previousPrefs)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `FaceStage with failing w600k_r50 InsightFaceProvider inserts zero all-zero embeddings and preserves existing faces`() = runBlocking {
        val previousPrefs = AiAnalysisPreferencesRuntime.current
        AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences(skipNonPhotoFaceDetection = false))
        val tempDir = Files.createTempDirectory("insightface_rec_stage_test").toFile()
        try {
            val photoPath = File(tempDir, "portrait.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath
            val mediaDao = Mockito.mock(MediaDao::class.java)
            val faceDao = Mockito.mock(FaceDao::class.java)
            val faceClusterDao = Mockito.mock(FaceClusterDao::class.java)

            val stride = 32
            val n = (InsightFaceProvider.DET_INPUT_SIZE / stride) * (InsightFaceProvider.DET_INPUT_SIZE / stride) * 2
            val scores = Array(n) { floatArrayOf(0.01f) }.also { it[10] = floatArrayOf(0.95f) }
            val bboxes = Array(n) { floatArrayOf(0f, 0f, 0f, 0f) }.also { it[10] = floatArrayOf(1f, 0f, 1f, 2f) }
            val detOutputs = linkedMapOf(
                "scores" to mockOnnxValue(scores),
                "bboxes" to mockOnnxValue(bboxes),
            )

            val detHandle = object : InsightFaceProvider.OnnxSessionHandle {
                override val inputNames: Set<String> = setOf("input.1")
                override fun createFloatTensor(buffer: FloatBuffer, shape: LongArray): AutoCloseable = AutoCloseable {}
                override fun run(inputName: String, tensor: AutoCloseable): InsightFaceProvider.OnnxRunResult =
                    object : InsightFaceProvider.OnnxRunResult {
                        override val outputs: Map<String, OnnxValue> = detOutputs
                        override val firstOutputValue: Any? = null
                        override fun close() = Unit
                    }
            }

            val modelManager = StubModelManager(
                ensureHandler = { modelId ->
                    if (modelId == InsightFaceProvider.REC_MODEL_ID) {
                        Result.failure(IllegalStateException("模型文件不存在: w600k_r50.onnx"))
                    } else {
                        Result.success(File("/tmp/$modelId.onnx"))
                    }
                },
            )
            val provider = InsightFaceProvider(
                modelManager = modelManager,
                context = Mockito.mock(Context::class.java),
                bitmapDecoder = { mockBitmap(640, 640) },
                sessionRunner = object : InsightFaceProvider.OnnxSessionRunner {
                    override suspend fun <T> withSession(
                        modelId: String,
                        block: (InsightFaceProvider.OnnxSessionHandle) -> T,
                    ): T = block(detHandle)
                },
                faceCropper = { _, _ -> mockBitmap(112, 112) },
            )

            val stage = FaceStage(provider, mediaDao, faceDao, faceClusterDao)
            val result = stage.executeEnhanced(listOf(photoPath)) { _, _, _, _ -> }

            assertEquals(0, result.successCount)
            assertEquals(1, result.failedCount)
            assertEquals(setOf(photoPath), result.failedPaths)
            Mockito.verify(faceDao, Mockito.never()).deleteByFilePaths(Mockito.anyList())
            Mockito.verify(faceDao, Mockito.never()).insertFaces(Mockito.anyList())
            Mockito.verify(mediaDao, Mockito.never()).clearFaceClusterId(Mockito.anyList())
        } finally {
            AiAnalysisPreferencesRuntime.update(previousPrefs)
            tempDir.deleteRecursively()
        }
    }
}
