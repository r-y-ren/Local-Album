package com.renyxin.localalbum.core.plugin.modelimport.providers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import com.renyxin.localalbum.core.concurrent.OnnxThreadPolicy
import com.renyxin.localalbum.core.image.DbBoxGeometry
import com.renyxin.localalbum.core.image.RobustImageDecode
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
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
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.min

/**
 * 本地导入的 `ocr` 槽位（`ppocr_db_ctc_onnx`）Provider。
 *
 * - 构造阶段不加载原生运行时或词典；按需加载检测模型，有文字区域时再加载识别模型与字典。
 * - 严格禁用 XNNPACK，避免 PP-OCRv5 识别模型在部分设备上 SIGSEGV。
 * - 推理错误显式抛出异常，绝不在 `OcrResult.fullText` 返回错误信息。
 */
class ImportedPpOcrDbCtcProvider internal constructor(
    private val record: ImportedModelRecord,
    private val sessionFactory: ImportedOnnxSessionFactory,
    private val bitmapDecoder: suspend (File) -> Bitmap?,
) : OcrProvider {

    constructor(
        context: Context,
        record: ImportedModelRecord,
    ) : this(
        record = record,
        sessionFactory = AndroidImportedOnnxSessionFactory(context.applicationContext),
        bitmapDecoder = { file ->
            RobustImageDecode.decodeFileScaledWithExif(file, maxDim = DECODE_MAX_DIM)
        },
    )

    companion object {
        private const val TAG = "ImportedPpOcr"
        private const val DET_THRESH = 0.2f
        private const val MIN_BOX_AREA = 100
        private const val MIN_BOX_SIDE = 3
        private const val MIN_REC_BOX_WIDTH = 12
        private const val MIN_REC_BOX_HEIGHT = 10
        private const val UNCLIP_RATIO = 1.4f
        private const val BOX_SCORE_THRESH = 0.45f
        private const val DECODE_MAX_DIM = 2048
        private const val MAX_TEXT_REGIONS = 64
        private const val REC_BATCH_SIZE = 4
        private val REC_NORM_LUT = FloatArray(256) { it / 127.5f - 1f }
    }

    private val contract: ImportedSlotContract.OcrPpOcrContract =
        record.manifest.contract as? ImportedSlotContract.OcrPpOcrContract
            ?: error("ImportedPpOcrDbCtcProvider 需要 OcrPpOcrContract")

    // PaddleOCR 官方 DecodeImage 使用 BGR 通道序
    private val detLutC0 = FloatArray(256) { ((it / 255f) - contract.detMean[0]) * (1f / contract.detStd[0]) }
    private val detLutC1 = FloatArray(256) { ((it / 255f) - contract.detMean[1]) * (1f / contract.detStd[1]) }
    private val detLutC2 = FloatArray(256) { ((it / 255f) - contract.detMean[2]) * (1f / contract.detStd[2]) }

    private val modelDir = File(record.storageDirPath)
    private val detMutex = Mutex()
    private val recMutex = Mutex()

    @Volatile private var detSession: ImportedOnnxSessionHandle? = null
    @Volatile private var recSession: ImportedOnnxSessionHandle? = null
    @Volatile private var supportsDynamicRecBatch: Boolean = true

    private val charDict: List<String> by lazy {
        val dictFile = File(modelDir, record.manifest.files.getValue("dictionary"))
        ModelContractAndSmokeValidator.loadDictionaryLines(dictFile)
    }

    override val providerId: String = record.providerId
    override val displayName: String = record.displayName

    override suspend fun recognize(file: File): OcrProvider.OcrResult = withContext(Dispatchers.IO) {
        val bitmap = bitmapDecoder(file) ?: return@withContext OcrProvider.OcrResult("")
        try {
            val regions = detMutex.withLock {
                val session = ensureDetSessionLocked()
                detectTextRegions(bitmap, session)
            }
            if (regions.isEmpty()) return@withContext OcrProvider.OcrResult("")

            val recognitionRegions = regions
                .filter { it.w >= MIN_REC_BOX_WIDTH && it.h >= MIN_REC_BOX_HEIGHT }
                .sortedByDescending { it.w * it.h }
                .take(MAX_TEXT_REGIONS)
                .sortedWith(compareBy({ it.cy }, { it.cx }))
            if (recognitionRegions.isEmpty()) return@withContext OcrProvider.OcrResult("")

            data class PreparedLine(val readingIndex: Int, val resized: Bitmap, val targetW: Int)
            val prepared = recognitionRegions.mapIndexedNotNull { index, region ->
                val crop = cropRegion(bitmap, region) ?: return@mapIndexedNotNull null
                val ratio = contract.recInputHeight.toFloat() / crop.height
                val targetW = (crop.width * ratio).toInt().coerceIn(1, contract.recMaxWidth)
                val resized = Bitmap.createScaledBitmap(crop, targetW, contract.recInputHeight, true)
                PreparedLine(readingIndex = index, resized = resized, targetW = targetW)
            }
            if (prepared.isEmpty()) return@withContext OcrProvider.OcrResult("")

            val decodedByIndex = arrayOfNulls<String>(recognitionRegions.size)
            val widthBuckets = prepared.sortedBy { it.targetW }.chunked(REC_BATCH_SIZE)
            recMutex.withLock {
                val rSession = ensureRecSessionLocked()
                for (bucket in widthBuckets) {
                    val texts = recognizeTextBatch(bucket.map { it.resized }, rSession)
                    bucket.forEachIndexed { idx, item ->
                        val text = texts.getOrNull(idx).orEmpty()
                        if (text.isNotBlank()) decodedByIndex[item.readingIndex] = text
                    }
                }
            }
            val lines = decodedByIndex.filterNotNull()
            val fullText = lines.joinToString("\n")
            OcrProvider.OcrResult(
                fullText = fullText,
                lines = lines,
                averageConfidence = if (lines.isNotEmpty()) 0.85f else 0f,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "导入 OCR 推理失败: ${file.name}", e)
            throw e
        }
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
            intraOpThreads = OnnxThreadPolicy.resolve(OnnxThreadPolicy.WorkloadKind.SINGLE_FLIGHT_BACKGROUND),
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
            intraOpThreads = OnnxThreadPolicy.resolve(OnnxThreadPolicy.WorkloadKind.SINGLE_FLIGHT_BACKGROUND),
        ).also { recSession = it }
    }

    private class DetRegion(
        val cx: Float,
        val cy: Float,
        val w: Float,
        val h: Float,
        val angleDeg: Float,
    )

    private fun detectTextRegions(bitmap: Bitmap, session: ImportedOnnxSessionHandle): List<DetRegion> {
        val scale = min(
            contract.detMaxSide.toFloat() / bitmap.width,
            contract.detMaxSide.toFloat() / bitmap.height,
        )
        val rw = roundToMultipleOf32(bitmap.width * scale)
        val rh = roundToMultipleOf32(bitmap.height * scale)
        val resized = Bitmap.createScaledBitmap(bitmap, rw, rh, true)
        val buf = preprocessDet(resized)
        val inputName = session.inputNames.firstOrNull()
            ?: throw IllegalStateException("导入 OCR detector session 无输入名称")
        val shape = longArrayOf(1L, 3L, rh.toLong(), rw.toLong())
        val probMap = session.run(mapOf(inputName to ImportedOnnxTensorInput.FloatTensor(buf, shape))).use { result ->
            result.firstOutputValue?.let(::asDetectionProbabilityMap)
        }
        if (probMap == null || probMap.isEmpty()) return emptyList()

        val regions = findTextRegions(probMap)
        val scaleX = bitmap.width.toFloat() / probMap[0].size
        val scaleY = bitmap.height.toFloat() / probMap.size
        return regions.map { r ->
            DetRegion(
                cx = (r.cx * scaleX).toFloat().coerceIn(0f, bitmap.width.toFloat()),
                cy = (r.cy * scaleY).toFloat().coerceIn(0f, bitmap.height.toFloat()),
                w = (r.width * scaleX).toFloat().coerceAtMost(bitmap.width.toFloat()),
                h = (r.height * scaleY).toFloat().coerceAtMost(bitmap.height.toFloat()),
                angleDeg = r.angleDeg.toFloat(),
            )
        }.filter { it.w > 0f && it.h > 0f }
            .sortedWith(compareBy({ it.cy }, { it.cx }))
    }

    private fun roundToMultipleOf32(value: Float): Int =
        (((value + 16f) / 32f).toInt() * 32).coerceIn(32, contract.detMaxSide)

    private fun findTextRegions(probMap: Array<FloatArray>): List<DbBoxGeometry.RotatedRect> {
        val h = probMap.size
        val w = if (h > 0) probMap[0].size else 0
        if (h == 0 || w == 0) return emptyList()

        val binary = BooleanArray(h * w) { probMap[it / w][it % w] > DET_THRESH }
        val visited = BooleanArray(h * w)
        val stack = IntArray(h * w)
        val compPixels = IntArray(h * w)
        val xs = IntArray(h * w)
        val ys = IntArray(h * w)
        val rowCounts = IntArray(h)
        val regions = mutableListOf<DbBoxGeometry.RotatedRect>()

        for (startIdx in binary.indices) {
            if (!binary[startIdx] || visited[startIdx]) continue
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
                if (x > 0) { val n = idx - 1; if (binary[n] && !visited[n]) { visited[n] = true; stack[sp++] = n } }
                if (x < w - 1) { val n = idx + 1; if (binary[n] && !visited[n]) { visited[n] = true; stack[sp++] = n } }
                if (y > 0) { val n = idx - w; if (binary[n] && !visited[n]) { visited[n] = true; stack[sp++] = n } }
                if (y < h - 1) { val n = idx + w; if (binary[n] && !visited[n]) { visited[n] = true; stack[sp++] = n } }
            }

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

    private fun preprocessDet(bitmap: Bitmap): FloatBuffer {
        val w = bitmap.width
        val h = bitmap.height
        val planeSize = w * h
        val px = IntArray(planeSize)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val floats = FloatArray(planeSize * 3)
        val lutC0 = detLutC0
        val lutC1 = detLutC1
        val lutC2 = detLutC2
        val c1Offset = planeSize
        val c2Offset = planeSize * 2
        for (i in 0 until planeSize) {
            val p = px[i]
            floats[i] = lutC0[p and 0xFF]
            floats[c1Offset + i] = lutC1[(p shr 8) and 0xFF]
            floats[c2Offset + i] = lutC2[(p shr 16) and 0xFF]
        }
        val buf = ByteBuffer.allocateDirect(planeSize * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(floats)
        buf.rewind()
        return buf
    }

    private fun recognizeTextBatch(
        resizedCrops: List<Bitmap>,
        session: ImportedOnnxSessionHandle,
    ): List<String> {
        if (resizedCrops.isEmpty()) return emptyList()
        if (resizedCrops.size == 1 || !supportsDynamicRecBatch) {
            return resizedCrops.map { recognizeResizedSingle(it, session) }
        }
        return try {
            val batchSize = resizedCrops.size
            val maxW = resizedCrops.maxOf { it.width }.coerceIn(1, contract.recMaxWidth)
            val buf = preprocessRecBatch(resizedCrops, maxW)
            val inputName = session.inputNames.firstOrNull()
                ?: throw IllegalStateException("导入 OCR recognizer session 无输入名称")
            val shape = longArrayOf(batchSize.toLong(), 3L, contract.recInputHeight.toLong(), maxW.toLong())
            val batchSteps = session.run(mapOf(inputName to ImportedOnnxTensorInput.FloatTensor(buf, shape))).use { result ->
                result.firstOutputValue?.let(::asRecognitionBatchTimeSteps)
            }
            if (batchSteps == null || batchSteps.size != batchSize) {
                supportsDynamicRecBatch = false
                return resizedCrops.map { recognizeResizedSingle(it, session) }
            }
            batchSteps.map { ctcDecode(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            supportsDynamicRecBatch = false
            resizedCrops.map { recognizeResizedSingle(it, session) }
        }
    }

    private fun recognizeResizedSingle(
        resized: Bitmap,
        session: ImportedOnnxSessionHandle,
    ): String {
        val targetW = resized.width.coerceIn(1, contract.recMaxWidth)
        val buf = preprocessRec(resized)
        val inputName = session.inputNames.firstOrNull()
            ?: throw IllegalStateException("导入 OCR recognizer session 无输入名称")
        val shape = longArrayOf(1L, 3L, contract.recInputHeight.toLong(), targetW.toLong())
        val timeSteps = session.run(mapOf(inputName to ImportedOnnxTensorInput.FloatTensor(buf, shape))).use { result ->
            result.firstOutputValue?.let(::asRecognitionTimeSteps)
        }
        if (timeSteps.isNullOrEmpty()) return ""
        return ctcDecode(timeSteps)
    }

    private fun preprocessRecBatch(bitmaps: List<Bitmap>, maxW: Int): FloatBuffer {
        val b = bitmaps.size
        val h = contract.recInputHeight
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

    private fun preprocessRec(bitmap: Bitmap): FloatBuffer {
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

    internal fun ctcDecode(timeSteps: Array<FloatArray>): String {
        if (charDict.isEmpty()) return ""
        val blank = contract.blankIndex
        val sb = StringBuilder()
        var prev = -1
        for (t in timeSteps) {
            if (t.isEmpty()) continue
            var maxIdx = 0
            var maxVal = -Float.MAX_VALUE
            for (c in t.indices) {
                if (t[c] > maxVal) {
                    maxVal = t[c]
                    maxIdx = c
                }
            }
            if (maxIdx != blank && maxIdx != prev) {
                val dictIndex = if (maxIdx < blank) maxIdx else maxIdx - 1
                if (dictIndex in charDict.indices) {
                    sb.append(charDict[dictIndex])
                }
            }
            prev = maxIdx
        }
        return sb.toString()
    }

    private fun asDetectionProbabilityMap(value: Any): Array<FloatArray>? {
        val batch = value as? Array<*> ?: return null
        val channels = batch.singleOrNull() as? Array<*> ?: return null
        val rows = channels.singleOrNull() as? Array<*> ?: return null
        return rows.mapOrNull { it as? FloatArray }
    }

    private fun asRecognitionTimeSteps(value: Any): Array<FloatArray>? {
        val batch = value as? Array<*> ?: return null
        val rows = batch.singleOrNull() as? Array<*> ?: return null
        return rows.mapOrNull { it as? FloatArray }
    }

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

    private fun Array<*>.mapOrNull(transform: (Any?) -> FloatArray?): Array<FloatArray>? {
        val mapped = ArrayList<FloatArray>(size)
        for (element in this) {
            mapped += transform(element) ?: return null
        }
        return mapped.toTypedArray()
    }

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
            val canvas = Canvas(out)
            val matrix = Matrix()
            matrix.postRotate(-r.angleDeg, cx, cy)
            matrix.postTranslate(outW / 2f - cx, outH / 2f - cy)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(source, matrix, paint)
            out
        }
    }
}
