package com.renyxin.localalbum.core.plugin.extension

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.geometry.Geometry
import org.opencv.imgproc.Imgproc

/**
 * 人脸仿射对齐工具（换脸 Reactor 流水线核心组件）。
 *
 * 基于 SCRFD 检测的 5 关键点（左眼、右眼、鼻尖、嘴左、嘴右），
 * 使用 [FaceAlignmentMath.estimateSimilarity] 计算全 5 点最小二乘**相似变换**矩阵
 * （4 自由度：平移+旋转+各向同性缩放），与 InsightFace 官方 `face_align.norm_crop2`
 * 所用的 `skimage.transform.SimilarityTransform` 严格一致；避免 OpenCV `estimateAffinePartial2D`
 * 默认 RANSAC（阈值 3px）在微笑/大表情人像上将嘴角误判为外点导致嘴部错位与人脸缩放漂移。
 *
 * 标准模板尺寸：
 * - **ArcFace**（w600k_r50）：112×112，使用 insightface 官方 5 点模板
 * - **Inswapper**（inswapper_128）：128×128，ratio=1.0 无缩放，
 *   仅 X 轴整体偏移 +8（InsightFace C++ 原生居中：仅 X 偏移，Y 不动）。
 *
 * 同时支持逆变换（[invertAffine]），用于将换脸结果贴回原图坐标。
 *
 * ## OpenCV 5.0 API 说明
 * - `invertAffineTransform` 在 `org.opencv.geometry.Geometry` 类
 * - `warpAffine`/`GaussianBlur`/`ellipse`/`cvtColor` 在 `org.opencv.imgproc.Imgproc` 类
 */
object FaceAligner {

    /**
     * Inswapper 128×128 模板坐标（扁平 FloatArray）：参照 ReActor inswap.py:INSwapper.get，
     * `ratio = input_size[0]/128.0 = 1.0`，故 dst_pts = ARCFACE_STD_POINTS * 1.0 + [8,0]。
     * 即 112 模板【不缩放】，仅 X 轴整体偏移 8（InsightFace C++ 原生居中：仅 X 偏移，Y 不动）。
     */
    internal val INSWAPPER_TEMPLATE_128_COORDS: FloatArray = FloatArray(FaceAlignmentMath.ARCFACE_TEMPLATE_112.size) { i ->
        if (i % 2 == 0) FaceAlignmentMath.ARCFACE_TEMPLATE_112[i] + 8f else FaceAlignmentMath.ARCFACE_TEMPLATE_112[i]
    }

    /**
     * 将归一化关键点 [landmarks]（[x0,y0,...,x4,y4]，∈[0,1]）转换为原图像素坐标。
     */
    fun denormalizeLandmarks(landmarks: FloatArray, imgW: Int, imgH: Int): Array<Point> {
        require(landmarks.size >= 10) {
            "Landmarks must contain at least 10 values (5 points), got ${landmarks.size}"
        }
        require(imgW > 0 && imgH > 0) {
            "Image dimensions must be positive: ${imgW}x${imgH}"
        }
        for (i in 0 until 10) {
            require(landmarks[i].isFinite()) {
                "Landmark coordinate at index $i is non-finite: ${landmarks[i]}"
            }
        }
        return Array(5) { i ->
            Point((landmarks[i * 2] * imgW).toDouble(), (landmarks[i * 2 + 1] * imgH).toDouble())
        }
    }

    /**
     * 计算全 5 点最小二乘相似变换矩阵元素 `[a, -b, tx, b, a, ty]`（纯 Kotlin，便于 JVM 单测验证）。
     */
    internal fun computeAffineValues(srcPoints: Array<Point>, targetSize: Int): DoubleArray? {
        require(srcPoints.size == 5) {
            "Expected 5 source landmark points, got ${srcPoints.size}"
        }
        require(srcPoints.all { it.x.isFinite() && it.y.isFinite() }) {
            "Source landmark points contain non-finite coordinates"
        }
        val templateCoords = if (targetSize == 112) {
            FaceAlignmentMath.ARCFACE_TEMPLATE_112
        } else {
            INSWAPPER_TEMPLATE_128_COORDS
        }
        val srcCoords = FloatArray(10) { idx ->
            val pt = srcPoints[idx / 2]
            if (idx % 2 == 0) pt.x.toFloat() else pt.y.toFloat()
        }
        val similarity = FaceAlignmentMath.estimateSimilarity(srcCoords, templateCoords) ?: return null
        val a = similarity[0].toDouble()
        val b = similarity[1].toDouble()
        val tx = similarity[2].toDouble()
        val ty = similarity[3].toDouble()
        return doubleArrayOf(
            a, -b, tx,
            b, a, ty,
        )
    }

    /**
     * 计算相似变换矩阵（2×3，4 自由度，全 5 点最小二乘），将原图 5 关键点映射到标准模板。
     *
     * 与 InsightFace 官方 `face_align.norm_crop2`（`skimage.transform.SimilarityTransform`）
     * 数学完全等价，避免 OpenCV RANSAC 在微笑/非标准表情上误丢嘴角关键点。
     *
     * @return 2×3 `CV_64F` 仿射矩阵；若关键点退化返回 empty Mat（调用方需判空）。
     */
    fun computeAffineMatrix(srcPoints: Array<Point>, targetSize: Int): Mat {
        val values = computeAffineValues(srcPoints, targetSize) ?: return Mat()
        val mat = Mat(2, 3, CvType.CV_64F)
        mat.put(0, 0, *values)
        return mat
    }

    /**
     * 对 Bitmap 执行仿射变换，输出指定尺寸的对齐人脸。
     * borderMode 使用 [Imgproc.BORDER_CONSTANT]（值 0），与 ReActor `borderValue=0.0` 一致，
     * 避免 BORDER_REFLECT 在 crop 边缘引入镜像伪影。
     */
    fun warpAffine(bitmap: Bitmap, affineMatrix: Mat, targetSize: Int): Bitmap {
        val dst = warpAffineMat(bitmap, affineMatrix, targetSize)
        return try {
            matBGRToBitmap(dst)
        } finally {
            runCatching { dst.release() }
        }
    }

    /**
     * 对 Bitmap 执行仿射变换，输出指定尺寸的 BGR [Mat]（不转 Bitmap）。
     * 供换脸 diff-mask 贴回使用：需要对齐底图 Mat 与换脸 Mat 做逐像素差。
     */
    fun warpAffineMat(bitmap: Bitmap, affineMatrix: Mat, targetSize: Int): Mat {
        require(targetSize > 0) { "targetSize must be positive: $targetSize" }
        require(!affineMatrix.empty() && affineMatrix.rows() == 2 && affineMatrix.cols() == 3) {
            "Invalid affine matrix dimensions: ${affineMatrix.rows()}x${affineMatrix.cols()}"
        }
        val src = bitmapToMatBGR(bitmap)
        val dst = Mat()
        return try {
            Imgproc.warpAffine(
                src,
                dst,
                affineMatrix,
                Size(targetSize.toDouble(), targetSize.toDouble()),
                Imgproc.INTER_LINEAR,
                0 /* BORDER_CONSTANT */,
                org.opencv.core.Scalar.all(0.0),
            )
            dst
        } catch (t: Throwable) {
            runCatching { dst.release() }
            throw t
        } finally {
            runCatching { src.release() }
        }
    }

    /**
     * 计算仿射矩阵的逆矩阵（2×3），用于将换脸结果贴回原图坐标。
     * OpenCV 5.0: [Geometry.invertAffineTransform] 直接计算 2×3 仿射矩阵的逆。
     */
    fun invertAffine(affineMatrix: Mat): Mat {
        require(!affineMatrix.empty() && affineMatrix.rows() == 2 && affineMatrix.cols() == 3) {
            "Invalid affine matrix dimensions: ${affineMatrix.rows()}x${affineMatrix.cols()}"
        }
        val inverted = Mat()
        return try {
            Geometry.invertAffineTransform(affineMatrix, inverted)
            inverted
        } catch (t: Throwable) {
            runCatching { inverted.release() }
            throw t
        }
    }

    // ---- Bitmap ↔ Mat 转换 ----

    /** Bitmap(ARGB) → Mat(BGR) */
    fun bitmapToMatBGR(bitmap: Bitmap): Mat {
        require(!bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0) {
            "Invalid bitmap for OpenCV conversion: recycled=${bitmap.isRecycled}, ${bitmap.width}x${bitmap.height}"
        }
        val needsCopy = bitmap.config != Bitmap.Config.ARGB_8888 && bitmap.config != Bitmap.Config.RGB_565
        val workingBitmap = if (needsCopy) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Failed to copy bitmap to ARGB_8888 for OpenCV conversion")
        } else {
            bitmap
        }
        val rgba = Mat()
        val bgr = Mat()
        return try {
            Utils.bitmapToMat(workingBitmap, rgba)
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            bgr
        } catch (t: Throwable) {
            runCatching { bgr.release() }
            throw t
        } finally {
            runCatching { rgba.release() }
            if (workingBitmap !== bitmap && !workingBitmap.isRecycled) {
                workingBitmap.recycle()
            }
        }
    }

    /** Mat(BGR) → Bitmap(ARGB) */
    fun matBGRToBitmap(mat: Mat): Bitmap {
        require(!mat.empty() && mat.cols() > 0 && mat.rows() > 0) {
            "Invalid Mat for Bitmap conversion: empty=${mat.empty()}, ${mat.cols()}x${mat.rows()}"
        }
        val rgba = Mat()
        return try {
            Imgproc.cvtColor(mat, rgba, Imgproc.COLOR_BGR2RGBA)
            val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, bmp)
            bmp
        } finally {
            runCatching { rgba.release() }
        }
    }
}
