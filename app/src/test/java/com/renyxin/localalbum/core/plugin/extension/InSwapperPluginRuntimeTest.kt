package com.renyxin.localalbum.core.plugin.extension

import ai.onnxruntime.OrtSession
import android.content.Context
import android.content.res.AssetManager
import com.renyxin.localalbum.core.image.RobustImageDecode
import com.renyxin.localalbum.core.plugin.PluginContext
import com.renyxin.localalbum.core.plugin.PluginInput
import com.renyxin.localalbum.core.plugin.ProgressReporter
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.model.ModelManager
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
import org.opencv.core.Point
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.hypot
import kotlin.math.sqrt

class InSwapperPluginRuntimeTest {

    private class TrackingModelManager(
        private val ensureHandler: suspend (String) -> Result<File> = { Result.success(File("/tmp/$it.onnx")) },
    ) : ModelManager {
        val events = CopyOnWriteArrayList<String>()
        val registeredConsumerIds = CopyOnWriteArrayList<String>()

        override fun registerModel(descriptor: ModelManager.ModelDescriptor) {
            events += "registerModel:${descriptor.modelId}"
        }

        override suspend fun ensureModelReady(modelId: String): Result<File> {
            events += "ensure:$modelId"
            return ensureHandler(modelId)
        }

        @Deprecated("Deprecated in interface")
        override fun getInterpreter(modelId: String): Interpreter? = null

        override suspend fun <T> withInterpreter(modelId: String, block: (Interpreter) -> T): T = error("Unused")

        @Deprecated("Deprecated in interface")
        override fun getOnnxSession(modelId: String): OrtSession? = null

        override suspend fun <T> withOnnxSession(modelId: String, block: (OrtSession) -> T): T = error("Unused")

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
            events += "unreg:$modelId"
        }

        override fun getRegisteredModelIds(): List<String> = emptyList()
        override suspend fun copyBundledModels(): Int = 0
        override suspend fun prepareBundledModels(modelIds: Collection<String>): Int {
            events += "prepare:${modelIds.joinToString(",")}"
            return modelIds.size
        }
    }

    private object CompatibleFaceProvider : FaceProvider {
        override val providerId = "model:insightface"
        override val displayName = "InsightFace"
        override val embeddingDim = 512
        override val supportsFivePointLandmarks = true
        override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = emptyList()
        override suspend fun release() = Unit
    }

    private object NoOpProgressReporter : ProgressReporter {
        override fun reportProgress(currentIndex: Int, totalCount: Int, message: String?) = Unit
        override fun reportStatus(status: ProgressReporter.TaskStatus) = Unit
    }

    @Test
    fun `applyEmapMatrix computes exact row-major matrix product with unit L2 norm and rejects invalid norm`() {
        // 2x2 test matrix: [[1, 2], [3, 4]], embed = [0.6, 0.8]
        // latent raw = [0.6*1 + 0.8*3, 0.6*2 + 0.8*4] = [3.0, 4.4]
        val embed = floatArrayOf(0.6f, 0.8f)
        val emap = floatArrayOf(1f, 2f, 3f, 4f)
        val latent = InSwapperPlugin.applyEmapMatrix(embed, emap, dim = 2)

        val expectedNorm = sqrt(3.0 * 3.0 + 4.4 * 4.4)
        assertEquals((3.0 / expectedNorm).toFloat(), latent[0], 1e-5f)
        assertEquals((4.4 / expectedNorm).toFloat(), latent[1], 1e-5f)
        val norm = sqrt(latent.sumOf { (it * it).toDouble() })
        assertEquals(1.0, norm, 1e-5)

        // Zero matrix yields zero latent norm -> must throw IllegalStateException
        var threwZero = false
        try {
            InSwapperPlugin.applyEmapMatrix(embed, floatArrayOf(0f, 0f, 0f, 0f), dim = 2)
        } catch (_: IllegalStateException) {
            threwZero = true
        }
        assertTrue(threwZero)

        // NaN inside emap -> must throw IllegalStateException
        var threwNan = false
        try {
            InSwapperPlugin.applyEmapMatrix(embed, floatArrayOf(Float.NaN, 1f, 0f, 1f), dim = 2)
        } catch (_: IllegalStateException) {
            threwNan = true
        }
        assertTrue(threwNan)
    }

    @Test
    fun `normalizeTo truncates pads L2-normalizes and rejects zero or non-finite embeddings`() {
        val padded = InSwapperPlugin.normalizeTo(floatArrayOf(3f, 4f), dim = 4)
        assertEquals(4, padded.size)
        assertEquals(0.6f, padded[0], 1e-5f)
        assertEquals(0.8f, padded[1], 1e-5f)
        assertEquals(0f, padded[2], 1e-5f)
        assertEquals(0f, padded[3], 1e-5f)

        val truncated = InSwapperPlugin.normalizeTo(floatArrayOf(3f, 4f, 100f), dim = 2)
        assertEquals(2, truncated.size)
        assertEquals(0.6f, truncated[0], 1e-5f)
        assertEquals(0.8f, truncated[1], 1e-5f)

        for (bad in listOf(floatArrayOf(0f, 0f), floatArrayOf(Float.NaN, 1f), floatArrayOf(Float.POSITIVE_INFINITY, 0f))) {
            var threw = false
            try {
                InSwapperPlugin.normalizeTo(bad, dim = 4)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for invalid input", threw)
        }
    }

    @Test
    fun `parseSwapOutputFrame validates valid tensor and rejects malformed ragged or NaN outputs`() {
        val size = 4
        val validTensor = arrayOf(
            Array(3) { c ->
                Array(size) { y ->
                    FloatArray(size) { x -> (c * 0.1f) + (y * 0.01f) + (x * 0.001f) }
                }
            },
        )
        val parsed = InSwapperPlugin.parseSwapOutputFrame(validTensor, inputSize = size)
        assertEquals(3, parsed.size)
        assertEquals(size * size, parsed[0].size)
        assertEquals(0.2f + 0.03f + 0.002f, parsed[2][3 * size + 2], 1e-6f)

        val raggedRows = arrayOf(
            Array(3) { _ ->
                Array(size) { y -> FloatArray(if (y == 2) size - 1 else size) { 0.5f } }
            },
        )
        val nanPixel = arrayOf(
            Array(3) { c ->
                Array(size) { y ->
                    FloatArray(size) { x -> if (c == 1 && y == 1 && x == 1) Float.NaN else 0.5f }
                }
            },
        )
        val infPixel = arrayOf(
            Array(3) { c ->
                Array(size) { y ->
                    FloatArray(size) { x -> if (c == 0 && y == 0 && x == 0) Float.POSITIVE_INFINITY else 0.5f }
                }
            },
        )
        val wrongChannels = arrayOf(Array(2) { Array(size) { FloatArray(size) } })
        val wrongHeight = arrayOf(Array(3) { Array(size - 1) { FloatArray(size) } })
        val emptyBatch = emptyArray<Any>()

        val invalidCases = listOf<Any?>(
            null,
            "not-an-array",
            emptyBatch,
            wrongChannels,
            wrongHeight,
            raggedRows,
            nanPixel,
            infPixel,
        )
        for (bad in invalidCases) {
            var threw = false
            try {
                InSwapperPlugin.parseSwapOutputFrame(bad, inputSize = size)
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("Expected IllegalStateException for invalid swap output: $bad", threw)
        }
    }

    @Test
    fun `FaceAligner denormalizeLandmarks validates length image dimensions and finiteness`() {
        val valid = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.5f, 0.2f, 0.8f, 0.7f, 0.8f)
        val pts = FaceAligner.denormalizeLandmarks(valid, 100, 200)
        assertEquals(5, pts.size)
        assertEquals(10.0, pts[0].x, 1e-4)
        assertEquals(40.0, pts[0].y, 1e-4)

        val invalidCalls = listOf<() -> Unit>(
            { FaceAligner.denormalizeLandmarks(FloatArray(8) { 0.5f }, 100, 100) },
            { FaceAligner.denormalizeLandmarks(valid, 0, 100) },
            { FaceAligner.denormalizeLandmarks(valid, 100, -5) },
            { FaceAligner.denormalizeLandmarks(valid.copyOf().also { it[4] = Float.NaN }, 100, 100) },
            { FaceAligner.denormalizeLandmarks(valid.copyOf().also { it[9] = Float.POSITIVE_INFINITY }, 100, 100) },
        )
        for (call in invalidCalls) {
            var threw = false
            try {
                call()
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for invalid denormalizeLandmarks arguments", threw)
        }
    }

    @Test
    fun `execute failure cleans up consumers in reverse order evicts models resets state and uses distinct consumerIds`() = runBlocking {
        val modelManager = TrackingModelManager(
            ensureHandler = { modelId ->
                if (modelId == InSwapperPlugin.MODEL_ID) {
                    Result.failure(FileNotFoundException("模型文件不存在: inswapper_128.onnx"))
                } else {
                    Result.success(File("/tmp/$modelId.onnx"))
                }
            },
        )
        val assets = Mockito.mock(AssetManager::class.java)
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.assets).thenReturn(assets)

        val plugin = InSwapperPlugin(
            modelManager = modelManager,
            faceProviderFactory = { CompatibleFaceProvider },
            faceModelIdsFactory = { listOf("model:insightface_det", "model:insightface_rec") },
            runtimeInitializer = { /* JVM test stub: skip Android JNI load */ },
        )
        plugin.initialize(
            context,
            PluginContext(
                coroutineScope = this,
                progressReporter = NoOpProgressReporter,
                pluginId = plugin.getId(),
            ),
        )
        modelManager.events.clear()

        var firstFailure: OnDemandExecutionException? = null
        try {
            plugin.execute(PluginInput.ImageInput(file = File("/tmp/source.jpg")))
            fail("Expected MODEL_ASSET_MISSING failure")
        } catch (e: OnDemandExecutionException) {
            firstFailure = e
        }

        assertNotNull(firstFailure)
        assertEquals(OnDemandExecutionFailureKind.MODEL_ASSET_MISSING, firstFailure?.kind)
        assertEquals(OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD, plugin.runtimeState.value)

        // Verify reverse unregistration & reverse eviction order
        val expectedOrder = listOf(
            "prepare:model:insightface_det,model:insightface_rec,model:inswapper",
            "reg:model:insightface_det",
            "reg:model:insightface_rec",
            "reg:model:inswapper",
            "ensure:model:insightface_det",
            "ensure:model:insightface_rec",
            "ensure:model:inswapper",
            "unreg:model:inswapper",
            "unreg:model:insightface_rec",
            "unreg:model:insightface_det",
            "evict:model:inswapper",
            "evict:model:insightface_rec",
            "evict:model:insightface_det",
        )
        assertEquals(expectedOrder, modelManager.events.toList())

        // Execute a second time -> consumerId must be strictly distinct from first execution
        val firstRunConsumerIds = modelManager.registeredConsumerIds.toSet()
        assertEquals(1, firstRunConsumerIds.size)
        modelManager.registeredConsumerIds.clear()

        try {
            plugin.execute(PluginInput.ImageInput(file = File("/tmp/source.jpg")))
            fail("Expected second execution to fail retryably too")
        } catch (e: OnDemandExecutionException) {
            assertEquals(OnDemandExecutionFailureKind.MODEL_ASSET_MISSING, e.kind)
        }
        val secondRunConsumerIds = modelManager.registeredConsumerIds.toSet()
        assertEquals(1, secondRunConsumerIds.size)
        assertNotEquals(firstRunConsumerIds.single(), secondRunConsumerIds.single())
        assertEquals(OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD, plugin.runtimeState.value)
    }

    @Test
    fun `missing emap asset throws MODEL_ASSET_MISSING cleans consumers and resets to AVAILABLE_NEEDS_LOAD`() = runBlocking {
        val modelManager = TrackingModelManager()
        val assets = Mockito.mock(AssetManager::class.java)
        Mockito.`when`(assets.open("models/emap_512.bin")).thenThrow(FileNotFoundException("emap missing"))
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.assets).thenReturn(assets)

        val plugin = InSwapperPlugin(
            modelManager = modelManager,
            faceProviderFactory = { CompatibleFaceProvider },
            faceModelIdsFactory = { listOf("model:insightface_det") },
            runtimeInitializer = {},
        )
        plugin.initialize(
            context,
            PluginContext(
                coroutineScope = this,
                progressReporter = NoOpProgressReporter,
                pluginId = plugin.getId(),
            ),
        )
        modelManager.events.clear()

        var failure: OnDemandExecutionException? = null
        try {
            plugin.execute(PluginInput.ImageInput(file = File("/tmp/source.jpg")))
            fail("Expected missing emap failure")
        } catch (e: OnDemandExecutionException) {
            failure = e
        }

        assertEquals(OnDemandExecutionFailureKind.MODEL_ASSET_MISSING, failure?.kind)
        assertEquals(OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD, plugin.runtimeState.value)
        assertTrue(modelManager.events.contains("unreg:model:inswapper"))
        assertTrue(modelManager.events.contains("unreg:model:insightface_det"))
        assertTrue(modelManager.events.contains("evict:model:inswapper"))
        assertTrue(modelManager.events.contains("evict:model:insightface_det"))
    }

    @Test
    fun `active imported face provider with empty faceModelIds skips ModelManager registration and releases provider`() = runBlocking {
        var faceReleaseCount = 0
        val importedFaceProvider = object : FaceProvider {
            override val providerId = "imported:face:buffalo_l"
            override val displayName = "Imported SCRFD + ArcFace"
            override val embeddingDim = 512
            override val supportsFivePointLandmarks = true
            override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = emptyList()
            override suspend fun release() {
                faceReleaseCount++
            }
        }
        val modelManager = TrackingModelManager(
            ensureHandler = { modelId ->
                if (modelId == InSwapperPlugin.MODEL_ID) {
                    Result.success(File("/tmp/inswapper_128.onnx"))
                } else {
                    Result.failure(IllegalStateException("模型未注册: $modelId"))
                }
            },
        )
        val assets = Mockito.mock(AssetManager::class.java)
        Mockito.`when`(assets.open("models/emap_512.bin")).thenThrow(FileNotFoundException("emap missing in unit test"))
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.assets).thenReturn(assets)

        val plugin = InSwapperPlugin(
            modelManager = modelManager,
            faceProviderFactory = { importedFaceProvider },
            faceModelIdsFactory = { emptyList() },
            runtimeInitializer = {},
        )
        plugin.initialize(
            context,
            PluginContext(
                coroutineScope = this,
                progressReporter = NoOpProgressReporter,
                pluginId = plugin.getId(),
            ),
        )
        modelManager.events.clear()

        try {
            plugin.execute(PluginInput.ImageInput(file = File("/tmp/source.jpg")))
            fail("Expected missing emap failure in JVM unit test")
        } catch (e: OnDemandExecutionException) {
            assertEquals(OnDemandExecutionFailureKind.MODEL_ASSET_MISSING, e.kind)
        }

        // Only MODEL_ID should be prepared/registered/ensured/evicted; imported face provider is self-managed
        assertEquals(
            listOf(
                "prepare:model:inswapper",
                "reg:model:inswapper",
                "ensure:model:inswapper",
                "unreg:model:inswapper",
                "evict:model:inswapper",
            ),
            modelManager.events.toList(),
        )
        assertEquals(1, faceReleaseCount)

        plugin.releaseRuntimeResources()
        assertEquals(2, faceReleaseCount)
    }

    @Test
    fun `FaceAligner computeAffineValues uses 5-point LSQ without dropping smiling mouth landmarks`() {
        // Real smiling frontal portrait landmarks (1024x1024): OpenCV default RANSAC(3px) rejects both
        // mouth corners as outliers (~9px mouth error on 128x128); 5-point LSQ keeps all 5 points balanced.
        val smilingPts = arrayOf(
            Point(420.6, 394.5),
            Point(612.3, 395.4),
            Point(515.1, 513.5),
            Point(429.7, 574.0),
            Point(606.0, 574.8),
        )
        val affine128 = FaceAligner.computeAffineValues(smilingPts, targetSize = 128)
        assertNotNull(affine128)
        val m = affine128!!
        assertEquals(6, m.size)
        // Proper similarity structure: m[0] == m[4] (a), m[1] == -m[3] (-b)
        assertEquals(m[0], m[4], 1e-6)
        assertEquals(-m[1], m[3], 1e-6)

        val dst128 = FaceAligner.INSWAPPER_TEMPLATE_128_COORDS
        for (i in 0 until 5) {
            val px = smilingPts[i].x
            val py = smilingPts[i].y
            val mappedX = m[0] * px + m[1] * py + m[2]
            val mappedY = m[3] * px + m[4] * py + m[5]
            val err = hypot(mappedX - dst128[2 * i], mappedY - dst128[2 * i + 1])
            assertTrue("Landmark $i reprojection error too large: $err px", err < 5.5)
        }

        // Target 112 and 128 differ strictly by +8px X translation
        val affine112 = FaceAligner.computeAffineValues(smilingPts, targetSize = 112)!!
        assertEquals(affine112[0], affine128[0], 1e-5)
        assertEquals(affine112[1], affine128[1], 1e-5)
        assertEquals(affine112[2] + 8.0, affine128[2], 1e-3)
        assertEquals(affine112[5], affine128[5], 1e-3)

        // Coincident degenerate landmarks return null cleanly
        assertNull(FaceAligner.computeAffineValues(Array(5) { Point(100.0, 100.0) }, targetSize = 128))
    }

    @Test
    fun `RobustImageDecode computeScaledTargetDimensions preserves portrait and landscape aspect ratios`() {
        // Portrait 12MP (post-EXIF 3000x4000) scaled to maxDim=3072 keeps portrait ratio cleanly
        assertEquals(2304 to 3072, RobustImageDecode.computeScaledTargetDimensions(3000, 4000, 3072))
        // Landscape 16MP (4608x3456) scaled to maxDim=4096 keeps 4096x3072 instead of halving to 2304x1728
        assertEquals(4096 to 3072, RobustImageDecode.computeScaledTargetDimensions(4608, 3456, 4096))
        // Photos within maxDim remain 1:1 untouched
        assertEquals(1080 to 1920, RobustImageDecode.computeScaledTargetDimensions(1080, 1920, 3072))
        assertEquals(3000 to 4000, RobustImageDecode.computeScaledTargetDimensions(3000, 4000, 4096))
    }

    @Test
    fun `InSwapperPlugin calls detectFacesHighRes rather than low-res detectFaces`() = runBlocking {
        var defaultDetectCalls = 0
        var highResDetectCalls = 0
        val trackingFaceProvider = object : FaceProvider {
            override val providerId = "model:insightface"
            override val displayName = "InsightFace"
            override val embeddingDim = 512
            override val supportsFivePointLandmarks = true

            override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> {
                defaultDetectCalls++
                return emptyList()
            }

            override suspend fun detectFacesHighRes(file: File): List<FaceProvider.DetectedFace> {
                highResDetectCalls++
                return emptyList()
            }

            override suspend fun release() = Unit
        }

        val identityEmapBytes = ByteBuffer
            .allocate(InSwapperPlugin.EMAP_DIM * InSwapperPlugin.EMAP_DIM * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                for (i in 0 until InSwapperPlugin.EMAP_DIM) {
                    for (j in 0 until InSwapperPlugin.EMAP_DIM) {
                        putFloat(if (i == j) 1f else 0f)
                    }
                }
            }
            .array()
        val assets = Mockito.mock(AssetManager::class.java)
        Mockito.`when`(assets.open("models/emap_512.bin")).thenAnswer {
            ByteArrayInputStream(identityEmapBytes)
        }
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.assets).thenReturn(assets)

        val tempSource = File.createTempFile("inswapper_hi_src_", ".jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        val plugin = InSwapperPlugin(
            modelManager = TrackingModelManager(),
            faceProviderFactory = { trackingFaceProvider },
            faceModelIdsFactory = { listOf("model:insightface_det", "model:insightface_rec") },
            runtimeInitializer = {},
        )
        plugin.initialize(
            context,
            PluginContext(
                coroutineScope = this,
                progressReporter = NoOpProgressReporter,
                pluginId = plugin.getId(),
            ),
        )

        val output = plugin.execute(
            PluginInput.MultiModalInput(
                listOf(
                    PluginInput.ImageInput(file = tempSource),
                    PluginInput.ImageInput(file = tempSource),
                ),
            ),
        )

        assertNull(output.bitmap)
        assertEquals(0, defaultDetectCalls)
        assertEquals(1, highResDetectCalls)
    }
}
