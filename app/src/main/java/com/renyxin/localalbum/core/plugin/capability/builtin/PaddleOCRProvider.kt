package com.renyxin.localalbum.core.plugin.capability.builtin

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.renyxin.localalbum.core.image.DbBoxGeometry
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PaddleOCR Provider — 使用 PP-OCRv6 (检测) + PP-OCRv5 (识别) ONNX 模型。
 *
 * 双模型串联：
 * 1. PP-OCRv6_small_det_infer/inference.onnx → DB 检测文字区域（二值化 + 连通域 + 行分裂
 *    + 旋转最小外接矩形 + 均分过滤 + unclip 外扩，见 [DbBoxGeometry]）
 * 2. PP-OCRv5_mobile_rec_infer/inference.onnx → CTC 识别文字内容（ppocrv5_dict.txt 字典）
 *
 * 字典位于 assets/ppocrv5_dict.txt（每行一个字符，18383 条），CTC blank 位于 index 0（PaddleOCR CTCLabelDecode 约定）。
 */
class PaddleOCRProvider(
    private val modelManager: ModelManager,
    private val context: Context,
) : OcrProvider {

    companion object {
        private const val TAG = "PaddleOCR"
        const val DET_MODEL_ID = "model:paddleocr_det"
        const val REC_MODEL_ID = "model:paddleocr_rec"
        /**
         * 检测输入长边上限（官方 DetResizeForTest limit_type=max 的取值）。
         * 检测模型 H/W 均为动态维度，输入按等比缩放到长边 960、宽高取 32 倍数后直接推理，
         * 不做方形填充。原 640 方案把整图压进 640²，照片/截图里的小字在检测图上只剩
         * 5~10px 高，DB 检不出来——是"画面文字大量漏检"的主因。
         */
        private const val DET_LIMIT_SIDE = 960
        // 修复：PP-OCRv5_mobile_rec 模型要求输入高度为 48（见 inference.yml RecResizeImg.image_shape: [3, 48, 320]），
        // 原值 32 导致 ONNX Runtime 报错 ORT_INVALID_ARGUMENT (Got: 32 Expected: 48)。
        private const val REC_IMG_H = 48
        /**
         * 识别输入宽度上限。宽度维度为动态（模型导出为 dynamic），按行宽等比缩放、
         * 无需填充；原固定 320 宽在行宽超过 6.7:1 后水平压扁，长文本行字形失真丢字。
         */
        private const val REC_IMG_MAX_W = 1280
        private const val DET_THRESH = 0.2f
        private const val MIN_BOX_AREA = 100
        /** 概率图坐标下检测框的最短边（官方 det_db_min_size≈3），滤表格线/下划线。 */
        private const val MIN_BOX_SIDE = 3
        private const val MIN_REC_BOX_WIDTH = 12
        private const val MIN_REC_BOX_HEIGHT = 10
        /**
         * DB unclip 外扩系数（对齐 PP-OCRv6_small_det inference.yml 的 unclip_ratio=1.4）：
         * DB 概率图是收缩过的文本区，按 offset = 面积×ratio/周长 外扩覆盖完整字形。
         */
        private const val UNCLIP_RATIO = 1.4f
        /** 框内平均概率阈值（对齐 PP-OCRv6_small_det inference.yml 的 box_thresh=0.45），过滤背景纹理误检。 */
        private const val BOX_SCORE_THRESH = 0.45f
        // 预处理等比缩放后短边/右侧的填充色 = ImageNet 均值（与官方"归一化后补 0"等价）
        /** OCR 解码源图的最长边上限：识别 crop 取自源图，上限直接决定小字可读性。 */
        private const val DECODE_MAX_DIM = 2048
        /**
         * 每图参与识别的文字区域上限。长截图/文档/海报常有上百个文字行，按面积
         * 截断会系统性丢小字行；mobile 级识别单次推理 ~20ms，64 个区域仍在秒级。
         */
        private const val MAX_TEXT_REGIONS = 64
        /** 文本行识别微批大小（按宽高比排序分桶，不支持动态 batch 时自动回退单行推理）。 */
        private const val REC_BATCH_SIZE = 4

        // 检测使用 PaddleOCR 官方 BGR 通道序 + ImageNet mean/std 归一化
        // （PP-OCRv6_small_det_infer/inference.yml: DecodeImage img_mode=BGR）
        private val DET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val DET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)
        private val DET_LUT_C0 = FloatArray(256) { (it / 255f - DET_MEAN[0]) / DET_STD[0] }
        private val DET_LUT_C1 = FloatArray(256) { (it / 255f - DET_MEAN[1]) / DET_STD[1] }
        private val DET_LUT_C2 = FloatArray(256) { (it / 255f - DET_MEAN[2]) / DET_STD[2] }
        private val REC_NORM_LUT = FloatArray(256) { it / 127.5f - 1f }
        // PP-OCRv5 多语言字典（18383 字符），配合 PP-OCRv5_mobile_rec 模型（输出 18385 类 = 18384 字符 + 1 blank）。
        // 原 ppocr_keys_v1.txt 仅 6623 字符（PP-OCRv4），与 PP-OCRv5 模型输出维度不匹配，
        // 导致 CTC 解码时大部分 argmax 索引超出字典范围，输出空文本。
        private const val DICT_PATH = "ppocrv5_dict.txt"
    }

    override val providerId = "model:paddleocr"
    override val displayName = "PaddleOCR 文字识别"

    init {
        modelManager.registerModel(
            ModelManager.ModelDescriptor(
                modelId = DET_MODEL_ID,
                displayName = "PP-OCRv6 Det",
                format = PluginManifest.ModelFormat.ONNX,
                fileUrl = "",
                inputShape = listOf(1, 3, DET_LIMIT_SIDE, DET_LIMIT_SIDE),
                outputShape = intArrayOf(1, 1, DET_LIMIT_SIDE, DET_LIMIT_SIDE),
                fileSizeBytes = 8_000_000,
                memoryFootprintBytes = 60_000_000,
                runtime = ModelManager.ModelRuntime.ONNX,
                assetSubDir = "PP-OCRv6_small_det_infer",
                assetFileName = "inference.onnx",
            )
        )
        modelManager.registerModel(
            ModelManager.ModelDescriptor(
                modelId = REC_MODEL_ID,
                displayName = "PP-OCRv5 Rec",
                format = PluginManifest.ModelFormat.ONNX,
                fileUrl = "",
                inputShape = listOf(1, 3, REC_IMG_H, REC_IMG_MAX_W),
                outputShape = intArrayOf(1, 0),
                fileSizeBytes = 14_000_000,
                memoryFootprintBytes = 30_000_000,
                runtime = ModelManager.ModelRuntime.ONNX,
                assetSubDir = "PP-OCRv5_mobile_rec_infer",
                assetFileName = "inference.onnx",
            )
        )
    }

    /** 字符字典（每行一个字符），懒加载 */
    private val charDict: List<String> by lazy { loadCharDict() }

    /** CTC blank 索引：PaddleOCR CTCLabelDecode 将 blank 置于 index 0，dict 字符位于 1..N */
    private val blankIndex: Int get() = 0

    private fun loadCharDict(): List<String> {
        return try {
            context.assets.open(DICT_PATH).bufferedReader().useLines { it.toList() }
        } catch (e: Exception) {
            Log.w(TAG, "加载字符字典失败: $DICT_PATH", e)
            emptyList()
        }
    }

    override suspend fun recognize(file: File): OcrProvider.OcrResult = withContext(Dispatchers.IO) {
        val bitmap = decodeBitmap(file) ?: return@withContext OcrProvider.OcrResult("")
        // 先只登记检测模型，确认画面有文字框后再按需加载识别模型，避免纯风景/人像图浪费内存与加载耗时。
        val consumerId = "PaddleOCR:${System.nanoTime()}"
        modelManager.registerConsumer(DET_MODEL_ID, consumerId)
        var recRegistered = false
        try {
            val detResult = modelManager.ensureModelReady(DET_MODEL_ID)
            if (detResult.isFailure) {
                throw IllegalStateException(
                    "OCR 检测模型未就绪: ${detResult.exceptionOrNull()?.message}",
                    detResult.exceptionOrNull(),
                )
            }

            val regions = modelManager.withOnnxSession(DET_MODEL_ID) { detSession ->
                detectTextRegions(bitmap, detSession)
            }
            if (regions.isEmpty()) return@withContext OcrProvider.OcrResult("")

            val recognitionRegions = regions
                .filter { it.w >= MIN_REC_BOX_WIDTH && it.h >= MIN_REC_BOX_HEIGHT }
                .sortedByDescending { it.w * it.h }
                .take(MAX_TEXT_REGIONS)
                .sortedWith(compareBy({ it.cy }, { it.cx }))
            if (recognitionRegions.isEmpty()) return@withContext OcrProvider.OcrResult("")

            modelManager.registerConsumer(REC_MODEL_ID, consumerId)
            recRegistered = true
            val recResult = modelManager.ensureModelReady(REC_MODEL_ID)
            if (recResult.isFailure) {
                throw IllegalStateException(
                    "OCR 识别模型未就绪: ${recResult.exceptionOrNull()?.message}",
                    recResult.exceptionOrNull(),
                )
            }

            // 预裁剪并按缩放后宽度排序分桶（mini-batch=4），减少 session.run 调度开销同时控制右补白浪费；
            // 最终结果按原始阅读顺序还原。
            data class PreparedLine(val readingIndex: Int, val resized: Bitmap, val targetW: Int)
            val prepared = recognitionRegions.mapIndexedNotNull { index, region ->
                val crop = cropRegion(bitmap, region) ?: return@mapIndexedNotNull null
                val ratio = REC_IMG_H.toFloat() / crop.height
                val targetW = (crop.width * ratio).toInt().coerceIn(1, REC_IMG_MAX_W)
                val resized = Bitmap.createScaledBitmap(crop, targetW, REC_IMG_H, true)
                PreparedLine(readingIndex = index, resized = resized, targetW = targetW)
            }
            if (prepared.isEmpty()) return@withContext OcrProvider.OcrResult("")

            val decodedByIndex = arrayOfNulls<String>(recognitionRegions.size)
            val widthBuckets = prepared.sortedBy { it.targetW }.chunked(REC_BATCH_SIZE)
            for (bucket in widthBuckets) {
                val texts = modelManager.withOnnxSession(REC_MODEL_ID) { recSession ->
                    recognizeTextBatch(bucket.map { it.resized }, recSession)
                }
                bucket.forEachIndexed { idx, item ->
                    val text = texts.getOrNull(idx).orEmpty()
                    if (text.isNotBlank()) decodedByIndex[item.readingIndex] = text
                }
            }
            val lines = decodedByIndex.filterNotNull()
            val fullText = lines.joinToString("\n")
            OcrProvider.OcrResult(
                fullText = fullText,
                lines = lines,
                averageConfidence = if (lines.isNotEmpty()) 0.85f else 0f,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            Log.w(TAG, "OCR 模型不可用，交由调用方按失败处理: ${e.message}")
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "OCR 推理失败", e)
            throw e
        } finally {
            modelManager.unregisterConsumer(DET_MODEL_ID, consumerId)
            if (recRegistered) {
                modelManager.unregisterConsumer(REC_MODEL_ID, consumerId)
            }
        }
    }

    override suspend fun release() {
        modelManager.unregisterConsumer(DET_MODEL_ID, "PaddleOCR")
        modelManager.unregisterConsumer(REC_MODEL_ID, "PaddleOCR")
    }

    // ---- 检测：DB 概率图 → 阈值 → 连通域外接框 ----

    private fun detectTextRegions(bitmap: Bitmap, session: OrtSession): List<DetRegion> {
        val env = NativeAiRuntime.getOrtEnvironment()
        return try {
            // 官方 DB 预处理：等比缩放到长边 DET_LIMIT_SIDE（小图放大，利于检出），
            // 宽高取 32 倍数。模型 H/W 为动态维度，按实际尺寸推理，不做方形填充。
            val scale = min(
                DET_LIMIT_SIDE.toFloat() / bitmap.width,
                DET_LIMIT_SIDE.toFloat() / bitmap.height,
            )
            val rw = roundToMultipleOf32(bitmap.width * scale)
            val rh = roundToMultipleOf32(bitmap.height * scale)
            val resized = Bitmap.createScaledBitmap(bitmap, rw, rh, true)
            val buf = preprocessDet(resized)

            val probMap = OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, rh.toLong(), rw.toLong())).use { input ->
                session.run(mapOf(session.inputNames.iterator().next() to input)).use { result ->
                    // 输出契约为 [1, 1, H, W]。逐层检查而非强制转换，避免模型文件或
                    // ONNX Runtime 输出类型改变时产生 ClassCastException / 未检查泛型转换。
                    val firstOutput = result.iterator().let { iterator ->
                        if (iterator.hasNext()) iterator.next() else null
                    }
                    firstOutput?.value?.value?.let(::asDetectionProbabilityMap)
                }
            }
            if (probMap == null || probMap.isEmpty()) return emptyList()

            val regions = findTextRegions(probMap)
            // 按概率图实际尺寸做按轴映射（不假设输出与输入同尺寸），夹紧到源图内
            val scaleX = bitmap.width.toFloat() / probMap[0].size
            val scaleY = bitmap.height.toFloat() / probMap.size
            regions.map { r ->
                DetRegion(
                    cx = (r.cx * scaleX).toFloat().coerceIn(0f, bitmap.width.toFloat()),
                    cy = (r.cy * scaleY).toFloat().coerceIn(0f, bitmap.height.toFloat()),
                    w = (r.width * scaleX).toFloat().coerceAtMost(bitmap.width.toFloat()),
                    h = (r.height * scaleY).toFloat().coerceAtMost(bitmap.height.toFloat()),
                    angleDeg = r.angleDeg.toFloat(),
                )
            }.filter { it.w > 0f && it.h > 0f }
                .sortedWith(compareBy({ it.cy }, { it.cx }))
        } catch (e: Exception) {
            Log.w(TAG, "文字检测失败", e)
            throw e
        }
    }

    private fun roundToMultipleOf32(value: Float): Int =
        (((value + 16f) / 32f).toInt() * 32).coerceIn(32, DET_LIMIT_SIDE)

    /**
     * 检测框（源图坐标）：中心 + 沿行方向的长宽 + 行方向角度（度）。
     */
    private class DetRegion(
        val cx: Float,
        val cy: Float,
        val w: Float,
        val h: Float,
        val angleDeg: Float,
    )

    /**
     * DB 后处理（全部在概率图坐标系）：二值化 → 连通域 → 行投影分裂（拆粘连行）
     * → 旋转最小外接矩形 → 框内均分过滤 → unclip 外扩。
     *
     * 相比旧版连通域 AABB 的两处根治：①相邻行被细桥粘连时不再并成一个大框
     * （多行压进一条 48px 识别条带 → 整片废文本）；②倾斜文本拿到贴行的旋转框，
     * 不再把大片背景混进识别 crop。
     */
    private fun findTextRegions(probMap: Array<FloatArray>): List<DbBoxGeometry.RotatedRect> {
        val h = probMap.size
        val w = if (h > 0) probMap[0].size else 0
        if (h == 0 || w == 0) return emptyList()

        val binary = BooleanArray(h * w) { probMap[it / w][it % w] > DET_THRESH }
        val visited = BooleanArray(h * w)
        // 原始 Int 栈/缓冲避免装箱：960 长边下概率图最大 ~92 万格
        val stack = IntArray(h * w)
        val compPixels = IntArray(h * w)
        val xs = IntArray(h * w)
        val ys = IntArray(h * w)
        val rowCounts = IntArray(h)
        val regions = mutableListOf<DbBoxGeometry.RotatedRect>()

        for (startIdx in binary.indices) {
            if (!binary[startIdx] || visited[startIdx]) continue
            // BFS 连通域
            var sp = 0
            var np = 0
            var minY = Int.MAX_VALUE
            var maxY = -1
            stack[sp++] = startIdx
            visited[startIdx] = true
            while (sp > 0) {
                val idx = stack[--sp]
                compPixels[np++] = idx
                val x = idx % w
                val y = idx / w
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                rowCounts[y]++
                // 4 邻接
                if (x > 0) { val n = idx - 1; if (binary[n] && !visited[n]) { visited[n] = true; stack[sp++] = n } }
                if (x < w - 1) { val n = idx + 1; if (binary[n] && !visited[n]) { visited[n] = true; stack[sp++] = n } }
                if (y > 0) { val n = idx - w; if (binary[n] && !visited[n]) { visited[n] = true; stack[sp++] = n } }
                if (y < h - 1) { val n = idx + w; if (binary[n] && !visited[n]) { visited[n] = true; stack[sp++] = n } }
            }

            // 行分裂 + 逐段旋转框
            for (band in DbBoxGeometry.splitRowBands(rowCounts, minY, maxY)) {
                var n = 0
                var scoreSum = 0.0
                for (i in 0 until np) {
                    val idx = compPixels[i]
                    val y = idx / w
                    if (y < band.first || y > band.last) continue
                    xs[n] = idx % w
                    ys[n] = y
                    scoreSum += probMap[y][xs[n]].toDouble()
                    n++
                }
                if (n == 0) continue
                // 框内均分过滤（官方 box_thresh）：连通域只看阈值化形状，
                // 背景纹理误检在均分上过不了 0.6
                if (scoreSum / n < BOX_SCORE_THRESH) continue
                val rect = DbBoxGeometry.minAreaRect(xs, ys, n) ?: continue
                if (min(rect.width, rect.height) < MIN_BOX_SIDE) continue
                if (rect.width * rect.height < MIN_BOX_AREA) continue
                regions.add(DbBoxGeometry.unclip(rect, UNCLIP_RATIO.toDouble()))
            }
            for (y in minY..maxY) rowCounts[y] = 0
        }
        return regions
    }

    /** 检测预处理：NCHW（BGR 通道序，对齐 PaddleOCR DecodeImage），ImageNet 归一化（单遍 LUT） */
    internal fun preprocessDet(bitmap: Bitmap): java.nio.FloatBuffer {
        val w = bitmap.width
        val h = bitmap.height
        val planeSize = w * h
        val px = IntArray(planeSize)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val floats = FloatArray(planeSize * 3)
        val lutC0 = DET_LUT_C0
        val lutC1 = DET_LUT_C1
        val lutC2 = DET_LUT_C2
        val c1Offset = planeSize
        val c2Offset = planeSize * 2
        for (i in 0 until planeSize) {
            val p = px[i]
            floats[i] = lutC0[p and 0xFF]                  // B -> channel 0
            floats[c1Offset + i] = lutC1[(p shr 8) and 0xFF] // G -> channel 1
            floats[c2Offset + i] = lutC2[(p shr 16) and 0xFF] // R -> channel 2
        }
        val buf = ByteBuffer.allocateDirect(planeSize * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(floats)
        buf.rewind()
        return buf
    }

    // ---- 识别：CTC 解码 ----

    @Volatile
    private var supportsDynamicRecBatch: Boolean = true

    private fun recognizeTextBatch(resizedCrops: List<Bitmap>, session: OrtSession): List<String> {
        if (resizedCrops.isEmpty()) return emptyList()
        if (resizedCrops.size == 1 || !supportsDynamicRecBatch) {
            return resizedCrops.map { recognizeResizedSingle(it, session) }
        }
        val env = NativeAiRuntime.getOrtEnvironment()
        return try {
            val batchSize = resizedCrops.size
            val maxW = resizedCrops.maxOf { it.width }.coerceIn(1, REC_IMG_MAX_W)
            val buf = preprocessRecBatch(resizedCrops, maxW)
            val batchSteps = OnnxTensor.createTensor(
                env,
                buf,
                longArrayOf(batchSize.toLong(), 3, REC_IMG_H.toLong(), maxW.toLong()),
            ).use { input ->
                session.run(mapOf(session.inputNames.iterator().next() to input)).use { result ->
                    val firstOutput = result.iterator().let { iterator ->
                        if (iterator.hasNext()) iterator.next() else null
                    }
                    firstOutput?.value?.value?.let(::asRecognitionBatchTimeSteps)
                }
            }
            if (batchSteps == null || batchSteps.size != batchSize) {
                supportsDynamicRecBatch = false
                return resizedCrops.map { recognizeResizedSingle(it, session) }
            }
            batchSteps.map { ctcDecode(it) }
        } catch (e: Throwable) {
            Log.d(TAG, "OCR 微批推理不支持动态 batch，回退单行推理: ${e.message}")
            supportsDynamicRecBatch = false
            resizedCrops.map { recognizeResizedSingle(it, session) }
        }
    }

    private fun recognizeResizedSingle(resized: Bitmap, session: OrtSession): String {
        val env = NativeAiRuntime.getOrtEnvironment()
        return try {
            val targetW = resized.width.coerceIn(1, REC_IMG_MAX_W)
            val buf = preprocessRec(resized)

            val timeSteps = OnnxTensor.createTensor(
                env,
                buf,
                longArrayOf(1, 3, REC_IMG_H.toLong(), targetW.toLong()),
            ).use { input ->
                session.run(mapOf(session.inputNames.iterator().next() to input)).use { result ->
                    // 输出契约为 [1, W, C]。逐层验证数组层级和元素类型。
                    val firstOutput = result.iterator().let { iterator ->
                        if (iterator.hasNext()) iterator.next() else null
                    }
                    firstOutput?.value?.value?.let(::asRecognitionTimeSteps)
                }
            }
            if (timeSteps.isNullOrEmpty()) return ""

            ctcDecode(timeSteps)
        } catch (e: Exception) {
            Log.w(TAG, "文字识别失败", e)
            ""
        }
    }

    /** 将 ONNX 检测输出严格解析为 [H, W] 概率图。 */
    private fun asDetectionProbabilityMap(value: Any): Array<FloatArray>? {
        val batch = value as? Array<*> ?: return null
        val channels = batch.singleOrNull() as? Array<*> ?: return null
        val rows = channels.singleOrNull() as? Array<*> ?: return null
        return rows.mapOrNull { it as? FloatArray }
    }

    /** 将 ONNX 识别输出严格解析为 batch=1 的 [W, C] logits。 */
    private fun asRecognitionTimeSteps(value: Any): Array<FloatArray>? {
        val batch = value as? Array<*> ?: return null
        val rows = batch.singleOrNull() as? Array<*> ?: return null
        return rows.mapOrNull { it as? FloatArray }
    }

    /** 将 ONNX 识别输出严格解析为 [B, W, C] logits。 */
    private fun asRecognitionBatchTimeSteps(value: Any): List<Array<FloatArray>>? {
        val batch = value as? Array<*> ?: return null
        val parsed = ArrayList<Array<FloatArray>>(batch.size)
        for (item in batch) {
            val rows = item as? Array<*> ?: return null
            val steps = rows.mapOrNull { it as? FloatArray } ?: return null
            parsed += steps
        }
        return parsed
    }

    /** 当且仅当所有元素都是 FloatArray 时生成数组，避免部分损坏输出进入后处理。 */
    private fun Array<*>.mapOrNull(transform: (Any?) -> FloatArray?): Array<FloatArray>? {
        val mapped = ArrayList<FloatArray>(size)
        for (element in this) {
            mapped += transform(element) ?: return null
        }
        return mapped.toTypedArray()
    }

    /** 批量识别预处理：NCHW（BGR 通道序，对齐 PaddleOCR），归一化到 [-1,1]，右侧不足 maxW 部分补 0.0f。 */
    internal fun preprocessRecBatch(bitmaps: List<Bitmap>, maxW: Int): java.nio.FloatBuffer {
        val b = bitmaps.size
        val h = REC_IMG_H
        val planeSize = h * maxW
        val sampleSize = 3 * planeSize
        val arr = FloatArray(b * sampleSize)
        val lut = REC_NORM_LUT
        bitmaps.forEachIndexed { batchIdx, bitmap ->
            val w = bitmap.width.coerceAtMost(maxW)
            val px = IntArray(w * h)
            bitmap.getPixels(px, 0, w, 0, 0, w, h)
            val c0Base = batchIdx * sampleSize
            val c1Base = c0Base + planeSize
            val c2Base = c1Base + planeSize
            for (y in 0 until h) {
                val srcRow = y * w
                val dstRow = y * maxW
                val c0Row = c0Base + dstRow
                val c1Row = c1Base + dstRow
                val c2Row = c2Base + dstRow
                for (x in 0 until w) {
                    val p = px[srcRow + x]
                    arr[c0Row + x] = lut[p and 0xFF]
                    arr[c1Row + x] = lut[(p shr 8) and 0xFF]
                    arr[c2Row + x] = lut[(p shr 16) and 0xFF]
                }
            }
        }
        val buf = ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(arr)
        buf.rewind()
        return buf
    }

    /** 识别预处理：NCHW（BGR 通道序），归一化到 [-1,1] (x/127.5 - 1)，单遍 LUT + 批量写入 DirectBuffer */
    internal fun preprocessRec(bitmap: Bitmap): java.nio.FloatBuffer {
        val w = bitmap.width
        val h = bitmap.height
        val planeSize = w * h
        val px = IntArray(planeSize)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val floats = FloatArray(planeSize * 3)
        val lut = REC_NORM_LUT
        val c1Offset = planeSize
        val c2Offset = planeSize * 2
        for (i in 0 until planeSize) {
            val p = px[i]
            floats[i] = lut[p and 0xFF]
            floats[c1Offset + i] = lut[(p shr 8) and 0xFF]
            floats[c2Offset + i] = lut[(p shr 16) and 0xFF]
        }
        val buf = ByteBuffer.allocateDirect(planeSize * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(floats)
        buf.rewind()
        return buf
    }

    /** CTC 贪心解码：argmax → 合并连续重复 → 去除 blank */
    private fun ctcDecode(timeSteps: Array<FloatArray>): String {
        if (charDict.isEmpty()) return ""
        val sb = StringBuilder()
        var prev = -1
        for (t in timeSteps) {
            var maxIdx = 0
            var maxVal = -Float.MAX_VALUE
            for (c in t.indices) {
                if (t[c] > maxVal) { maxVal = t[c]; maxIdx = c }
            }
            if (maxIdx != blankIndex && maxIdx != prev) {
                // blank 在 index 0，dict 字符位于 1..N → dictIndex = maxIdx - 1
                val dictIndex = maxIdx - 1
                if (dictIndex in charDict.indices) sb.append(charDict[dictIndex])
            }
            prev = maxIdx
        }
        return sb.toString()
    }

    /**
     * 从源图裁出检测框内容。近水平（|角|<5°）直接轴对齐裁剪；倾斜文本用矩阵
     * 把行方向转正后绘制到 w×h 输出（等价官方 get_rotate_crop_image）。
     */
    private fun cropRegion(source: Bitmap, r: DetRegion): Bitmap? {
        if (r.w < 1f || r.h < 1f) return null
        val outW = r.w.toInt().coerceAtMost(source.width)
        val outH = r.h.toInt().coerceAtMost(source.height)
        if (outW < 1 || outH < 1) return null
        return if (abs(r.angleDeg) < 5f) {
            val x = (r.cx - outW / 2f).toInt().coerceIn(0, source.width - 1)
            val y = (r.cy - outH / 2f).toInt().coerceIn(0, source.height - 1)
            val cw = outW.coerceAtMost(source.width - x)
            val ch = outH.coerceAtMost(source.height - y)
            if (cw < 1 || ch < 1) null else Bitmap.createBitmap(source, x, y, cw, ch)
        } else {
            val cx = r.cx.coerceIn(0f, source.width.toFloat())
            val cy = r.cy.coerceIn(0f, source.height.toFloat())
            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(out)
            val matrix = android.graphics.Matrix()
            matrix.postRotate(-r.angleDeg, cx, cy)
            matrix.postTranslate(outW / 2f - cx, outH / 2f - cy)
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(source, matrix, paint)
            out
        }
    }

    private fun decodeBitmap(file: File): Bitmap? =
        // 精确缩放到最长边 2048 并校正 EXIF 旋转（ImageDecoder 自动转正，BitmapFactory 兜底补转），避免重复旋转。
        com.renyxin.localalbum.core.image.RobustImageDecode.decodeFileScaledWithExif(file, maxDim = DECODE_MAX_DIM)
}
