package com.renyxin.localalbum.core.plugin.capability.builtin

import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.renyxin.localalbum.core.plugin.extension.FaceSwapExecutionPolicy
import com.renyxin.localalbum.core.plugin.extension.OnDemandExecutionFailureKind
import com.renyxin.localalbum.core.plugin.model.ModelManager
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

class InsightFaceProviderTest {

    private class FakeTensor : AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private class FakeRunResult(
        override val outputs: Map<String, OnnxValue> = emptyMap(),
        override val firstOutputValue: Any? = null,
    ) : InsightFaceProvider.OnnxRunResult {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private class FakeSessionHandle(
        override val inputNames: Set<String> = setOf("input.1"),
        private val onRun: (String, AutoCloseable) -> FakeRunResult,
    ) : InsightFaceProvider.OnnxSessionHandle {
        val createdTensors = CopyOnWriteArrayList<FakeTensor>()
        val createdResults = CopyOnWriteArrayList<FakeRunResult>()

        override fun createFloatTensor(buffer: FloatBuffer, shape: LongArray): AutoCloseable {
            return FakeTensor().also { createdTensors += it }
        }

        override fun run(inputName: String, tensor: AutoCloseable): InsightFaceProvider.OnnxRunResult {
            return onRun(inputName, tensor).also { createdResults += it }
        }
    }

    private class FakeSessionRunner(
        private val handleProvider: (String) -> InsightFaceProvider.OnnxSessionHandle,
    ) : InsightFaceProvider.OnnxSessionRunner {
        val thrownExceptions = CopyOnWriteArrayList<Pair<String, Throwable>>()

        override suspend fun <T> withSession(
            modelId: String,
            block: (InsightFaceProvider.OnnxSessionHandle) -> T,
        ): T {
            return try {
                block(handleProvider(modelId))
            } catch (t: Throwable) {
                thrownExceptions += modelId to t
                throw t
            }
        }
    }

    private class FakeModelManager(
        private val ensureHandler: suspend (String) -> Result<File> = { Result.success(File("/tmp/$it.onnx")) },
    ) : ModelManager {
        val registeredConsumers = CopyOnWriteArrayList<Pair<String, String>>()
        val unregisteredConsumers = CopyOnWriteArrayList<Pair<String, String>>()
        val evictedIfUnused = CopyOnWriteArrayList<String>()
        val registeredDescriptors = CopyOnWriteArrayList<ModelManager.ModelDescriptor>()

        override fun registerModel(descriptor: ModelManager.ModelDescriptor) {
            registeredDescriptors += descriptor
        }

        override suspend fun ensureModelReady(modelId: String): Result<File> = ensureHandler(modelId)

        @Deprecated("Deprecated in interface")
        override fun getInterpreter(modelId: String): Interpreter? = null

        override suspend fun <T> withInterpreter(modelId: String, block: (Interpreter) -> T): T =
            error("Not used")

        @Deprecated("Deprecated in interface")
        override fun getOnnxSession(modelId: String): OrtSession? = null

        override suspend fun <T> withOnnxSession(modelId: String, block: (OrtSession) -> T): T =
            error("Use FakeSessionRunner in pure-JVM tests")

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
            evictedIfUnused += modelId
            return true
        }

        override fun evictUnusedModels() = Unit
        override fun getTotalMemoryFootprint(): Long = 0L

        override fun registerConsumer(modelId: String, consumerId: String) {
            registeredConsumers += modelId to consumerId
        }

        override fun unregisterConsumer(modelId: String, consumerId: String) {
            unregisteredConsumers += modelId to consumerId
        }

        override fun getRegisteredModelIds(): List<String> = registeredDescriptors.map { it.modelId }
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

    private fun makeScrfdStrideOutputs(
        stride: Int = 32,
        anchorIndex: Int = 10,
        score: Float = 0.95f,
        bbox: FloatArray = floatArrayOf(1f, 1f, 2f, 2f),
        kps: FloatArray? = floatArrayOf(-0.5f, -0.5f, 0.5f, -0.5f, 0f, 0f, -0.4f, 0.5f, 0.4f, 0.5f),
    ): Map<String, OnnxValue> {
        val cells = InsightFaceProvider.DET_INPUT_SIZE / stride
        val n = cells * cells * 2
        val scores = Array(n) { floatArrayOf(0.01f) }
        val bboxes = Array(n) { floatArrayOf(0f, 0f, 0f, 0f) }
        val kpsArr = Array(n) { FloatArray(10) }
        scores[anchorIndex] = floatArrayOf(score)
        bboxes[anchorIndex] = bbox
        if (kps != null) {
            kpsArr[anchorIndex] = kps
        }
        return linkedMapOf(
            "scores_$stride" to mockOnnxValue(scores),
            "bboxes_$stride" to mockOnnxValue(bboxes),
            "kps_$stride" to mockOnnxValue(kpsArr),
        )
    }

    private fun createRectF(left: Float, top: Float, right: Float, bottom: Float): RectF =
        RectF().apply {
            this.left = left
            this.top = top
            this.right = right
            this.bottom = bottom
        }

    @Test
    fun `det_10g ensureModelReady failure throws with original cause unregisters det and never registers rec`() = runBlocking {
        val missingCause = FileNotFoundException("模型文件不存在: det_10g.onnx")
        val modelManager = FakeModelManager(
            ensureHandler = { modelId ->
                if (modelId == InsightFaceProvider.DET_MODEL_ID) Result.failure(missingCause)
                else Result.success(File("/tmp/$modelId.onnx"))
            },
        )
        val provider = InsightFaceProvider(
            modelManager = modelManager,
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = { mockBitmap(640, 640) },
            sessionRunner = FakeSessionRunner { error("session should not open") },
            faceCropper = { _, _ -> mockBitmap(112, 112) },
        )

        var caught: Throwable? = null
        try {
            provider.detectFacesWithSource(File("/tmp/photo.jpg"))
            fail("Expected det_10g load failure to throw")
        } catch (t: Throwable) {
            caught = t
        }

        assertNotNull(caught)
        assertTrue(caught is IllegalStateException)
        assertTrue(
            "Expected missingCause in exception cause chain",
            generateSequence(caught) { it.cause }.any { it === missingCause },
        )
        val classified = FaceSwapExecutionPolicy.operationalFailure(caught!!)
        assertEquals(OnDemandExecutionFailureKind.MODEL_ASSET_MISSING, classified.kind)

        assertEquals(1, modelManager.registeredConsumers.size)
        assertEquals(InsightFaceProvider.DET_MODEL_ID, modelManager.registeredConsumers.single().first)
        assertEquals(modelManager.registeredConsumers.toList(), modelManager.unregisteredConsumers.toList())
        assertTrue(modelManager.registeredConsumers.none { it.first == InsightFaceProvider.REC_MODEL_ID })
    }

    @Test
    fun `det_10g ONNX inference exception propagates closes tensor and unregisters det consumer`() = runBlocking {
        val detHandle = FakeSessionHandle(
            inputNames = setOf("input.1"),
            onRun = { _, _ -> throw RuntimeException("ORT det boom") },
        )
        val runner = FakeSessionRunner { detHandle }
        val modelManager = FakeModelManager()
        val provider = InsightFaceProvider(
            modelManager = modelManager,
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = { mockBitmap(640, 640) },
            sessionRunner = runner,
            faceCropper = { _, _ -> mockBitmap(112, 112) },
        )

        try {
            provider.detectFacesWithSource(File("/tmp/photo.jpg"))
            fail("Expected det inference failure to propagate")
        } catch (e: RuntimeException) {
            assertEquals("ORT det boom", e.message)
        }

        assertEquals(1, detHandle.createdTensors.size)
        assertTrue("DET tensor must be closed in finally on run exception", detHandle.createdTensors.single().closed)
        assertEquals(1, runner.thrownExceptions.size)
        assertEquals(InsightFaceProvider.DET_MODEL_ID, runner.thrownExceptions.single().first)
        assertEquals(modelManager.registeredConsumers.toList(), modelManager.unregisteredConsumers.toList())
    }

    @Test
    fun `w600k_r50 ensureModelReady failure throws never emits zero vector and unregisters both consumers`() = runBlocking {
        val detHandle = FakeSessionHandle(
            inputNames = setOf("input.1"),
            onRun = { _, _ -> FakeRunResult(outputs = makeScrfdStrideOutputs()) },
        )
        val recCause = IllegalStateException("模型文件不存在: w600k_r50.onnx")
        val modelManager = FakeModelManager(
            ensureHandler = { modelId ->
                if (modelId == InsightFaceProvider.REC_MODEL_ID) Result.failure(recCause)
                else Result.success(File("/tmp/$modelId.onnx"))
            },
        )
        val provider = InsightFaceProvider(
            modelManager = modelManager,
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = { mockBitmap(640, 640) },
            sessionRunner = FakeSessionRunner { detHandle },
            faceCropper = { _, _ -> mockBitmap(112, 112) },
        )

        var caught: Throwable? = null
        try {
            provider.detectFacesWithSource(File("/tmp/photo.jpg"))
            fail("Expected w600k_r50 load failure to throw")
        } catch (t: Throwable) {
            caught = t
        }

        assertNotNull(caught)
        assertTrue(caught is IllegalStateException)
        assertTrue(
            "Expected recCause in exception cause chain",
            generateSequence(caught) { it.cause }.any { it === recCause },
        )
        assertEquals(
            OnDemandExecutionFailureKind.MODEL_ASSET_MISSING,
            FaceSwapExecutionPolicy.operationalFailure(caught!!).kind,
        )
        assertTrue(detHandle.createdTensors.single().closed)
        assertTrue(detHandle.createdResults.single().closed)

        val regModels = modelManager.registeredConsumers.map { it.first }
        val unregModels = modelManager.unregisteredConsumers.map { it.first }
        assertEquals(listOf(InsightFaceProvider.DET_MODEL_ID, InsightFaceProvider.REC_MODEL_ID), regModels)
        assertEquals(listOf(InsightFaceProvider.REC_MODEL_ID, InsightFaceProvider.DET_MODEL_ID), unregModels)
    }

    @Test
    fun `w600k_r50 inference exception zero vector and NaN output propagate out of withSession for NNAPI circuit breaker`() = runBlocking {
        val cases = listOf<Pair<String, Any?>>(
            "all-zero" to arrayOf(FloatArray(InsightFaceProvider.EMBEDDING_DIM) { 0f }),
            "nan" to arrayOf(FloatArray(InsightFaceProvider.EMBEDDING_DIM) { if (it == 0) Float.NaN else 1f }),
            "wrong-shape" to arrayOf(FloatArray(128) { 1f }),
            "empty" to null,
        )

        for ((label, recOutputValue) in cases) {
            val detHandle = FakeSessionHandle(
                inputNames = setOf("det_in"),
                onRun = { _, _ -> FakeRunResult(outputs = makeScrfdStrideOutputs()) },
            )
            val recHandle = FakeSessionHandle(
                inputNames = setOf("rec_in"),
                onRun = { _, _ -> FakeRunResult(firstOutputValue = recOutputValue) },
            )
            val runner = FakeSessionRunner { id ->
                if (id == InsightFaceProvider.DET_MODEL_ID) detHandle else recHandle
            }
            val modelManager = FakeModelManager()
            val provider = InsightFaceProvider(
                modelManager = modelManager,
                context = Mockito.mock(Context::class.java),
                bitmapDecoder = { mockBitmap(640, 640) },
                sessionRunner = runner,
                faceCropper = { _, _ -> mockBitmap(112, 112) },
            )

            try {
                provider.detectFacesWithSource(File("/tmp/$label.jpg"))
                fail("Expected $label output to throw out of withSession")
            } catch (_: IllegalStateException) {
                // expected
            }

            assertTrue("REC tensor must close in finally for $label", recHandle.createdTensors.single().closed)
            assertTrue("REC result must close in finally for $label", recHandle.createdResults.single().closed)
            assertTrue(
                "Exception for $label must propagate through withSession(REC_MODEL_ID) to trip NNAPI fallback",
                runner.thrownExceptions.any { it.first == InsightFaceProvider.REC_MODEL_ID },
            )
            assertEquals(modelManager.registeredConsumers.size, modelManager.unregisteredConsumers.size)
        }
    }

    @Test
    fun `concurrent detectFacesWithSource calls use distinct AtomicLong consumerIds`() = runBlocking {
        val modelManager = FakeModelManager(
            ensureHandler = {
                delay(20)
                Result.failure(IllegalStateException("stop early"))
            },
        )
        val provider = InsightFaceProvider(
            modelManager = modelManager,
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = { mockBitmap(640, 640) },
            sessionRunner = FakeSessionRunner { error("unused") },
            faceCropper = { _, _ -> mockBitmap(112, 112) },
        )

        val d1 = async { runCatching { provider.detectFacesWithSource(File("/tmp/a.jpg")) } }
        val d2 = async { runCatching { provider.detectFacesWithSource(File("/tmp/b.jpg")) } }
        d1.await()
        d2.await()

        val consumerIds = modelManager.registeredConsumers.map { it.second }
        assertEquals(2, consumerIds.size)
        assertNotEquals(consumerIds[0], consumerIds[1])
        assertEquals(consumerIds.toSet(), modelManager.unregisteredConsumers.map { it.second }.toSet())
    }

    @Test
    fun `release evicts REC and DET models via evictModelIfUnused`() = runBlocking {
        val modelManager = FakeModelManager()
        val provider = InsightFaceProvider(
            modelManager = modelManager,
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = { null },
            sessionRunner = FakeSessionRunner { error("unused") },
            faceCropper = { _, _ -> null },
        )

        provider.release()

        assertEquals(
            listOf(InsightFaceProvider.REC_MODEL_ID, InsightFaceProvider.DET_MODEL_ID),
            modelManager.evictedIfUnused.toList(),
        )
    }

    @Test
    fun `scrfdDecode handles letterbox coordinates valid zero-face images schema mismatch and NaN rejection`() {
        val provider = InsightFaceProvider(
            modelManager = FakeModelManager(),
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = { null },
            sessionRunner = FakeSessionRunner { error("unused") },
            faceCropper = { _, _ -> null },
        )

        // 1. Landscape 1000x500 -> scale = 0.64, anchor stride 32, anchorIndex 10 -> pos=5 -> col=5, row=0 -> cx=160, cy=0
        val outputs = makeScrfdStrideOutputs(
            stride = 32,
            anchorIndex = 10,
            score = 0.9f,
            bbox = floatArrayOf(1f, 0f, 1f, 2f),
        )
        val landscapeFaces = provider.scrfdDecode(outputs, scale = 0.64f, imgW = 1000, imgH = 500)
        assertEquals(1, landscapeFaces.size)
        val box = landscapeFaces.single().box
        assertEquals(0.2f, box.left, 1e-4f)
        assertEquals(0.0f, box.top, 1e-4f)
        assertEquals(0.3f, box.right, 1e-4f)
        assertEquals(0.2f, box.bottom, 1e-4f)
        assertNotNull(landscapeFaces.single().landmarks)

        // 2. Valid 0-face image (matchedStrides > 0, all scores < 0.5) returns emptyList cleanly
        val emptyFaceOutputs = makeScrfdStrideOutputs(stride = 32, anchorIndex = 10, score = 0.1f)
        assertTrue(provider.scrfdDecode(emptyFaceOutputs, scale = 1f, imgW = 640, imgH = 640).isEmpty())

        // 3. Schema mismatch (matchedStrides == 0) throws IllegalStateException
        val bogusOutputs = mapOf("wrong" to mockOnnxValue(Array(7) { floatArrayOf(0.99f) }))
        var threwSchema = false
        try {
            provider.scrfdDecode(bogusOutputs, scale = 1f, imgW = 640, imgH = 640)
        } catch (_: IllegalStateException) {
            threwSchema = true
        }
        assertTrue("Expected schema mismatch to throw IllegalStateException", threwSchema)

        // 4. NaN score and NaN bbox are rejected; NaN landmarks degrade landmarks to null without poisoning box
        val nanScoreOut = makeScrfdStrideOutputs(stride = 32, anchorIndex = 10, score = Float.NaN)
        assertTrue(provider.scrfdDecode(nanScoreOut, scale = 1f, imgW = 640, imgH = 640).isEmpty())

        val nanBboxOut = makeScrfdStrideOutputs(
            stride = 32,
            anchorIndex = 10,
            score = 0.99f,
            bbox = floatArrayOf(Float.NaN, 1f, 2f, 2f),
        )
        assertTrue(provider.scrfdDecode(nanBboxOut, scale = 1f, imgW = 640, imgH = 640).isEmpty())

        val nanKpsOut = makeScrfdStrideOutputs(
            stride = 32,
            anchorIndex = 10,
            score = 0.99f,
            bbox = floatArrayOf(1f, 0f, 1f, 2f),
            kps = floatArrayOf(Float.NaN, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
        )
        val nanKpsFaces = provider.scrfdDecode(nanKpsOut, scale = 1f, imgW = 640, imgH = 640)
        assertEquals(1, nanKpsFaces.size)
        assertNull(nanKpsFaces.single().landmarks)
    }

    @Test
    fun `nms asSingleEmbedding asRows l2Normalize and cropFace guards behave strictly`() {
        val provider = InsightFaceProvider(
            modelManager = FakeModelManager(),
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = { null },
            sessionRunner = FakeSessionRunner { error("unused") },
            faceCropper = { _, _ -> null },
        )

        val detections = listOf(
            InsightFaceProvider.ScrfdDetection(createRectF(0.1f, 0.1f, 0.5f, 0.5f), 0.95f, null),
            InsightFaceProvider.ScrfdDetection(createRectF(0.11f, 0.11f, 0.51f, 0.51f), 0.80f, null),
            InsightFaceProvider.ScrfdDetection(createRectF(0.6f, 0.6f, 0.9f, 0.9f), 0.85f, null),
        )
        val kept = provider.nms(detections)
        assertEquals(2, kept.size)
        assertEquals(0.95f, kept[0].score, 1e-5f)
        assertEquals(0.85f, kept[1].score, 1e-5f)

        val valid512 = FloatArray(InsightFaceProvider.EMBEDDING_DIM) { 1f }
        assertNotNull(provider.asSingleEmbedding(valid512))
        assertNotNull(provider.asSingleEmbedding(arrayOf(valid512)))
        assertNull(provider.asSingleEmbedding(FloatArray(128) { 1f }))
        assertNull(provider.asSingleEmbedding(arrayOf(valid512, valid512)))

        assertNotNull(provider.asRows(arrayOf(floatArrayOf(1f, 2f), floatArrayOf(3f, 4f))))
        assertNotNull(provider.asRows(arrayOf(arrayOf(floatArrayOf(1f, 2f)))))
        assertNull(provider.asRows(arrayOf(floatArrayOf(1f, 2f), floatArrayOf(3f))))

        val normed = provider.l2Normalize(floatArrayOf(3f, 4f))
        val norm = sqrt(normed.sumOf { (it * it).toDouble() })
        assertEquals(1.0, norm, 1e-5)
        assertEquals(0.6f, normed[0], 1e-5f)
        assertEquals(0.8f, normed[1], 1e-5f)

        for (bad in listOf(floatArrayOf(), floatArrayOf(0f, 0f), floatArrayOf(Float.NaN, 1f), floatArrayOf(Float.POSITIVE_INFINITY, 1f))) {
            var threw = false
            try {
                provider.l2Normalize(bad)
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("Expected l2Normalize to throw on invalid vector", threw)
        }

        assertNull(InsightFaceProvider.cropFace(mockBitmap(0, 100), createRectF(0.1f, 0.1f, 0.5f, 0.5f)))
        assertNull(InsightFaceProvider.cropFace(mockBitmap(100, 0), createRectF(0.1f, 0.1f, 0.5f, 0.5f)))
    }

    @Test
    fun `scrfdDecode handles null OnnxValue getValue safely without NullPointerException`() {
        val provider = InsightFaceProvider(
            modelManager = FakeModelManager(),
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = { null },
            sessionRunner = FakeSessionRunner { error("unused") },
            faceCropper = { _, _ -> null },
        )

        assertNull(provider.asRows(null))
        assertNull(provider.asSingleEmbedding(null))

        // 1. Auxiliary null OnnxValue alongside valid stride tensors must be skipped without NPE
        val mixedOutputs = LinkedHashMap<String, OnnxValue>().apply {
            put("extra_null_tensor", mockOnnxValue(null))
            putAll(makeScrfdStrideOutputs(stride = 32, anchorIndex = 10, score = 0.95f))
        }
        val faces = provider.scrfdDecode(mixedOutputs, scale = 1f, imgW = 640, imgH = 640)
        assertEquals(1, faces.size)

        // 2. All-null OnnxValue outputs must throw IllegalStateException (never NullPointerException)
        val allNullOutputs = linkedMapOf(
            "t0" to mockOnnxValue(null),
            "t1" to mockOnnxValue(null),
        )
        var caught: Throwable? = null
        try {
            provider.scrfdDecode(allNullOutputs, scale = 1f, imgW = 640, imgH = 640)
            fail("Expected IllegalStateException when all SCRFD outputs return null")
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue(
            "Expected IllegalStateException instead of ${caught?.javaClass?.name}",
            caught is IllegalStateException,
        )
    }

    @Test
    fun `detectFacesHighRes uses dedicated highResBitmapDecoder while batch detectFaces keeps default decoder`() = runBlocking {
        var batchDecodeCalls = 0
        var highResDecodeCalls = 0
        val provider = InsightFaceProvider(
            modelManager = FakeModelManager(),
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = {
                batchDecodeCalls++
                null
            },
            sessionRunner = FakeSessionRunner { error("unused when decoder returns null") },
            faceCropper = { _, _ -> null },
            highResBitmapDecoder = {
                highResDecodeCalls++
                null
            },
        )

        val file = File("/tmp/portrait.jpg")
        assertTrue(provider.detectFaces(file).isEmpty())
        assertEquals(1, batchDecodeCalls)
        assertEquals(0, highResDecodeCalls)

        assertTrue(provider.detectFacesHighRes(file).isEmpty())
        assertEquals(1, batchDecodeCalls)
        assertEquals(1, highResDecodeCalls)
    }

    @Test
    fun `scrfdDecode uses exact scaleX and scaleY to eliminate letterbox truncation drift`() {
        val provider = InsightFaceProvider(
            modelManager = FakeModelManager(),
            context = Mockito.mock(Context::class.java),
            bitmapDecoder = { null },
            sessionRunner = FakeSessionRunner { error("unused") },
            faceCropper = { _, _ -> null },
        )
        // Simulate 755x1007 image letterboxed into 640x640 -> scaledW = 479, scaledH = 640
        // anchorIndex = 10 -> pos = 5 -> cx = 5 * 32 = 160, cy = 0; kp x = cx + 0 = 160
        val imgW = 755
        val imgH = 1007
        val scale = 640f / imgH
        val scaledW = (imgW * scale).toInt() // 479 (vs 479.84 float)
        val actualScaleX = scaledW.toFloat() / imgW
        val actualScaleY = 640f / imgH

        val outputs = makeScrfdStrideOutputs(
            stride = 32,
            anchorIndex = 10,
            score = 0.95f,
            bbox = floatArrayOf(1f, 0f, 1f, 1f),
            kps = floatArrayOf(0f, 1f, 1f, 1f, 0.5f, 1.5f, 0.2f, 2f, 0.8f, 2f),
        )
        val faces = provider.scrfdDecode(outputs, scale, imgW, imgH, actualScaleX, actualScaleY)
        assertEquals(1, faces.size)
        val lmk = faces.single().landmarks!!
        // Expected x0 = 160 / scaledW (exact letterbox pixel width), NOT 160 / (scale * imgW)
        assertEquals(160f / scaledW, lmk[0], 1e-5f)
        assertEquals(32f / 640f, lmk[1], 1e-5f)
    }
}
