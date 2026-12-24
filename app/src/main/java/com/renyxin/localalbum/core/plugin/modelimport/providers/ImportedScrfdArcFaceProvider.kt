package com.renyxin.localalbum.core.plugin.modelimport.providers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import com.renyxin.localalbum.core.concurrent.OnnxThreadPolicy
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.image.RobustImageDecode
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.extension.FaceAlignmentMath
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ImportedSlotContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * 本地导入的 `face` 槽位（`scrfd_arcface_onnx`）Provider。
 *
 * - 构造阶段不初始化任何 ONNX 会话；仅在首次推理时按需加载（且在检测到人脸后才加载识别模型）。
 * - 严格禁用 XNNPACK，避免 SCRFD/ArcFace 原生堆破坏与 SIGABRT/SIGSEGV。
 */
class ImportedScrfdArcFaceProvider internal constructor(
    private val record: ImportedModelRecord,
    private val sessionFactory: ImportedOnnxSessionFactory,
    private val bitmapDecoder: suspend (File) -> Bitmap?,
    private val faceCropper: (Bitmap, FaceProvider.DetectedFace, Int) -> Bitmap?,
    private val highResBitmapDecoder: suspend (File) -> Bitmap? = bitmapDecoder,
) : FaceProvider {

    constructor(
        context: Context,
        record: ImportedModelRecord,
    ) : this(
        record = record,
        sessionFactory = AndroidImportedOnnxSessionFactory(context.applicationContext),
        bitmapDecoder = { file ->
            AnalysisBitmapResolver.decodeForAnalysis(
                originalFile = file,
                maxDim = 1024,
                minAcceptableCacheDim = 640,
                allowVideoPoster = true,
            )
        },
        faceCropper = ::defaultPrepareFaceBitmap,
        highResBitmapDecoder = { file ->
            RobustImageDecode.decodeFileScaledWithExif(
                file = file,
                maxDim = HIGH_RES_DECODE_MAX_DIM,
            )
        },
    )

    companion object {
        private const val TAG = "ImportedScrfdArcFace"
        internal const val HIGH_RES_DECODE_MAX_DIM = 3072
        private const val DET_CONF_THRESHOLD = 0.5f
        private const val DET_NMS_THRESHOLD = 0.4f
        private const val MAX_FACES_PER_IMAGE = 8
        private val DET_NORM_LUT = FloatArray(256) { (it - 127.5f) / 128.0f }
        private val REC_NORM_LUT = FloatArray(256) { it / 127.5f - 1f }

        private fun createRectF(left: Float, top: Float, right: Float, bottom: Float): RectF =
            RectF(left, top, right, bottom).apply {
                this.left = left
                this.top = top
                this.right = right
                this.bottom = bottom
            }

        private fun boxArea(box: RectF): Float =
            (box.right - box.left).coerceAtLeast(0f) * (box.bottom - box.top).coerceAtLeast(0f)

        private fun alignBitmap(source: Bitmap, similarity: FloatArray, size: Int): Bitmap {
            val a = similarity[0]
            val b = similarity[1]
            val tx = similarity[2]
            val ty = similarity[3]
            val dst = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(dst)
            canvas.drawColor(Color.BLACK)
            val matrix = Matrix()
            matrix.setValues(
                floatArrayOf(
                    a, -b, tx,
                    b, a, ty,
                    0f, 0f, 1f,
                ),
            )
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(source, matrix, paint)
            return dst
        }

        internal fun cropFace(source: Bitmap, nBox: RectF): Bitmap? {
            if (source.width <= 0 || source.height <= 0) return null
            if (!nBox.left.isFinite() || !nBox.top.isFinite() ||
                !nBox.right.isFinite() || !nBox.bottom.isFinite()
            ) {
                return null
            }
            val x = (nBox.left * source.width).toInt().coerceIn(0, source.width - 1)
            val y = (nBox.top * source.height).toInt().coerceIn(0, source.height - 1)
            val w = ((nBox.right - nBox.left) * source.width).toInt().coerceAtLeast(1)
            val h = ((nBox.bottom - nBox.top) * source.height).toInt().coerceAtLeast(1)
            val rw = (x + w).coerceAtMost(source.width) - x
            val rh = (y + h).coerceAtMost(source.height) - y
            return if (rw > 0 && rh > 0) Bitmap.createBitmap(source, x, y, rw, rh) else null
        }

        private fun defaultPrepareFaceBitmap(
            original: Bitmap,
            face: FaceProvider.DetectedFace,
            recInputSize: Int,
        ): Bitmap? {
            val landmarks = face.landmarks
            if (landmarks != null && landmarks.size == FaceAlignmentMath.ARCFACE_TEMPLATE_112.size) {
                val template = if (recInputSize == 112) {
                    FaceAlignmentMath.ARCFACE_TEMPLATE_112
                } else {
                    val ratio = recInputSize / 112f
                    FloatArray(FaceAlignmentMath.ARCFACE_TEMPLATE_112.size) { idx ->
                        FaceAlignmentMath.ARCFACE_TEMPLATE_112[idx] * ratio
                    }
                }
                val lmkPx = FaceAlignmentMath.denormalizeLandmarks(
                    landmarks,
                    original.width,
                    original.height,
                )
                val similarity = FaceAlignmentMath.estimateSimilarity(lmkPx, template)
                if (similarity != null) {
                    return alignBitmap(original, similarity, recInputSize)
                }
            }
            return cropFace(original, face.box)
        }
    }

    private val contract: ImportedSlotContract.FaceScrfdArcFaceContract =
        record.manifest.contract as? ImportedSlotContract.FaceScrfdArcFaceContract
            ?: error("ImportedScrfdArcFaceProvider 需要 FaceScrfdArcFaceContract")

    private val modelDir = File(record.storageDirPath)
    private val detMutex = Mutex()
    private val recMutex = Mutex()

    @Volatile private var detSession: ImportedOnnxSessionHandle? = null
    @Volatile private var recSession: ImportedOnnxSessionHandle? = null

    override val providerId: String = record.providerId
    override val displayName: String = record.displayName
    override val embeddingDim: Int = contract.embeddingDim
    override val supportsFivePointLandmarks: Boolean = contract.supportsFivePointLandmarks

    override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> =
        detectFacesWithSource(file).faces

    override suspend fun detectFacesHighRes(file: File): List<FaceProvider.DetectedFace> =
        detectFacesInternal(file, highResBitmapDecoder).faces

    override suspend fun detectFacesWithSource(file: File): FaceProvider.DetectionWithSource =
        detectFacesInternal(file, bitmapDecoder)

    private suspend fun detectFacesInternal(
        file: File,
        decoder: suspend (File) -> Bitmap?,
    ): FaceProvider.DetectionWithSource =
        withContext(Dispatchers.IO) {
            val original = decoder(file)
                ?: return@withContext FaceProvider.DetectionWithSource(emptyList(), null)
            if (original.width <= 0 || original.height <= 0) {
                return@withContext FaceProvider.DetectionWithSource(emptyList(), null)
            }

            val detected = try {
                detMutex.withLock {
                    val session = ensureDetSessionLocked()
                    detectFacesOnnx(original, session)
                }
            } catch (e: CancellationException) {
                throw e
            }

            if (detected.isEmpty()) {
                return@withContext FaceProvider.DetectionWithSource(emptyList(), null)
            }

            val selected = detected
                .sortedByDescending { boxArea(it.box) }
                .take(MAX_FACES_PER_IMAGE)

            val results = ArrayList<FaceProvider.DetectedFace>(selected.size)
            recMutex.withLock {
                val rSession = ensureRecSessionLocked()
                for (face in selected) {
                    val faceBitmap = faceCropper(original, face, contract.recInputSize) ?: continue
                    val emb = try {
                        extractEmbedding(faceBitmap, rSession)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "跳过无效人脸嵌入: ${e.message}")
                        continue
                    }
                    results.add(FaceProvider.DetectedFace(face.box, emb, face.landmarks))
                }
            }
            FaceProvider.DetectionWithSource(results, original)
        }

    override suspend fun release() {
        detMutex.withLock {
            runCatching { detSession?.close() }
            detSession = null
        }
        recMutex.withLock {
            runCatching { recSession?.close() }
            recSession = null
        }
    }

    private fun ensureDetSessionLocked(): ImportedOnnxSessionHandle {
        detSession?.let { return it }
        val file = File(modelDir, record.manifest.files.getValue("detectorModel"))
        val cacheKey = ImportedModelStorage.ortCacheKeyForProvider(providerId, "det")
        return sessionFactory.createSession(
            cacheKey = cacheKey,
            modelFile = file,
            disableXnnpack = true,
            intraOpThreads = OnnxThreadPolicy.resolve(OnnxThreadPolicy.WorkloadKind.CONCURRENT_PAIR_BACKGROUND),
        ).also { detSession = it }
    }

    private fun ensureRecSessionLocked(): ImportedOnnxSessionHandle {
        recSession?.let { return it }
        val file = File(modelDir, record.manifest.files.getValue("recognizerModel"))
        val cacheKey = ImportedModelStorage.ortCacheKeyForProvider(providerId, "rec")
        return sessionFactory.createSession(
            cacheKey = cacheKey,
            modelFile = file,
            disableXnnpack = true,
            intraOpThreads = OnnxThreadPolicy.resolve(OnnxThreadPolicy.WorkloadKind.CONCURRENT_PAIR_BACKGROUND),
        ).also { recSession = it }
    }

    private fun detectFacesOnnx(
        bitmap: Bitmap,
        session: ImportedOnnxSessionHandle,
    ): List<FaceProvider.DetectedFace> {
        val detSize = contract.detInputSize
        val scale = minOf(
            detSize.toFloat() / bitmap.width,
            detSize.toFloat() / bitmap.height,
        )
        val actualScaleX: Float
        val actualScaleY: Float
        val padded = if (bitmap.width == detSize && bitmap.height == detSize) {
            actualScaleX = 1f
            actualScaleY = 1f
            bitmap
        } else {
            val scaledW = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val scaledH = (bitmap.height * scale).toInt().coerceAtLeast(1)
            actualScaleX = scaledW.toFloat() / bitmap.width
            actualScaleY = scaledH.toFloat() / bitmap.height
            val scaled = Bitmap.createScaledBitmap(bitmap, scaledW, scaledH, true)
            val canvasBitmap = Bitmap.createBitmap(detSize, detSize, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(canvasBitmap)
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(scaled, Matrix(), null)
            canvasBitmap
        }
        val buf = preprocessDetection(padded, detSize)
        val inputName = session.inputNames.firstOrNull()
            ?: throw IllegalStateException("导入 SCRFD session 无输入名称")
        val shape = longArrayOf(1L, 3L, detSize.toLong(), detSize.toLong())
        return session.run(mapOf(inputName to ImportedOnnxTensorInput.FloatTensor(buf, shape))).use { result ->
            scrfdDecode(result.outputs, scale, bitmap.width, bitmap.height, actualScaleX, actualScaleY)
        }
    }

    private fun extractEmbedding(
        faceBitmap: Bitmap,
        session: ImportedOnnxSessionHandle,
    ): FloatArray {
        val recSize = contract.recInputSize
        val resized = if (faceBitmap.width == recSize && faceBitmap.height == recSize) {
            faceBitmap
        } else {
            Bitmap.createScaledBitmap(faceBitmap, recSize, recSize, true)
        }
        val buf = preprocessRecognition(resized, recSize)
        val inputName = session.inputNames.firstOrNull()
            ?: throw IllegalStateException("导入 ArcFace session 无输入名称")
        val shape = longArrayOf(1L, 3L, recSize.toLong(), recSize.toLong())
        return session.run(mapOf(inputName to ImportedOnnxTensorInput.FloatTensor(buf, shape))).use { result ->
            val raw = asSingleEmbedding(result.firstOutputValue, embeddingDim)
                ?: throw IllegalStateException("导入 ArcFace 输出缺失或维度不匹配 (期望=$embeddingDim)")
            l2Normalize(raw.copyOf())
        }
    }

    private fun preprocessDetection(bitmap: Bitmap, size: Int): FloatBuffer {
        val planeSize = size * size
        val px = IntArray(planeSize)
        bitmap.getPixels(px, 0, size, 0, 0, size, size)
        val floats = FloatArray(planeSize * 3)
        val lut = DET_NORM_LUT
        val gOffset = planeSize
        val bOffset = planeSize * 2
        for (i in 0 until planeSize) {
            val p = px[i]
            floats[i] = lut[(p shr 16) and 0xFF]
            floats[gOffset + i] = lut[(p shr 8) and 0xFF]
            floats[bOffset + i] = lut[p and 0xFF]
        }
        val buf = ByteBuffer.allocateDirect(planeSize * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(floats)
        buf.rewind()
        return buf
    }

    internal fun preprocessRecognition(bitmap: Bitmap, size: Int): FloatBuffer {
        val planeSize = size * size
        val px = IntArray(planeSize)
        bitmap.getPixels(px, 0, size, 0, 0, size, size)
        val floats = FloatArray(planeSize * 3)
        val lut = REC_NORM_LUT
        val gOffset = planeSize
        val bOffset = planeSize * 2
        val isBgr = contract.recColorOrder == com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec.COLOR_ORDER_BGR
        if (isBgr) {
            for (i in 0 until planeSize) {
                val p = px[i]
                floats[i] = lut[p and 0xFF]
                floats[gOffset + i] = lut[(p shr 8) and 0xFF]
                floats[bOffset + i] = lut[(p shr 16) and 0xFF]
            }
        } else {
            for (i in 0 until planeSize) {
                val p = px[i]
                floats[i] = lut[(p shr 16) and 0xFF]
                floats[gOffset + i] = lut[(p shr 8) and 0xFF]
                floats[bOffset + i] = lut[p and 0xFF]
            }
        }
        val buf = ByteBuffer.allocateDirect(planeSize * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(floats)
        buf.rewind()
        return buf
    }

    internal data class ScrfdDetection(
        val box: RectF,
        val score: Float,
        val landmarks: FloatArray?,
    )

    internal fun scrfdDecode(
        outputs: Map<String, Any?>,
        scale: Float,
        imgW: Int,
        imgH: Int,
        scaleX: Float = scale,
        scaleY: Float = scale,
    ): List<FaceProvider.DetectedFace> {
        require(
            scale.isFinite() && scale > 0f &&
                scaleX.isFinite() && scaleX > 0f &&
                scaleY.isFinite() && scaleY > 0f &&
                imgW > 0 && imgH > 0,
        ) {
            "Invalid SCRFD decode dimensions: scale=$scale, scaleX=$scaleX, scaleY=$scaleY, ${imgW}x${imgH}"
        }
        val detSize = contract.detInputSize
        val size = detSize.toFloat()
        val invScaleX = size / (scaleX * imgW)
        val invScaleY = size / (scaleY * imgH)

        val scoreCandidates = mutableListOf<Pair<Int, Array<FloatArray>>>()
        val bboxCandidates = mutableListOf<Pair<Int, Array<FloatArray>>>()
        val kpsCandidates = mutableListOf<Pair<Int, Array<FloatArray>>>()
        for (rawVal in outputs.values) {
            val arr = asRows(rawVal) ?: continue
            if (arr.isEmpty()) continue
            val n = arr.size
            val c = arr.first().size
            when (c) {
                1 -> scoreCandidates.add(n to arr)
                4 -> bboxCandidates.add(n to arr)
                10 -> kpsCandidates.add(n to arr)
            }
        }

        val numAnchors = contract.scrfdNumAnchors
        val strideByN = contract.scrfdStrides.associate { stride ->
            val cells = detSize / stride
            (cells * cells * numAnchors) to stride
        }
        val faces = mutableListOf<ScrfdDetection>()
        var matchedStrides = 0
        for ((n, stride) in strideByN) {
            val scores = scoreCandidates.firstOrNull { it.first == n }?.second ?: continue
            val bboxes = bboxCandidates.firstOrNull { it.first == n }?.second ?: continue
            matchedStrides++
            val kps = kpsCandidates.firstOrNull { it.first == n }?.second
            val count = minOf(scores.size, bboxes.size)
            val cols = detSize / stride
            for (i in 0 until count) {
                val score = scores.getOrNull(i)?.getOrElse(0) { 0f } ?: continue
                if (!score.isFinite() || score < DET_CONF_THRESHOLD) continue
                val bbox = bboxes.getOrNull(i) ?: continue
                if (bbox.size < 4 ||
                    !bbox[0].isFinite() || !bbox[1].isFinite() ||
                    !bbox[2].isFinite() || !bbox[3].isFinite()
                ) {
                    continue
                }
                val pos = i / numAnchors
                val cx = (pos % cols) * stride
                val cy = (pos / cols) * stride
                val x1 = ((cx - bbox[0] * stride).coerceIn(0f, size) / size * invScaleX).coerceIn(0f, 1f)
                val y1 = ((cy - bbox[1] * stride).coerceIn(0f, size) / size * invScaleY).coerceIn(0f, 1f)
                val x2 = ((cx + bbox[2] * stride).coerceIn(0f, size) / size * invScaleX).coerceIn(0f, 1f)
                val y2 = ((cy + bbox[3] * stride).coerceIn(0f, size) / size * invScaleY).coerceIn(0f, 1f)
                if (!x1.isFinite() || !y1.isFinite() || !x2.isFinite() || !y2.isFinite() || !(x2 > x1 && y2 > y1)) {
                    continue
                }

                val landmarks = if (
                    contract.supportsFivePointLandmarks &&
                    kps != null &&
                    kps.size > i &&
                    kps[i].size >= 10 &&
                    (0 until 10).all { kps[i][it].isFinite() }
                ) {
                    val kp = kps[i]
                    FloatArray(10) { j ->
                        val axis = j % 2
                        val base = if (axis == 0) cx else cy
                        val invScale = if (axis == 0) invScaleX else invScaleY
                        (((base + kp[j] * stride).coerceIn(0f, size)) / size * invScale).coerceIn(0f, 1f)
                    }
                } else {
                    null
                }
                faces.add(ScrfdDetection(createRectF(x1, y1, x2, y2), score, landmarks))
            }
        }
        if (matchedStrides == 0) {
            throw IllegalStateException("导入 SCRFD 输出缺少期望的 stride 张量 (outputCount=${outputs.size})")
        }
        Log.d(TAG, "导入 SCRFD 解码候选人脸数: ${faces.size}")
        return nms(faces).map {
            FaceProvider.DetectedFace(it.box, FloatArray(embeddingDim), it.landmarks)
        }
    }

    private fun nms(detections: List<ScrfdDetection>, thresh: Float = DET_NMS_THRESHOLD): List<ScrfdDetection> {
        val sorted = detections.sortedByDescending { it.score }.toMutableList()
        val result = mutableListOf<ScrfdDetection>()
        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0)
            result.add(best)
            val iter = sorted.iterator()
            while (iter.hasNext()) {
                if (iou(best.box, iter.next().box) > thresh) iter.remove()
            }
        }
        return result
    }

    private fun iou(a: RectF, b: RectF): Float {
        val x1 = maxOf(a.left, b.left); val y1 = maxOf(a.top, b.top)
        val x2 = minOf(a.right, b.right); val y2 = minOf(a.bottom, b.bottom)
        val inter = maxOf(0f, x2 - x1) * maxOf(0f, y2 - y1)
        val aA = (a.right - a.left).coerceAtLeast(0f) * (a.bottom - a.top).coerceAtLeast(0f)
        val aB = (b.right - b.left).coerceAtLeast(0f) * (b.bottom - b.top).coerceAtLeast(0f)
        return inter / (aA + aB - inter + 1e-6f)
    }

    internal fun asSingleEmbedding(value: Any?, expectedDim: Int): FloatArray? = when (value) {
        is FloatArray -> value.takeIf { it.size == expectedDim }
        is Array<*> -> (value.singleOrNull() as? FloatArray)?.takeIf { it.size == expectedDim }
        else -> null
    }

    internal fun asRows(value: Any?): Array<FloatArray>? {
        val rows: Array<*> = when (value) {
            is Array<*> -> when (value.firstOrNull()) {
                is FloatArray -> value
                is Array<*> -> value.singleOrNull() as? Array<*> ?: return null
                else -> return null
            }
            else -> return null
        }
        val parsed = ArrayList<FloatArray>(rows.size)
        var expectedWidth = -1
        for (row in rows) {
            val floatRow = (row as? FloatArray)?.takeIf { it.isNotEmpty() } ?: return null
            if (expectedWidth == -1) {
                expectedWidth = floatRow.size
            } else if (floatRow.size != expectedWidth) {
                return null
            }
            parsed += floatRow
        }
        return parsed.toTypedArray()
    }

    internal fun l2Normalize(vec: FloatArray): FloatArray {
        if (vec.isEmpty()) throw IllegalStateException("ArcFace 输出嵌入为空")
        var sumSq = 0.0
        for (v in vec) {
            if (!v.isFinite()) throw IllegalStateException("ArcFace 输出包含非有限值: $v")
            sumSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(sumSq)
        if (!norm.isFinite() || norm <= 1e-6) {
            throw IllegalStateException("ArcFace 输出嵌入模长过小: $norm")
        }
        return FloatArray(vec.size) { i -> (vec[i].toDouble() / norm).toFloat() }
    }
}
