package com.renyxin.localalbum.core.plugin

import ai.onnxruntime.OrtSession
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.ConceptEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.PaddleOCRProvider
import com.renyxin.localalbum.core.plugin.model.GLMOcrProvider
import com.renyxin.localalbum.core.plugin.model.MobileCLIPProvider
import com.renyxin.localalbum.core.plugin.model.MobileNetSceneProvider
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.core.plugin.model.ModelManagerImpl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M22ProviderFixesTest {

    private class RecordingFakeModelManager(
        private val failEnsure: Boolean = true,
    ) : ModelManager {
        val events = mutableListOf<String>()
        val registeredConsumers = mutableMapOf<String, MutableSet<String>>()
        val evictedUnused = mutableListOf<String>()

        override fun registerModel(descriptor: ModelManager.ModelDescriptor) = Unit
        override suspend fun ensureModelReady(modelId: String): Result<File> {
            events += "ensure:$modelId"
            return if (failEnsure) {
                Result.failure(IllegalStateException("forced model load failure: $modelId"))
            } else {
                Result.success(File("/tmp/$modelId"))
            }
        }
        @Deprecated("test stub")
        override fun getInterpreter(modelId: String): Interpreter? = null
        override suspend fun <T> withInterpreter(modelId: String, block: (Interpreter) -> T): T {
            throw IllegalStateException("no interpreter in fake")
        }
        @Deprecated("test stub")
        override fun getOnnxSession(modelId: String): OrtSession? = null
        override suspend fun <T> withOnnxSession(modelId: String, block: (OrtSession) -> T): T {
            throw IllegalStateException("no session in fake")
        }
        override suspend fun runInference(
            modelId: String,
            inputs: Map<String, Any>,
            outputNames: List<String>,
        ): Map<String, Any> = emptyMap()
        override fun getModelState(modelId: String): StateFlow<ModelManager.ModelState> =
            MutableStateFlow(ModelManager.ModelState(modelId, ModelManager.ModelStatus.NOT_DOWNLOADED))
        override fun getAllModelStates(): StateFlow<List<ModelManager.ModelState>> =
            MutableStateFlow(emptyList())
        override fun evictModel(modelId: String) = Unit
        override fun evictModelIfUnused(modelId: String): Boolean {
            evictedUnused += modelId
            return registeredConsumers[modelId].isNullOrEmpty()
        }
        override fun evictUnusedModels() = Unit
        override fun getTotalMemoryFootprint(): Long = 0L
        override fun registerConsumer(modelId: String, consumerId: String) {
            events += "reg:$modelId:$consumerId"
            registeredConsumers.getOrPut(modelId) { linkedSetOf() }.add(consumerId)
        }
        override fun unregisterConsumer(modelId: String, consumerId: String) {
            events += "unreg:$modelId:$consumerId"
            registeredConsumers[modelId]?.remove(consumerId)
        }
        override fun getRegisteredModelIds(): List<String> = emptyList()
        override suspend fun copyBundledModels(): Int = 0
        override suspend fun prepareBundledModels(modelIds: Collection<String>): Int = 0
    }

    @Test
    fun mobileClipTokenize_staysWithinVocabRange49408() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val provider = MobileCLIPProvider(RecordingFakeModelManager(), context)
        val tokens = provider.tokenize("a photo of sunset beach mountain document zzz_unknown_token 12345")
        assertTrue(tokens.isNotEmpty())
        assertEquals(49406, tokens.first())
        assertEquals(49407, tokens.last())
        for (id in tokens) {
            assertTrue("token ID $id must be in [0, 49407]", id in 0..49407)
        }
        // Known vocabulary tokens must be strictly inside [1, 49405], never >= 49408
        val inner = tokens.drop(1).dropLast(1)
        assertTrue(inner.all { it in 1..49405 })
    }

    @Test
    fun mobileClipRelease_evictsBothModelsIfUnused() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val mm = RecordingFakeModelManager()
        val provider = MobileCLIPProvider(mm, context)
        provider.release()
        assertTrue(MobileCLIPProvider.IMAGE_MODEL_ID in mm.evictedUnused)
        assertTrue(MobileCLIPProvider.TEXT_MODEL_ID in mm.evictedUnused)
    }

    @Test
    fun glmOcrProvider_throwsInsteadOfReturningChineseErrorSentinel_andRegistersConsumerBeforeEnsure() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val mm = RecordingFakeModelManager(failEnsure = true)
        val provider = GLMOcrProvider(mm, context)
        val dummyFile = Files.createTempFile("glm_ocr_test", ".jpg").toFile()
        try {
            try {
                provider.recognize(dummyFile)
                fail("Expected GLMOcrProvider.recognize to throw when encoder fails to load")
            } catch (e: IllegalStateException) {
                assertFalse("Error message should not leak as OCR result", e.message.isNullOrBlank())
            }
            val regIdx = mm.events.indexOfFirst { it.startsWith("reg:${GLMOcrProvider.ENCODER_MODEL_ID}:") }
            val ensureIdx = mm.events.indexOfFirst { it == "ensure:${GLMOcrProvider.ENCODER_MODEL_ID}" }
            assertTrue("Consumer must register before ensureModelReady", regIdx >= 0 && regIdx < ensureIdx)
            assertTrue(
                "Consumer must be unregistered in finally",
                mm.registeredConsumers[GLMOcrProvider.ENCODER_MODEL_ID].isNullOrEmpty(),
            )
            assertTrue(
                "Decoder consumer must be unregistered in finally",
                mm.registeredConsumers[GLMOcrProvider.DECODER_MODEL_ID].isNullOrEmpty(),
            )
        } finally {
            dummyFile.delete()
        }
    }

    @Test
    fun paddleOcrProvider_throwsOnModelUnavailable_neverReturnsErrorSentinel() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val mm = RecordingFakeModelManager(failEnsure = true)
        val provider = PaddleOCRProvider(mm, context)
        val dummyFile = Files.createTempFile("paddle_ocr_test", ".jpg").toFile()
        try {
            try {
                provider.recognize(dummyFile)
                fail("Expected PaddleOCRProvider.recognize to throw when detection model fails to load")
            } catch (e: IllegalStateException) {
                assertNotNull(e.message)
            }
        } finally {
            dummyFile.delete()
        }
    }

    @Test
    fun mobileNetSceneProvider_registersUniqueConsumerBeforeEnsureAndUnregistersOnFailure() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val mm = RecordingFakeModelManager(failEnsure = true)
        val provider = MobileNetSceneProvider(mm, context)
        val dummyFile = Files.createTempFile("mobilenet_test", ".jpg").toFile()
        try {
            provider.classify(dummyFile)
            val regIdx = mm.events.indexOfFirst { it.startsWith("reg:${MobileNetSceneProvider.MODEL_ID}:") }
            val ensureIdx = mm.events.indexOfFirst { it == "ensure:${MobileNetSceneProvider.MODEL_ID}" }
            assertTrue("Consumer must register before ensureModelReady", regIdx >= 0 && regIdx < ensureIdx)
            assertTrue(
                "Consumer must be cleaned up after classify()",
                mm.registeredConsumers[MobileNetSceneProvider.MODEL_ID].isNullOrEmpty(),
            )
        } finally {
            dummyFile.delete()
        }
    }

    @Test
    fun conceptEmbedProvider_forwardsImageContextToEmbedder() = runTest {
        val provider = ConceptEmbedProvider()
        val dummyFile = Files.createTempFile("concept_embed_test", ".jpg").toFile()
        try {
            val withoutContext = provider.embedImage(dummyFile, null)
            val withContext = provider.embedImage(
                dummyFile,
                SemanticEmbedProvider.ImageContext(
                    sceneType = "美食",
                    ocrText = "invoice receipt coffee 2026",
                    qualityScore = 0.9f,
                ),
            )
            assertNotNull(withContext)
            // Context-enriched embedding must differ from context-less embedding when OCR/scene are provided
            assertFalse(
                "ConceptEmbedProvider should forward ImageContext into SemanticEmbedder",
                withoutContext.contentEquals(withContext),
            )
        } finally {
            dummyFile.delete()
        }
    }

    @Test
    fun modelManagerImpl_evictModelIsIdempotentAndNeverDrivesFootprintNegative() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val mm = ModelManagerImpl(context, com.renyxin.localalbum.core.plugin.model.ModelDownloadManagerV2(context))
        mm.registerModel(
            ModelManager.ModelDescriptor(
                modelId = "test:dummy",
                displayName = "Dummy",
                format = com.renyxin.localalbum.core.plugin.PluginManifest.ModelFormat.ONNX,
                fileUrl = "https://example.invalid/dummy.onnx",
                inputShape = listOf(1, 3, 224, 224),
                outputShape = intArrayOf(1, 512),
                fileSizeBytes = 1024L,
                memoryFootprintBytes = 16L * 1024L * 1024L,
                runtime = ModelManager.ModelRuntime.ONNX,
            ),
        )
        // Evicting an unloaded model repeatedly must keep totalMemoryFootprint at 0 (never negative)
        mm.evictModel("test:dummy")
        mm.evictModel("test:dummy")
        assertEquals(0L, mm.getTotalMemoryFootprint())
    }
}
