package com.renyxin.localalbum.core.analysis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * OCR 文字识别提供器，封装 ML Kit Text Recognition。
 *
 * 同时支持拉丁语系 (TextRecognizerOptions.DEFAULT)
 * 与中文 (ChineseTextRecognizerOptions) 识别。
 */
class OcrProvider(private val context: Context) {

    /**
     * OCR 识别结果。
     */
    data class OcrResult(
        /** 识别的全部文字 */
        val fullText: String,
        /** 文本行列表 */
        val lines: List<String>,
        /** 文本块列表 */
        val blocks: List<TextBlock>,
        /** 置信度估算 (0 - 1) */
        val averageConfidence: Float,
    )

    data class TextBlock(
        val text: String,
        val lines: List<String>,
        val confidence: Float,
    )

    @Volatile private var latinInitialized = false
    @Volatile private var chineseInitialized = false

    /**
     * 拉丁语系识别器 (懒加载)。
     */
    private val latinRecognizer by lazy {
        latinInitialized = true
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    /**
     * 中文识别器 (懒加载，开销较大)。
     */
    private val chineseRecognizer by lazy {
        chineseInitialized = true
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * 对图像文件执行 OCR 识别。
     *
     * @param file 图像文件
     * @param preferChinese 是否优先使用中文识别器（默认 false 用拉丁）
     */
    suspend fun recognize(file: File, preferChinese: Boolean = false): OcrResult? =
        withContext(Dispatchers.IO) {
            val bitmap = decodeBitmap(file) ?: return@withContext null
            try {
                val inputImage = InputImage.fromBitmap(bitmap, 0)
                val recognizer = if (preferChinese) chineseRecognizer else latinRecognizer

                val visionText = suspendCancellableCoroutine { cont ->
                    recognizer.process(inputImage)
                        .addOnSuccessListener { result -> cont.resume(result) }
                        .addOnFailureListener { e ->
                            // 中文识别器失败时降级为拉丁
                            if (preferChinese && e.message?.contains("not downloaded") == true) {
                                latinRecognizer.process(inputImage)
                                    .addOnSuccessListener { result -> cont.resume(result) }
                                    .addOnFailureListener { cont.resumeWithException(it) }
                            } else {
                                cont.resumeWithException(e)
                            }
                        }
                }

                val lines = visionText.textBlocks.flatMap { block ->
                    block.lines.map { it.text }
                }
                val blocks = visionText.textBlocks.map { block ->
                    val validConfs = block.lines.map { it.confidence }.filter { it.isFinite() }
                    val blockConf = if (validConfs.isNotEmpty()) validConfs.average().toFloat() else 0f
                    TextBlock(
                        text = block.text,
                        lines = block.lines.map { it.text },
                        confidence = blockConf,
                    )
                }
                val avgConfidence = if (blocks.isNotEmpty()) {
                    blocks.map { it.confidence }.average().toFloat()
                } else 0f

                OcrResult(
                    fullText = visionText.text,
                    lines = lines,
                    blocks = blocks,
                    averageConfidence = avgConfidence,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    /** 释放已初始化的 ML Kit 识别器句柄。 */
    fun close() {
        if (latinInitialized) runCatching { latinRecognizer.close() }
        if (chineseInitialized) runCatching { chineseRecognizer.close() }
    }

    private fun decodeBitmap(file: File): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null

        var sampleSize = 1
        while (options.outWidth / sampleSize > MAX_RECOGNITION_DIMENSION
            || options.outHeight / sampleSize > MAX_RECOGNITION_DIMENSION
        ) {
            sampleSize *= 2
        }

        // 16-bit PNG 会解码为 RGBA_F16，强制 8 位（详见 InsightFaceProvider）
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
                else -> return decoded
            }
        }
        return runCatching {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        }.getOrDefault(decoded)
    }

    companion object {
        /** 识别图片最大边长，控制内存和耗时 */
        const val MAX_RECOGNITION_DIMENSION = 1024
    }
}