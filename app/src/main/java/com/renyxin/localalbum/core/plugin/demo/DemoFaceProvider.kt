package com.renyxin.localalbum.core.plugin.demo

import android.graphics.Bitmap
import android.graphics.RectF
import com.renyxin.localalbum.core.image.RobustImageDecode
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Demo 人脸检测 Provider — 基于肤色启发式的简单人脸定位。
 *
 * 提供 `demo:simple_face` 作为人脸槽位的第二选项，演示 Provider 切换能力。
 * 实际人脸检测仍建议使用 `builtin:mlkit` 以获得更好的精度。
 */
class DemoFaceProvider internal constructor(
    private val bitmapDecoder: (File) -> Bitmap?,
) : FaceProvider {

    constructor() : this(
        bitmapDecoder = { file ->
            try {
                RobustImageDecode.decodeFileWithExif(file, maxDim = MAX_DECODE_DIM)
            } catch (_: Exception) {
                null
            }
        },
    )

    companion object {
        private const val MAX_DECODE_DIM = 256
        private const val DEMO_EMBEDDING_DIM = 8

        internal fun createUnitDemoEmbedding(): FloatArray {
            val unitValue = (1.0 / sqrt(DEMO_EMBEDDING_DIM.toDouble())).toFloat()
            return FloatArray(DEMO_EMBEDDING_DIM) { unitValue }
        }

        private fun createRectF(left: Float, top: Float, right: Float, bottom: Float): RectF =
            RectF(left, top, right, bottom).apply {
                this.left = left
                this.top = top
                this.right = right
                this.bottom = bottom
            }
    }

    override val providerId = "demo:simple_face"
    override val displayName = "简易人脸检测 (Demo)"
    override val embeddingDim = DEMO_EMBEDDING_DIM // 简化嵌入

    override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = withContext(Dispatchers.IO) {
        val bitmap = bitmapDecoder(file) ?: return@withContext emptyList()
        val w: Int
        val h: Int
        val pixels: IntArray
        try {
            w = bitmap.width
            h = bitmap.height
            if (w <= 0 || h <= 0) return@withContext emptyList()
            pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }

        // 肤色范围: R > 95, G > 40, B > 20, R > G, R > B, |R-G| > 15
        var skinCount = 0
        var sumX = 0f
        var sumY = 0f

        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = pixels[y * w + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                if (r > 95 && g > 40 && b > 20 && r > g && r > b && abs(r - g) > 15) {
                    skinCount++
                    sumX += x
                    sumY += y
                }
            }
        }

        if (skinCount == 0 || skinCount < w * h * 0.01f) return@withContext emptyList()

        val cx = sumX / skinCount / w
        val cy = sumY / skinCount / h

        listOf(
            FaceProvider.DetectedFace(
                box = createRectF(
                    (cx - 0.15f).coerceIn(0f, 1f),
                    (cy - 0.2f).coerceIn(0f, 1f),
                    (cx + 0.15f).coerceIn(0f, 1f),
                    (cy + 0.2f).coerceIn(0f, 1f),
                ),
                embedding = createUnitDemoEmbedding(),
            ),
        )
    }

    override suspend fun release() {}
}
