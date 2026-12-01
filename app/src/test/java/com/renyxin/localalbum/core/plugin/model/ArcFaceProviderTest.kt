package com.renyxin.localalbum.core.plugin.model

import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileNotFoundException
import java.nio.FloatBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt

class ArcFaceProviderTest {

    private class FakeTensor : AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private class FakeRunResult(
        override val hasOutput: Boolean = true,
        override val firstOutputValue: Any? = null,
    ) : ArcFaceProvider.RunResult {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private class FakeSessionHandle(
        override val inputNames: Set<String> = setOf("input"),
        private val onRun: (String, AutoCloseable) -> FakeRunResult,
    ) : ArcFaceProvider.SessionHandle {
        val tensors = CopyOnWriteArrayList<FakeTensor>()
        val results = CopyOnWriteArrayList<FakeRunResult>()

        override fun createFloatTensor(buffer: FloatBuffer, shape: LongArray): AutoCloseable =
            FakeTensor().also { tensors += it }

        override fun run(inputName: String, tensor: AutoCloseable): ArcFaceProvider.RunResult =
            onRun(inputName, tensor).also { results += it }
    }

    private class TrackingModelManager(
        private val ensureHandler: suspend (String) -> Result<File> = { Result.success(File("/tmp/$it.onnx")) },
    ) : ModelManager {
        val events = CopyOnWriteArrayList<String>()
        val registeredConsumerIds = CopyOnWriteArrayList<String>()
        val unregisteredConsumerIds = CopyOnWriteArrayList<String>()
        val evictedModels = CopyOnWriteArrayList<String>()

        override fun registerModel(descriptor: ModelManager.ModelDescriptor) = Unit

        override suspend fun ensureModelReady(modelId: String): Result<File> {
            events += "ensure:$modelId"
            return ensureHandler(modelId)
        }

        @Deprecated("Deprecated in interface")
        override fun getInterpreter(modelId: String): Interpreter? = null
        override suspend fun <T> withInterpreter(modelId: String, block: (Interpreter) -> T): T = error("Unused")
        @Deprecated("Deprecated in interface")
        override fun getOnnxSession(modelId: String): OrtSession? = null
        override suspend fun <T> withOnnxSession(modelId: String, block: (OrtSession) -> T): T = error("Use SessionRunner in JVM test")

        override suspend fun runInference(
            modelId: String,
            inputs: Map<String, Any>,
            outputNames: List<String>,
        ): Map<String, Any> = emptyMap()

        override fun getModelState(modelId: String): StateFlow<ModelManager.ModelState> =
            MutableStateFlow(ModelManager.ModelState(modelId, ModelManager.ModelStatus.LOADED))

        override fun getAllModelStates(): StateFlow<List<ModelManager.ModelState>> =
            MutableStateFlow(emptyList())

        override fun evictModel(modelId: String) = Unit

        override fun evictModelIfUnused(modelId: String): Boolean {
            evictedModels += modelId
            events += "evict:$modelId"
            return true
        }

        override fun evictUnusedModels() = Unit
        override fun getTotalMemoryFootprint(): Long = 0L

        override fun registerConsumer(modelId: String, consumerId: String) {
            registeredConsumerIds += consumerId
            events += "reg:$modelId"
        }

        override fun unregisterConsumer(modelId: String, consumerId: String) {
            unregisteredConsumerIds += consumerId
            events += "unreg:$modelId"
        }

        override fun getRegisteredModelIds(): List<String> = emptyList()
        override suspend fun copyBundledModels(): Int = 0
        override suspend fun prepareBundledModels(modelIds: Collection<String>): Int = 0
    }

    private fun mockCrop(
        w: Int = ArcFaceProvider.INPUT_SIZE,
        h: Int = ArcFaceProvider.INPUT_SIZE,
        recycled: Boolean = false,
    ): Bitmap = Mockito.mock(Bitmap::class.java) { inv ->
        when (inv.method.name) {
            "getWidth" -> w
            "getHeight" -> h
            "isRecycled" -> recycled
            else -> null
        }
    }

    @Test
    fun `consumer is registered before ensureModelReady and unregistered in finally on load failure with cause`() = runBlocking {
        val missingCause = FileNotFoundException("模型文件不存在: w600k_r50.onnx")
        val modelManager = TrackingModelManager(ensureHandler = { Result.failure(missingCause) })
        val provider = ArcFaceProvider(
            modelManager = modelManager,
            context = Mockito.mock(Context::class.java),
            sessionRunner = object : ArcFaceProvider.SessionRunner {
                override suspend fun <T> withSession(modelId: String, block: (ArcFaceProvider.SessionHandle) -> T): T =
                    error("Session must not open when ensureModelReady fails")
            },
        )

        var caught: Throwable? = null
        try {
            provider.embed(mockCrop())
            fail("Expected IllegalStateException on model load failure")
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue(caught is IllegalStateException)
        assertTrue(
            "Expected missingCause in exception cause chain",
            generateSequence(caught) { it.cause }.any { it === missingCause },
        )
        assertEquals(
            listOf(
                "reg:${ArcFaceProvider.MODEL_ID}",
                "ensure:${ArcFaceProvider.MODEL_ID}",
                "unreg:${ArcFaceProvider.MODEL_ID}",
            ),
            modelManager.events.toList(),
        )
        assertEquals(modelManager.registeredConsumerIds.toList(), modelManager.unregisteredConsumerIds.toList())
    }

    @Test
    fun `concurrent embed calls use distinct consumerIds and close tensor and result via nested use`() = runBlocking {
        val rawVec = FloatArray(ArcFaceProvider.EMBEDDING_DIM) { if (it == 0) 3f else if (it == 1) 4f else 0f }
        val handle = FakeSessionHandle(
            inputNames = setOf("input"),
            onRun = { _, _ -> FakeRunResult(hasOutput = true, firstOutputValue = arrayOf(rawVec)) },
        )

        val modelManager = TrackingModelManager(
            ensureHandler = {
                delay(15)
                Result.success(File("/tmp/w600k_r50.onnx"))
            },
        )
        val provider = ArcFaceProvider(
            modelManager = modelManager,
            context = Mockito.mock(Context::class.java),
            sessionRunner = object : ArcFaceProvider.SessionRunner {
                override suspend fun <T> withSession(modelId: String, block: (ArcFaceProvider.SessionHandle) -> T): T =
                    block(handle)
            },
        )

        val d1 = async { provider.embed(mockCrop()) }
        val d2 = async { provider.embed(mockCrop()) }
        val emb1 = d1.await()
        val emb2 = d2.await()

        assertNotNull(emb1)
        assertNotNull(emb2)
        assertEquals(0.6f, emb1!![0], 1e-5f)
        assertEquals(0.8f, emb1[1], 1e-5f)
        assertEquals(2, modelManager.registeredConsumerIds.size)
        assertNotEquals(modelManager.registeredConsumerIds[0], modelManager.registeredConsumerIds[1])
        assertEquals(modelManager.registeredConsumerIds.toSet(), modelManager.unregisteredConsumerIds.toSet())
        assertEquals(2, handle.tensors.size)
        assertEquals(2, handle.results.size)
        assertTrue(handle.tensors.all { it.closed })
        assertTrue(handle.results.all { it.closed })
    }

    @Test
    fun `CancellationException and ONNX runtime exception propagate and close tensor`() = runBlocking {
        val handle = FakeSessionHandle(
            inputNames = setOf("input"),
            onRun = { _, _ -> throw RuntimeException("ort failure") },
        )
        val modelManager = TrackingModelManager()
        val provider = ArcFaceProvider(
            modelManager = modelManager,
            context = Mockito.mock(Context::class.java),
            sessionRunner = object : ArcFaceProvider.SessionRunner {
                override suspend fun <T> withSession(modelId: String, block: (ArcFaceProvider.SessionHandle) -> T): T =
                    block(handle)
            },
        )

        try {
            provider.embed(mockCrop())
            fail("Expected ONNX exception to propagate")
        } catch (e: RuntimeException) {
            assertEquals("ort failure", e.message)
        }
        assertEquals(1, handle.tensors.size)
        assertTrue("Tensor must be closed when session.run throws", handle.tensors.single().closed)
        assertEquals(modelManager.registeredConsumerIds.toList(), modelManager.unregisteredConsumerIds.toList())

        val cancelManager = TrackingModelManager(ensureHandler = { throw CancellationException("cancelled") })
        val cancelProvider = ArcFaceProvider(
            modelManager = cancelManager,
            context = Mockito.mock(Context::class.java),
            sessionRunner = object : ArcFaceProvider.SessionRunner {
                override suspend fun <T> withSession(modelId: String, block: (ArcFaceProvider.SessionHandle) -> T): T =
                    error("Unused")
            },
        )
        try {
            cancelProvider.embed(mockCrop())
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(cancelManager.registeredConsumerIds.toList(), cancelManager.unregisteredConsumerIds.toList())
    }

    @Test
    fun `recycled or zero-sized crop returns null without touching modelManager and release evicts MODEL_ID`() = runBlocking {
        val modelManager = TrackingModelManager()
        val provider = ArcFaceProvider(
            modelManager = modelManager,
            context = Mockito.mock(Context::class.java),
            sessionRunner = object : ArcFaceProvider.SessionRunner {
                override suspend fun <T> withSession(modelId: String, block: (ArcFaceProvider.SessionHandle) -> T): T =
                    error("Unused")
            },
        )

        assertNull(provider.embed(mockCrop(112, 112, recycled = true)))
        assertNull(provider.embed(mockCrop(0, 112, recycled = false)))
        assertNull(provider.embed(mockCrop(112, 0, recycled = false)))
        assertTrue(modelManager.events.isEmpty())

        provider.release()
        assertEquals(listOf(ArcFaceProvider.MODEL_ID), modelManager.evictedModels.toList())
        assertTrue(modelManager.unregisteredConsumerIds.isEmpty())
    }

    @Test
    fun `l2NormalizeOrNull and extractEmbeddingVector validate 1D 2D zero and non-finite vectors`() {
        val valid512 = FloatArray(ArcFaceProvider.EMBEDDING_DIM) { (it + 1).toFloat() }
        val normalized = requireNotNull(ArcFaceProvider.l2NormalizeOrNull(valid512.copyOf()))
        val norm = sqrt(normalized.sumOf { (it * it).toDouble() })
        assertEquals(1.0, norm, 1e-5)

        assertNull(ArcFaceProvider.l2NormalizeOrNull(floatArrayOf()))
        assertNull(ArcFaceProvider.l2NormalizeOrNull(FloatArray(ArcFaceProvider.EMBEDDING_DIM) { 0f }))
        assertNull(ArcFaceProvider.l2NormalizeOrNull(floatArrayOf(Float.NaN, 1f)))
        assertNull(ArcFaceProvider.l2NormalizeOrNull(floatArrayOf(Float.POSITIVE_INFINITY, 1f)))

        val extracted1D = requireNotNull(ArcFaceProvider.extractEmbeddingVector(valid512))
        val extracted2D = requireNotNull(ArcFaceProvider.extractEmbeddingVector(arrayOf(valid512)))
        assertEquals(ArcFaceProvider.EMBEDDING_DIM, extracted1D.size)
        assertEquals(ArcFaceProvider.EMBEDDING_DIM, extracted2D.size)
        assertTrue(extracted1D !== valid512)
        assertTrue(extracted2D !== valid512)
        assertNull(ArcFaceProvider.extractEmbeddingVector(FloatArray(128) { 1f }))
    }

    @Test
    fun `wrong-shape null all-zero and NaN ONNX outputs throw IllegalStateException out of withSession and close resources`() = runBlocking {
        val valid512 = FloatArray(ArcFaceProvider.EMBEDDING_DIM) { 1f }
        val cases = listOf<Pair<String, Any?>>(
            "wrong-shape-1x128" to arrayOf(FloatArray(128) { 1f }),
            "wrong-shape-2x512" to arrayOf(valid512.copyOf(), valid512.copyOf()),
            "null-output-value" to null,
            "all-zero-1x512" to arrayOf(FloatArray(ArcFaceProvider.EMBEDDING_DIM) { 0f }),
            "nan-1x512" to arrayOf(FloatArray(ArcFaceProvider.EMBEDDING_DIM) { if (it == 0) Float.NaN else 1f }),
            "inf-1x512" to arrayOf(FloatArray(ArcFaceProvider.EMBEDDING_DIM) { if (it == 0) Float.POSITIVE_INFINITY else 1f }),
        )

        for ((label, outputValue) in cases) {
            val handle = FakeSessionHandle(
                inputNames = setOf("input"),
                onRun = { _, _ -> FakeRunResult(hasOutput = true, firstOutputValue = outputValue) },
            )
            val runnerExceptions = CopyOnWriteArrayList<Pair<String, Throwable>>()
            val modelManager = TrackingModelManager()
            val provider = ArcFaceProvider(
                modelManager = modelManager,
                context = Mockito.mock(Context::class.java),
                sessionRunner = object : ArcFaceProvider.SessionRunner {
                    override suspend fun <T> withSession(
                        modelId: String,
                        block: (ArcFaceProvider.SessionHandle) -> T,
                    ): T {
                        return try {
                            block(handle)
                        } catch (t: Throwable) {
                            runnerExceptions += modelId to t
                            throw t
                        }
                    }
                },
            )

            try {
                provider.embed(mockCrop())
                fail("Expected $label output to throw IllegalStateException")
            } catch (_: IllegalStateException) {
                // expected
            }

            assertEquals("Expected 1 tensor for $label", 1, handle.tensors.size)
            assertEquals("Expected 1 result for $label", 1, handle.results.size)
            assertTrue("Tensor must close on $label", handle.tensors.single().closed)
            assertTrue("Result must close on $label", handle.results.single().closed)
            assertTrue(
                "Exception for $label must escape sessionRunner.withSession to trigger NNAPI fallback",
                runnerExceptions.any { it.first == ArcFaceProvider.MODEL_ID && it.second is IllegalStateException },
            )
            assertEquals(
                "Consumer must be unregistered for $label",
                modelManager.registeredConsumerIds.toList(),
                modelManager.unregisteredConsumerIds.toList(),
            )
        }
    }
}
