package com.renyxin.localalbum.core.analysis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceContour
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.sqrt

/**
 * 人脸检测器（Phase 3.3 人脸聚类）。
 *
 * 基于 ML Kit Face Detection 实现端侧人脸检测，并提取可用于聚类的特征向量。
 *
 * 特征提取策略：
 * ML Kit 免费版不直接输出 128D/512D 嵌入向量，因此采用**几何特征 + 归一化坐标**方案：
 * - 5 个关键点（眼·鼻·嘴·耳）的归一化坐标（相对人脸框，10 维）
 * - 关键点间距离比例（眼距/框宽、嘴鼻距/框高 等，6 维）
 * - 人脸框宽高比（1 维）
 * - 轮廓点统计特征（均值·方差，4 维）
 *
 * 合计 21 维特征向量，经 L2 归一化后用于 DBSCAN 聚类。
 * 该方案对同一人不同表情/角度的鲁棒性有限，但完全离线、零额外模型体积，
 * 适合作为 v1 基线；后续可替换为 TFLite FaceNet 模型以提升精度。
 */
class FaceDetector internal constructor(
    @Suppress("unused") private val context: Context,
    private val extractEmbeddings: Boolean,
    private val bitmapDecoder: suspend (File) -> Bitmap?,
    private val clientFactory: () -> MlKitFaceClient,
) {
    @JvmOverloads
    constructor(
        context: Context,
        extractEmbeddings: Boolean = true,
    ) : this(
        context = context,
        extractEmbeddings = extractEmbeddings,
        bitmapDecoder = ::defaultDecodeBitmap,
        clientFactory = { RealMlKitFaceClient(createMlKitDetector(extractEmbeddings)) },
    )

    internal interface MlKitFaceClient : AutoCloseable {
        suspend fun detect(bitmap: Bitmap): List<Face>
    }

    private class RealMlKitFaceClient(
        private val delegate: com.google.mlkit.vision.face.FaceDetector,
    ) : MlKitFaceClient {
        override suspend fun detect(bitmap: Bitmap): List<Face> {
            val image = InputImage.fromBitmap(bitmap, 0)
            return suspendCancellableCoroutine { cont ->
                delegate.process(image)
                    .addOnSuccessListener { faces -> if (cont.isActive) cont.resume(faces) }
                    .addOnFailureListener { e ->
                        Log.w(TAG, "ML Kit 人脸检测失败", e)
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                    .addOnCanceledListener {
                        if (cont.isActive) cont.cancel()
                    }
            }
        }

        override fun close() {
            delegate.close()
        }
    }

    private class ClientLease(val client: MlKitFaceClient) {
        var inFlight: Int = 0
        var closePending: Boolean = false
        var closed: Boolean = false
    }

    companion object {
        private const val TAG = "FaceDetector"

        /** 特征向量维度 */
        const val EMBEDDING_DIM = 21

        /** 输入图像最大边长（控制内存与精度平衡） */
        private const val MAX_INPUT_DIM = 640

        /** ML Kit MobileVisionBase.processBase 要求的最小宽高（像素） */
        internal const val MIN_INPUT_DIM = 32

        private suspend fun defaultDecodeBitmap(file: File): Bitmap? =
            AnalysisBitmapResolver.decodeForAnalysis(
                originalFile = file,
                maxDim = MAX_INPUT_DIM,
                minAcceptableCacheDim = MAX_INPUT_DIM,
                allowVideoPoster = true,
                allowCroppedGridFallback = false,
            )

        private fun createMlKitDetector(extractEmbeddings: Boolean): com.google.mlkit.vision.face.FaceDetector =
            FaceDetection.getClient(
                FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .setLandmarkMode(
                        if (extractEmbeddings) {
                            FaceDetectorOptions.LANDMARK_MODE_ALL
                        } else {
                            FaceDetectorOptions.LANDMARK_MODE_NONE
                        },
                    )
                    .setContourMode(
                        if (extractEmbeddings) {
                            FaceDetectorOptions.CONTOUR_MODE_ALL
                        } else {
                            FaceDetectorOptions.CONTOUR_MODE_NONE
                        },
                    )
                    .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                    .setMinFaceSize(0.15f)
                    .build(),
            )

        internal fun createRectF(left: Float, top: Float, right: Float, bottom: Float): RectF =
            RectF(left, top, right, bottom).apply {
                this.left = left
                this.top = top
                this.right = right
                this.bottom = bottom
            }

        internal fun normalizePixelBox(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            imgW: Float,
            imgH: Float,
        ): RectF? {
            if (
                !left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite() ||
                !imgW.isFinite() || !imgH.isFinite() || imgW <= 0f || imgH <= 0f
            ) {
                return null
            }
            val nLeft = (left / imgW).coerceIn(0f, 1f)
            val nTop = (top / imgH).coerceIn(0f, 1f)
            val nRight = (right / imgW).coerceIn(0f, 1f)
            val nBottom = (bottom / imgH).coerceIn(0f, 1f)
            if (nRight <= nLeft || nBottom <= nTop) return null
            return createRectF(nLeft, nTop, nRight, nBottom)
        }

        internal fun extractGeometricEmbedding(
            boxLeft: Float,
            boxTop: Float,
            boxRight: Float,
            boxBottom: Float,
            leftEye: PointF?,
            rightEye: PointF?,
            noseBase: PointF?,
            mouthLeft: PointF?,
            mouthRight: PointF?,
            leftEar: PointF?,
            rightEar: PointF?,
            contourPoints: List<PointF>?,
        ): FloatArray {
            val safeLeft = if (boxLeft.isFinite()) boxLeft else 0f
            val safeTop = if (boxTop.isFinite()) boxTop else 0f
            val safeRight = if (boxRight.isFinite()) boxRight else safeLeft
            val safeBottom = if (boxBottom.isFinite()) boxBottom else safeTop
            val boxW = (safeRight - safeLeft).coerceAtLeast(1e-3f)
            val boxH = (safeBottom - safeTop).coerceAtLeast(1e-3f)

            // 归一化关键点坐标（相对像素级人脸框）
            val le = normalizePoint(leftEye, safeLeft, safeTop, boxW, boxH)
            val re = normalizePoint(rightEye, safeLeft, safeTop, boxW, boxH)
            val n = normalizePoint(noseBase, safeLeft, safeTop, boxW, boxH)
            val ml = normalizePoint(mouthLeft, safeLeft, safeTop, boxW, boxH)
            val mr = normalizePoint(mouthRight, safeLeft, safeTop, boxW, boxH)
            val lear = normalizePoint(leftEar, safeLeft, safeTop, boxW, boxH)
            val rear = normalizePoint(rightEar, safeLeft, safeTop, boxW, boxH)

            // 关键点间距离比例
            val eyeDist = distance(le, re)
            val mouthWidth = distance(ml, mr)
            val noseToMouth = distance(n, midpoint(ml, mr))
            val earDist = distance(lear, rear)
            val eyeToNose = (distance(le, n) + distance(re, n)) / 2f
            val rawAspect = boxW / boxH
            val boxAspect = if (rawAspect.isFinite()) rawAspect.coerceIn(0.1f, 10f) else 1f

            // 轮廓统计特征
            val contourStats = computeContourStats(contourPoints, safeLeft, safeTop, boxW, boxH)

            val embedding = FloatArray(EMBEDDING_DIM)
            var idx = 0
            // 5 个关键点归一化坐标（左眼·右眼·鼻·嘴左·嘴右 = 10 维）
            idx = put(embedding, idx, le)
            idx = put(embedding, idx, re)
            idx = put(embedding, idx, n)
            idx = put(embedding, idx, ml)
            idx = put(embedding, idx, mr)
            // 距离比例特征（6 维）
            embedding[idx++] = eyeDist
            embedding[idx++] = mouthWidth
            embedding[idx++] = noseToMouth
            embedding[idx++] = earDist
            embedding[idx++] = eyeToNose
            embedding[idx++] = boxAspect
            // 轮廓统计（4 维）
            embedding[idx++] = contourStats[0]
            embedding[idx++] = contourStats[1]
            embedding[idx++] = contourStats[2]
            embedding[idx] = contourStats[3]

            // L2 归一化（保留 EMBEDDING_DIM = 21 兼容性）
            return l2Normalize(embedding)
        }

        internal fun computeContourStats(
            points: List<PointF>?,
            boxLeft: Float,
            boxTop: Float,
            boxW: Float,
            boxH: Float,
        ): FloatArray {
            if (points.isNullOrEmpty()) return floatArrayOf(0.5f, 0.5f, 0.1f, 0.1f)
            val xs = DoubleArray(points.size)
            val ys = DoubleArray(points.size)
            var sumX = 0.0
            var sumY = 0.0
            for (i in points.indices) {
                val p = points[i]
                val nx = normalizeAxis(p.x, boxLeft, boxW).toDouble()
                val ny = normalizeAxis(p.y, boxTop, boxH).toDouble()
                xs[i] = nx
                ys[i] = ny
                sumX += nx
                sumY += ny
            }
            val count = points.size.toDouble()
            val meanX = sumX / count
            val meanY = sumY / count
            var varX = 0.0
            var varY = 0.0
            for (i in points.indices) {
                val dx = xs[i] - meanX
                val dy = ys[i] - meanY
                varX += dx * dx
                varY += dy * dy
            }
            return floatArrayOf(
                meanX.toFloat(),
                meanY.toFloat(),
                (varX / count).toFloat(),
                (varY / count).toFloat(),
            )
        }

        internal fun l2Normalize(vec: FloatArray): FloatArray {
            var sumSq = 0.0
            for (i in vec.indices) {
                val v = vec[i]
                if (!v.isFinite()) {
                    vec[i] = 0f
                } else {
                    val d = v.toDouble()
                    sumSq += d * d
                }
            }
            val norm = sqrt(sumSq)
            if (!norm.isFinite() || norm <= 1e-6) {
                return FloatArray(vec.size)
            }
            for (i in vec.indices) {
                vec[i] = (vec[i].toDouble() / norm).toFloat()
            }
            return vec
        }

        private fun normalizeAxis(coord: Float, origin: Float, span: Float): Float {
            if (!coord.isFinite() || !origin.isFinite() || !span.isFinite() || span <= 0f) return 0.5f
            val normalized = (coord - origin) / span
            return if (normalized.isFinite()) normalized.coerceIn(0f, 1f) else 0.5f
        }

        private fun normalizePoint(
            pos: PointF?,
            boxLeft: Float,
            boxTop: Float,
            boxW: Float,
            boxH: Float,
        ): FloatArray {
            if (pos == null) return floatArrayOf(0.5f, 0.5f)
            return floatArrayOf(
                normalizeAxis(pos.x, boxLeft, boxW),
                normalizeAxis(pos.y, boxTop, boxH),
            )
        }

        private fun distance(a: FloatArray, b: FloatArray): Float {
            val dx = (a[0] - b[0]).toDouble()
            val dy = (a[1] - b[1]).toDouble()
            val dist = sqrt(dx * dx + dy * dy).toFloat()
            return if (dist.isFinite()) dist else 0f
        }

        private fun midpoint(a: FloatArray, b: FloatArray): FloatArray =
            floatArrayOf((a[0] + b[0]) / 2f, (a[1] + b[1]) / 2f)

        private fun put(target: FloatArray, offset: Int, point: FloatArray): Int {
            target[offset] = point[0]
            target[offset + 1] = point[1]
            return offset + 2
        }
    }

    private val detectorLock = Any()
    private var activeLease: ClientLease? = null

    private fun acquireLease(): ClientLease = synchronized(detectorLock) {
        val lease = activeLease?.takeIf { !it.closePending } ?: ClientLease(clientFactory()).also {
            activeLease = it
        }
        lease.inFlight++
        lease
    }

    private fun releaseLease(lease: ClientLease) {
        val shouldClose = synchronized(detectorLock) {
            lease.inFlight = (lease.inFlight - 1).coerceAtLeast(0)
            if (lease.closePending && lease.inFlight == 0 && !lease.closed) {
                lease.closed = true
                true
            } else {
                false
            }
        }
        if (shouldClose) {
            runCatching { lease.client.close() }
        }
    }

    /**
     * 单张图片的人脸检测结果。
     *
     * @param filePath 图片路径
     * @param faces 检测到的人脸列表（含边界框与特征向量）
     */
    data class DetectionResult(
        val filePath: String,
        val faces: List<DetectedFace>,
    )

    internal data class DetectionWithSource(
        val result: DetectionResult,
        val sourceBitmap: Bitmap?,
    )

    /**
     * 检测到的单个人脸。
     *
     * @param box 归一化边界框（相对图片宽高，0~1）
     * @param embedding 特征向量（L2 归一化）
     */
    data class DetectedFace(
        val box: RectF,
        val embedding: FloatArray,
    )

    /**
     * 检测单张图片中的人脸。
     *
     * @param file 图片文件
     * @return 检测结果，若文件不存在或无法解码则返回空 faces 列表；ML Kit 推理或取消异常将向上传播
     */
    suspend fun detect(file: File): DetectionResult = detectWithSource(file).result

    internal suspend fun detectWithSource(file: File): DetectionWithSource = withContext(Dispatchers.IO) {
        val filePath = file.absolutePath
        if (!file.exists()) {
            return@withContext DetectionWithSource(DetectionResult(filePath, emptyList()), null)
        }

        val bitmap = bitmapDecoder(file) ?: run {
            Log.w(TAG, "无法解码图片: $filePath")
            return@withContext DetectionWithSource(DetectionResult(filePath, emptyList()), null)
        }
        if (bitmap.isRecycled || bitmap.width < MIN_INPUT_DIM || bitmap.height < MIN_INPUT_DIM) {
            return@withContext DetectionWithSource(DetectionResult(filePath, emptyList()), null)
        }

        val mlFaces = detectAsync(bitmap)

        val imgW = bitmap.width.toFloat()
        val imgH = bitmap.height.toFloat()

        val detected = mlFaces.mapNotNull { face ->
            val bb = face.boundingBox
            val pixelLeft = bb.left.toFloat()
            val pixelTop = bb.top.toFloat()
            val pixelRight = bb.right.toFloat()
            val pixelBottom = bb.bottom.toFloat()
            if (pixelRight <= pixelLeft || pixelBottom <= pixelTop) return@mapNotNull null

            val normalizedBox = normalizePixelBox(pixelLeft, pixelTop, pixelRight, pixelBottom, imgW, imgH)
                ?: return@mapNotNull null
            val embedding = if (extractEmbeddings) {
                val pixelBox = createRectF(pixelLeft, pixelTop, pixelRight, pixelBottom)
                extractEmbedding(face, pixelBox)
            } else {
                FloatArray(0)
            }
            DetectedFace(normalizedBox, embedding)
        }

        DetectionWithSource(
            result = DetectionResult(filePath, detected),
            sourceBitmap = if (detected.isNotEmpty()) bitmap else null,
        )
    }

    /**
     * 从 ML Kit [Face] 对象提取特征向量（[pixelBox] 必须为与 ML Kit 关键点/轮廓一致的像素坐标系）。
     */
    private fun extractEmbedding(face: Face, pixelBox: RectF): FloatArray {
        return extractGeometricEmbedding(
            boxLeft = pixelBox.left,
            boxTop = pixelBox.top,
            boxRight = pixelBox.right,
            boxBottom = pixelBox.bottom,
            leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position,
            rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position,
            noseBase = face.getLandmark(FaceLandmark.NOSE_BASE)?.position,
            mouthLeft = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position,
            mouthRight = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position,
            leftEar = face.getLandmark(FaceLandmark.LEFT_EAR)?.position,
            rightEar = face.getLandmark(FaceLandmark.RIGHT_EAR)?.position,
            contourPoints = face.getContour(FaceContour.FACE)?.points,
        )
    }

    private suspend fun detectAsync(bitmap: Bitmap): List<Face> {
        val lease = acquireLease()
        return try {
            lease.client.detect(bitmap)
        } finally {
            releaseLease(lease)
        }
    }

    /**
     * 释放检测器资源；若有并发检测仍在执行，将延迟至最后一次在途推理结束后关闭旧客户端，
     * 后续再次调用 [detect] 时将按需惰性重建新客户端。
     */
    fun close() {
        val leaseToClose = synchronized(detectorLock) {
            val current = activeLease ?: return@synchronized null
            activeLease = null
            current.closePending = true
            if (current.inFlight == 0 && !current.closed) {
                current.closed = true
                current
            } else {
                null
            }
        }
        if (leaseToClose != null) {
            runCatching { leaseToClose.client.close() }
        }
    }
}
