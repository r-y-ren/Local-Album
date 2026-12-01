package com.renyxin.localalbum.core.plugin.capability

import android.graphics.Bitmap
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 组合式 FaceProvider — 将独立的 [FaceDetector] 和 [FaceEmbedder] 组合为 [FaceProvider]（Phase 3）。
 *
 * 职责：
 * 1. 调用 [FaceDetector.detect] 获取人脸边界框
 * 2. 逐框裁剪人脸区域
 * 3. 调用 [FaceEmbedder.embed] 提取嵌入
 * 4. 返回 `List<DetectedFace>` 供 [FaceStage] 使用
 *
 * 这样用户可自由组合检测器和嵌入器（如 YOLO-Face + ArcFace），
 * 而 Pipeline 则通过统一的 [FaceProvider] 接口消费。
 *
 * @param detector 人脸检测器
 * @param embedder 人脸嵌入提取器
 */
class ComposedFaceProvider internal constructor(
    private val detector: FaceDetector,
    private val embedder: FaceEmbedder,
    override val providerId: String,
    private val bitmapDecoder: suspend (File) -> Bitmap?,
    private val bitmapCropper: (Bitmap, Int, Int, Int, Int) -> Bitmap,
) : FaceProvider {

    constructor(
        detector: FaceDetector,
        embedder: FaceEmbedder,
        providerId: String = "${detector.detectorId}+${embedder.embedderId}",
    ) : this(
        detector = detector,
        embedder = embedder,
        providerId = providerId,
        bitmapDecoder = ::defaultDecodeBitmap,
        bitmapCropper = { src, left, top, width, height ->
            Bitmap.createBitmap(src, left, top, width, height)
        },
    )

    companion object {
        private const val MAX_DECODE_DIM = 1024

        private suspend fun defaultDecodeBitmap(file: File): Bitmap? = withContext(Dispatchers.IO) {
            AnalysisBitmapResolver.decodeForAnalysis(
                originalFile = file,
                maxDim = MAX_DECODE_DIM,
                minAcceptableCacheDim = 640,
                allowVideoPoster = true,
                allowCroppedGridFallback = false,
            )
        }
    }

    override val displayName: String = "${detector.displayName} + ${embedder.displayName}"
    override val embeddingDim: Int = embedder.embeddingDim

    override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> =
        detectFacesWithSource(file).faces

    override suspend fun detectFacesWithSource(file: File): FaceProvider.DetectionWithSource {
        // Step 1: 检测人脸框
        val boxes = detector.detect(file)
        if (boxes.isEmpty()) return FaceProvider.DetectionWithSource(emptyList(), null)

        // Step 2: 方向感知解码图像（与检测器坐标系保持 EXIF 一致；已检测到人脸却解码失败必须抛错，避免清空旧人脸）
        val bitmap = bitmapDecoder(file)
            ?: throw IllegalStateException("Failed to decode image for face embedding: ${file.absolutePath}")
        if (bitmap.width <= 0 || bitmap.height <= 0) {
            throw IllegalStateException(
                "Decoded bitmap has invalid dimensions (${bitmap.width}x${bitmap.height}): ${file.absolutePath}",
            )
        }
        val result = mutableListOf<FaceProvider.DetectedFace>()

        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()

        for (box in boxes) {
            if (
                !box.left.isFinite() || !box.top.isFinite() ||
                !box.right.isFinite() || !box.bottom.isFinite()
            ) {
                continue
            }
            // Step 3: 安全裁剪人脸区域
            val left = (box.left * w).toInt().coerceIn(0, bitmap.width)
            val top = (box.top * h).toInt().coerceIn(0, bitmap.height)
            val right = (box.right * w).toInt().coerceIn(left, bitmap.width)
            val bottom = (box.bottom * h).toInt().coerceIn(top, bitmap.height)

            if (right <= left || bottom <= top) continue

            val crop = bitmapCropper(bitmap, left, top, right - left, bottom - top)

            // Step 4: 提取嵌入（模型/ONNX/取消异常向上透传，不得静默吞掉导致人脸被清空）
            val embedding = embedder.embed(crop)

            if (embedding != null) {
                result.add(FaceProvider.DetectedFace(box = box, embedding = embedding))
            }
        }

        // 不显式 recycle sourceBitmap：调用方（如 FaceStage）会复用其裁剪头像，交由 GC 回收避免 SIGBUS 竞态。
        return FaceProvider.DetectionWithSource(
            faces = result,
            sourceBitmap = if (result.isNotEmpty()) bitmap else null,
        )
    }

    override suspend fun release() {
        var firstError: Throwable? = null
        try {
            detector.release()
        } catch (t: Throwable) {
            firstError = t
        }
        try {
            embedder.release()
        } catch (t: Throwable) {
            if (firstError == null) {
                firstError = t
            } else if (t is CancellationException && firstError !is CancellationException) {
                t.addSuppressed(firstError)
                firstError = t
            } else {
                firstError.addSuppressed(t)
            }
        }
        firstError?.let { throw it }
    }
}
