package com.renyxin.localalbum.core.analysis

import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 图像质量评分引擎。
 *
 * 对照片进行多维度客观质量评估，产生 0.0~1.0 的综合评分：
 * - [blurScore]: 拉普拉斯方差模糊检测 (占用权重 0.40)
 * - [exposureScore]: 亮度直方图曝光评估 (占用权重 0.25)
 * - [contrastScore]: RMS 对比度评估 (占用权重 0.20)
 * - [colorScore]: 饱和度和色彩丰富度 (占用权重 0.15)
 */
class QualityAnalyzer {

    /**
     * 质量分析结果。
     */
    data class QualityResult(
        /** 综合质量评分 (0.0~1.0)，越高越好 */
        val overall: Float,
        /** 清晰度评分 (Laplacian 方差归一化) */
        val blurScore: Float,
        /** 曝光评分 (亮度分布偏离中度灰的程度) */
        val exposureScore: Float,
        /** 对比度评分 (RMS 对比度) */
        val contrastScore: Float,
        /** 色彩丰富度评分 */
        val colorScore: Float,
        /** 是否过于模糊 */
        val isTooBlurry: Boolean,
    ) {
        companion object {
            /** 质量过低的阈值 */
            const val LOW_QUALITY_THRESHOLD = 0.25f
        }
    }

    /**
     * 分析指定图像文件的质量。
     *
     * 通过 [AnalysisBitmapResolver] 优先复用已解码的 1280px 预览图（或视频封面帧），
     * 并经 `RobustImageDecode` 统一兼容 16-bit PNG / HEIF / 异常色彩空间，
     * 避免裸 `BitmapFactory` 在高色深图上静默失败误判为 0 分模糊图。
     */
    suspend fun analyze(file: File): QualityResult = withContext(Dispatchers.IO) {
        val bitmap = AnalysisBitmapResolver.decodeForAnalysis(
            originalFile = file,
            maxDim = MAX_DIMENSION,
            minAcceptableCacheDim = MAX_DIMENSION,
            allowVideoPoster = true,
        ) ?: return@withContext QualityResult(0f, 0f, 0f, 0f, 0f, true)

        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            return@withContext QualityResult(0f, 0f, 0f, 0f, 0f, true)
        }
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        scorePixels(pixels, width, height)
    }

    /**
     * 纯像素质量评分入口（便于 JVM 单元测试直接验证）。
     *
     * 单遍遍历像素提取灰度并同时累加亮度一/二阶矩与 HSV 饱和度，
     * 零装箱集合分配、零冗余拉普拉斯整图缓冲区分配。
     */
    internal fun scorePixels(pixels: IntArray, width: Int, height: Int): QualityResult {
        val total = width * height
        if (total <= 0 || pixels.size < total) {
            return QualityResult(0f, 0f, 0f, 0f, 0f, true)
        }

        val gray = FloatArray(total)
        var lumSum = 0.0
        var lumSqSum = 0.0
        var satSum = 0.0
        val inv255 = 1f / 255f

        for (i in 0 until total) {
            val pixel = pixels[i]
            val r = ((pixel shr 16) and 0xFF) * inv255
            val g = ((pixel shr 8) and 0xFF) * inv255
            val b = (pixel and 0xFF) * inv255

            // Rec. 601 亮度
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            gray[i] = y
            lumSum += y.toDouble()
            lumSqSum += (y * y).toDouble()

            val maxVal = maxOf(r, maxOf(g, b))
            val minVal = minOf(r, minOf(g, b))
            if (maxVal > 0f) {
                satSum += ((maxVal - minVal) / maxVal).toDouble()
            }
        }

        val invTotal = 1.0 / total
        val avgLum = (lumSum * invTotal).toFloat()
        val lumVariance = ((lumSqSum * invTotal) - (avgLum * avgLum).toDouble()).coerceAtLeast(0.0)
        val rmsContrast = sqrt(lumVariance).toFloat()
        val avgSaturation = (satSum * invTotal).toFloat()

        val blurScore = evaluateBlur(gray, width, height)
        val exposureScore = (1f - abs(avgLum - IDEAL_LUMINANCE) * 2f).coerceIn(0f, 1f)
        val contrastScore = (rmsContrast / 0.3f).coerceIn(0f, 1f)
        val colorScore = (avgSaturation / 0.5f).coerceIn(0f, 1f)

        val overall = (
            blurScore * BLUR_WEIGHT +
                exposureScore * EXPOSURE_WEIGHT +
                contrastScore * CONTRAST_WEIGHT +
                colorScore * COLOR_WEIGHT
            ).coerceIn(0f, 1f)

        return QualityResult(
            overall = overall,
            blurScore = blurScore,
            exposureScore = exposureScore,
            contrastScore = contrastScore,
            colorScore = colorScore,
            isTooBlurry = blurScore < BLUR_THRESHOLD,
        )
    }

    // ---- 内部评分方法 ----

    /**
     * 拉普拉斯方差模糊评分（流式累加，不再分配整图 FloatArray 缓冲区）。
     * 值越大越清晰，归一化映射到 0~1。
     */
    private fun evaluateBlur(gray: FloatArray, width: Int, height: Int): Float {
        if (width < 3 || height < 3) return 0f
        var sum = 0.0
        var sumSq = 0.0
        var count = 0

        for (y in 1 until height - 1) {
            val rowOffset = y * width
            for (x in 1 until width - 1) {
                val idx = rowOffset + x
                val valLap = (
                    4f * gray[idx] -
                        gray[idx - 1] -
                        gray[idx + 1] -
                        gray[idx - width] -
                        gray[idx + width]
                    ).toDouble()
                sum += valLap
                sumSq += valLap * valLap
                count++
            }
        }

        if (count == 0) return 0f

        val mean = sum / count
        val variance = ((sumSq / count) - (mean * mean)).coerceAtLeast(0.0)

        // 归一化亮度 [0, 1] 下的拉普拉斯方差（等价 0..255 尺度 325，清晰图 0.5~1.0，模糊图 <0.15）
        return (variance / 0.005).toFloat().coerceIn(0f, 1f)
    }

    companion object {
        private const val MAX_DIMENSION = 512
        private const val IDEAL_LUMINANCE = 0.5f
        private const val BLUR_THRESHOLD = 0.15f

        // 权重分配
        private const val BLUR_WEIGHT = 0.40f
        private const val EXPOSURE_WEIGHT = 0.25f
        private const val CONTRAST_WEIGHT = 0.20f
        private const val COLOR_WEIGHT = 0.15f
    }
}