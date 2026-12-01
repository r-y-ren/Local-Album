package com.renyxin.localalbum.core.plugin.capability.builtin

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.renyxin.localalbum.core.analysis.FaceDetector
import com.renyxin.localalbum.core.analysis.FacePrototypePolicy
import com.renyxin.localalbum.core.plugin.capability.FaceEmbedder
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * 基于 ML Kit 的人脸嵌入提取器（21 维几何特征）— Phase 3 拆分。
 *
 * 使用 ML Kit 的关键点坐标 + 距离比例 + 轮廓统计构建几何嵌入向量，
 * 适合快速本地聚类。检测功能已拆分到 [MlKitFaceDetector]。
 *
 * @see MlKitFaceDetector ML Kit 人脸检测器
 */
class MlKitFaceEmbedder internal constructor(
    private val context: Context,
    private val detectFile: suspend (File) -> FaceDetector.DetectionResult,
    private val closeDetector: () -> Unit,
) : FaceEmbedder {

    constructor(context: Context) : this(
        context = context,
        detector = FaceDetector(context, extractEmbeddings = true),
    )

    internal constructor(context: Context, detector: FaceDetector) : this(
        context = context,
        detectFile = detector::detect,
        closeDetector = detector::close,
    )

    companion object {
        private const val TAG = "MlKitFaceEmbedder"
        private val tempSeq = AtomicLong(0L)
    }

    override val embedderId = "builtin:mlkit"
    override val displayName = "ML Kit 几何嵌入 (21-dim)"
    override val embeddingDim = FaceDetector.EMBEDDING_DIM // 21

    override suspend fun embed(faceCrop: Bitmap): FloatArray? {
        if (
            faceCrop.isRecycled ||
            faceCrop.width < FaceDetector.MIN_INPUT_DIM ||
            faceCrop.height < FaceDetector.MIN_INPUT_DIM
        ) {
            return null
        }
        val cacheDir = context.cacheDir ?: return null
        cacheDir.mkdirs()
        val tmpFile = File(cacheDir, "mlkit_face_embed_${System.nanoTime()}_${tempSeq.incrementAndGet()}.jpg")
        // ML Kit 的嵌入提取依赖其人脸检测流程中的关键点信息，
        // 这里采用简化方式：对整个图像执行一次检测，返回第一个检测到的人脸的嵌入。
        // 实际应用中，检测和嵌入在 ML Kit 中是一体的，这里只是为了接口分离。
        return try {
            val compressed = FileOutputStream(tmpFile).use { out ->
                faceCrop.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            if (!compressed) return null

            val result = detectFile(tmpFile)
            val embedding = result.faces.firstOrNull()?.embedding
            if (
                embedding != null &&
                embedding.size == embeddingDim &&
                FacePrototypePolicy.isValidEmbedding(embedding)
            ) {
                embedding.copyOf()
            } else {
                null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "ML Kit 人脸嵌入提取失败", e)
            null
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    override suspend fun release() {
        closeDetector()
    }
}
