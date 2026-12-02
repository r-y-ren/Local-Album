package com.renyxin.localalbum.core.plugin.modelimport.providers

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.renyxin.localalbum.core.image.RobustImageDecode
import com.renyxin.localalbum.core.image.centerCropSquare
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ImportedSlotContract
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp

/**
 * 本地导入的 `scene` 槽位 Provider（支持 `image_classifier_onnx` 与 `image_classifier_tflite`）。
 */
class ImportedImageClassifierSceneProvider internal constructor(
    private val record: ImportedModelRecord,
    private val onnxSessionFactory: ImportedOnnxSessionFactory,
    private val tfliteInterpreterFactory: ImportedTfliteInterpreterFactory,
    private val bitmapDecoder: suspend (File, Int, Int) -> Bitmap?,
) : SceneProvider {

    constructor(
        context: Context,
        record: ImportedModelRecord,
    ) : this(
        record = record,
        onnxSessionFactory = AndroidImportedOnnxSessionFactory(context.applicationContext),
        tfliteInterpreterFactory = AndroidImportedTfliteInterpreterFactory(),
        bitmapDecoder = { file, w, h ->
            RobustImageDecode.decodeFileWithExif(file, maxDim = maxOf(w, h) * 2)
        },
    )

    private val contract: ImportedSlotContract.SceneClassifierContract =
        record.manifest.contract as? ImportedSlotContract.SceneClassifierContract
            ?: error("ImportedImageClassifierSceneProvider 需要 SceneClassifierContract")

    private val modelDir = File(record.storageDirPath)
    private val inferenceMutex = Mutex()

    @Volatile private var onnxSession: ImportedOnnxSessionHandle? = null
    @Volatile private var onnxInputName: String = ""
    @Volatile private var onnxInputType: TensorDataType = TensorDataType.FLOAT32

    @Volatile private var tfliteInterpreter: ImportedTfliteInterpreterHandle? = null

    companion object {
        private const val TAG = "ImportedSceneClassifier"
    }

    override val providerId: String = record.providerId
    override val displayName: String = record.displayName
    override val requiresSemanticEmbedding: Boolean = false

    override val labels: List<String> by lazy {
        val relPath = record.manifest.files.getValue("labels")
        ModelContractAndSmokeValidator.loadLabelLines(File(modelDir, relPath))
    }

    override suspend fun classify(file: File): SceneProvider.SceneResult = withContext(Dispatchers.IO) {
        val bitmap = bitmapDecoder(file, contract.inputWidth, contract.inputHeight)
            ?: return@withContext SceneProvider.SceneResult("unknown", 1f)
        var prepared: Bitmap? = null
        try {
            val inputBitmap = prepareBitmap(bitmap).also { prepared = it }
            val rawScores = inferenceMutex.withLock {
                if (record.runtime == "tflite") {
                    runTflite(inputBitmap)
                } else {
                    runOnnx(inputBitmap)
                }
            }
            postprocessScores(rawScores)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "导入场景分类内存不足: ${file.name}", e)
            SceneProvider.SceneResult("unknown", 0f)
        } finally {
            val prep = prepared
            if (prep != null && prep !== bitmap && !prep.isRecycled) prep.recycle()
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    override suspend fun release() {
        inferenceMutex.withLock {
            runCatching { onnxSession?.close() }
            onnxSession = null
            onnxInputName = ""
            runCatching { tfliteInterpreter?.close() }
            tfliteInterpreter = null
        }
    }

    private fun prepareBitmap(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        require(!bitmap.isRecycled && w > 0 && h > 0 && contract.inputWidth > 0 && contract.inputHeight > 0) {
            "无效场景图像或目标尺寸: ${w}x$h -> ${contract.inputWidth}x${contract.inputHeight} (recycled=${bitmap.isRecycled})"
        }
        return if (contract.cropToSquare && contract.inputWidth == contract.inputHeight) {
            centerCropSquare(bitmap, contract.inputWidth)
        } else if (w == contract.inputWidth && h == contract.inputHeight) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, contract.inputWidth, contract.inputHeight, true)
        }
    }

    private fun runOnnx(bitmap: Bitmap): FloatArray {
        val session = onnxSession ?: run {
            val modelFile = File(modelDir, record.manifest.files.getValue("model"))
            val cacheKey = ImportedModelStorage.ortCacheKeyForProvider(providerId, "cls")
            onnxSessionFactory.createSession(
                cacheKey = cacheKey,
                modelFile = modelFile,
                disableXnnpack = false,
                intraOpThreads = com.renyxin.localalbum.core.concurrent.OnnxThreadPolicy.resolve(
                    com.renyxin.localalbum.core.concurrent.OnnxThreadPolicy.WorkloadKind.CONCURRENT_PAIR_BACKGROUND,
                ),
            ).also {
                val inputName = it.inputNames.first()
                onnxInputName = inputName
                onnxInputType = it.inputDataType(inputName)
                onnxSession = it
            }
        }

        val w = contract.inputWidth
        val h = contract.inputHeight
        val shape = longArrayOf(1L, 3L, h.toLong(), w.toLong())
        val tensorInput = if (onnxInputType == TensorDataType.UINT8) {
            ImportedOnnxTensorInput.Uint8Tensor(preprocessNchwUint8(bitmap, w, h), shape)
        } else {
            ImportedOnnxTensorInput.FloatTensor(preprocessNchwFloat(bitmap, w, h).asFloatBuffer(), shape)
        }

        return session.run(mapOf(onnxInputName to tensorInput)).use { result ->
            extractClassScores(result.firstOutputValue)
                ?: throw IllegalStateException("场景分类 ONNX 输出格式无效")
        }
    }

    private fun runTflite(bitmap: Bitmap): FloatArray {
        val interpreter = tfliteInterpreter ?: run {
            val modelFile = File(modelDir, record.manifest.files.getValue("model"))
            tfliteInterpreterFactory.createInterpreter(modelFile).also {
                tfliteInterpreter = it
            }
        }
        val w = contract.inputWidth
        val h = contract.inputHeight
        val inputBuffer = if (interpreter.inputDataType == TensorDataType.UINT8) {
            preprocessNhwcUint8(bitmap, w, h)
        } else {
            preprocessNhwcFloat(bitmap, w, h)
        }
        val outCount = interpreter.outputElementCount.coerceAtLeast(contract.numClasses)
        val output = Array(1) { FloatArray(outCount) }
        interpreter.run(inputBuffer, output)
        return output[0]
    }

    private fun preprocessNchwFloat(bitmap: Bitmap, w: Int, h: Int): ByteBuffer {
        val planeSize = w * h
        val px = IntArray(planeSize)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val buf = ByteBuffer.allocateDirect(planeSize * 3 * 4).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        val mean0 = contract.normalizeMean[0]; val invStd0 = 1f / contract.normalizeStd[0]
        val mean1 = contract.normalizeMean[1]; val invStd1 = 1f / contract.normalizeStd[1]
        val mean2 = contract.normalizeMean[2]; val invStd2 = 1f / contract.normalizeStd[2]
        val inv255 = 1f / 255f
        val floats = FloatArray(planeSize * 3)
        val gOffset = planeSize
        val bOffset = planeSize * 2
        val swapRb = contract.bgrToRgb
        for (i in 0 until planeSize) {
            val p = px[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val c0 = if (swapRb) b else r
            val c2 = if (swapRb) r else b
            floats[i] = (c0 * inv255 - mean0) * invStd0
            floats[gOffset + i] = (g * inv255 - mean1) * invStd1
            floats[bOffset + i] = (c2 * inv255 - mean2) * invStd2
        }
        fb.put(floats)
        buf.rewind()
        return buf
    }

    private fun preprocessNchwUint8(bitmap: Bitmap, w: Int, h: Int): ByteBuffer {
        val planeSize = w * h
        val px = IntArray(planeSize)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val buf = ByteBuffer.allocateDirect(planeSize * 3).order(ByteOrder.nativeOrder())
        val bytes = ByteArray(planeSize * 3)
        val gOffset = planeSize
        val bOffset = planeSize * 2
        val swapRb = contract.bgrToRgb
        for (i in 0 until planeSize) {
            val p = px[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            bytes[i] = (if (swapRb) b else r).toByte()
            bytes[gOffset + i] = g.toByte()
            bytes[bOffset + i] = (if (swapRb) r else b).toByte()
        }
        buf.put(bytes)
        buf.rewind()
        return buf
    }

    private fun preprocessNhwcFloat(bitmap: Bitmap, w: Int, h: Int): ByteBuffer {
        val planeSize = w * h
        val px = IntArray(planeSize)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val buf = ByteBuffer.allocateDirect(planeSize * 3 * 4).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        val mean0 = contract.normalizeMean[0]; val invStd0 = 1f / contract.normalizeStd[0]
        val mean1 = contract.normalizeMean[1]; val invStd1 = 1f / contract.normalizeStd[1]
        val mean2 = contract.normalizeMean[2]; val invStd2 = 1f / contract.normalizeStd[2]
        val inv255 = 1f / 255f
        val swapRb = contract.bgrToRgb
        for (p in px) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val c0 = if (swapRb) b else r
            val c2 = if (swapRb) r else b
            fb.put((c0 * inv255 - mean0) * invStd0)
            fb.put((g * inv255 - mean1) * invStd1)
            fb.put((c2 * inv255 - mean2) * invStd2)
        }
        buf.rewind()
        return buf
    }

    private fun preprocessNhwcUint8(bitmap: Bitmap, w: Int, h: Int): ByteBuffer {
        val planeSize = w * h
        val px = IntArray(planeSize)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val buf = ByteBuffer.allocateDirect(planeSize * 3).order(ByteOrder.nativeOrder())
        val swapRb = contract.bgrToRgb
        for (p in px) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            buf.put((if (swapRb) b else r).toByte())
            buf.put(g.toByte())
            buf.put((if (swapRb) r else b).toByte())
        }
        buf.rewind()
        return buf
    }

    private fun extractClassScores(value: Any?): FloatArray? = when (value) {
        is FloatArray -> value
        is Array<*> -> value.singleOrNull() as? FloatArray
        else -> null
    }

    internal fun postprocessScores(rawScores: FloatArray): SceneProvider.SceneResult {
        if (rawScores.isEmpty()) {
            throw IllegalStateException("场景分类输出为空")
        }
        for (v in rawScores) {
            if (!v.isFinite()) {
                throw IllegalStateException("场景分类输出包含非有限值: $v")
            }
        }

        val probs = ensureProbabilities(rawScores)
        val loadedLabels = labels
        val implicitBgOffset = if (contract.hasBackgroundClass && probs.size == loadedLabels.size + 1) 1 else 0

        fun labelForIndex(idx: Int): String {
            if (implicitBgOffset == 1 && idx == 0) return "background"
            val mapped = idx - implicitBgOffset
            return loadedLabels.getOrElse(mapped) { "class_$idx" }
        }

        val sortedIndices = probs.indices.sortedByDescending { probs[it] }
        val topIdx = sortedIndices.first()
        val topLabel = labelForIndex(topIdx)
        val topConfidence = probs[topIdx]
        val top5 = LinkedHashMap<String, Float>()
        for (idx in sortedIndices.take(5)) {
            val lbl = labelForIndex(idx)
            if (lbl !in top5) {
                top5[lbl] = probs[idx]
            }
        }
        return SceneProvider.SceneResult(
            topLabel = topLabel,
            confidence = topConfidence,
            allScores = top5,
        )
    }

    private fun ensureProbabilities(raw: FloatArray): FloatArray {
        var sum = 0.0
        var allInUnit = true
        for (v in raw) {
            if (v < -1e-4f || v > 1.0001f) {
                allInUnit = false
                break
            }
            sum += v
        }
        if (allInUnit && abs(sum - 1.0) <= 0.05) {
            return raw
        }
        var maxLogit = -Float.MAX_VALUE
        for (v in raw) if (v > maxLogit) maxLogit = v
        val exps = DoubleArray(raw.size)
        var expSum = 0.0
        for (i in raw.indices) {
            val e = exp((raw[i] - maxLogit).toDouble())
            exps[i] = e
            expSum += e
        }
        if (expSum <= 0.0 || !expSum.isFinite()) {
            return FloatArray(raw.size) { 1f / raw.size }
        }
        return FloatArray(raw.size) { i -> (exps[i] / expSum).toFloat() }
    }
}
