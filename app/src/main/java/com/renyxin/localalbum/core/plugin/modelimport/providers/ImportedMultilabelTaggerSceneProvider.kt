package com.renyxin.localalbum.core.plugin.modelimport.providers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import com.renyxin.localalbum.core.concurrent.OnnxThreadPolicy
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ImportedSlotContract
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.exp

/**
 * 本地导入的多标签场景/图像打标 Provider（`multilabel_tagger_onnx`，如 WD-ViT-v3 INT8）。
 *
 * - 构造阶段不加载任何原生库或模型；首次调用 [classify] 时按需懒加载。
 * - 自动兼容 `selected_tags.csv`（WD-v3 4 列 CSV）与普通每行一个标签文本。
 * - 自动检测 NHWC / NCHW 输入布局及是否需要 sigmoid。
 */
class ImportedMultilabelTaggerSceneProvider internal constructor(
    private val record: ImportedModelRecord,
    private val onnxSessionFactory: ImportedOnnxSessionFactory,
    private val bitmapDecoder: suspend (File, Int) -> Bitmap?,
) : SceneProvider {

    constructor(
        context: Context,
        record: ImportedModelRecord,
    ) : this(
        record = record,
        onnxSessionFactory = AndroidImportedOnnxSessionFactory(context.applicationContext),
        bitmapDecoder = { file, maxDim ->
            AnalysisBitmapResolver.decodeForAnalysis(
                originalFile = file,
                maxDim = (maxDim * 2).coerceAtLeast(512),
                minAcceptableCacheDim = 384,
                allowVideoPoster = true,
            )
        },
    )

    internal data class TagEntry(
        val name: String,
        val category: Int, // 0 = general, 4 = character, 9 = rating
    )

    companion object {
        private const val TAG = "ImportedMultilabelTagger"

        internal fun parseCsvRow(line: String): List<String> {
            val fields = ArrayList<String>()
            val sb = StringBuilder()
            var inQuotes = false
            var i = 0
            while (i < line.length) {
                val ch = line[i]
                when {
                    ch == '"' -> {
                        if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                            sb.append('"')
                            i++
                        } else {
                            inQuotes = !inQuotes
                        }
                    }
                    ch == ',' && !inQuotes -> {
                        fields.add(sb.toString())
                        sb.setLength(0)
                    }
                    else -> sb.append(ch)
                }
                i++
            }
            fields.add(sb.toString())
            return fields
        }

        internal fun normalizeTagName(raw: String): String {
            val trimmed = raw.trim()
            return if (trimmed.length > 3) trimmed.replace('_', ' ') else trimmed
        }

        internal fun parseTagsFile(file: File): List<TagEntry> {
            val raw = file.readText(StandardCharsets.UTF_8)
                .replace("\r\n", "\n")
                .replace("\r", "\n")
            val lines = raw.split('\n').filter { it.isNotBlank() }
            if (lines.isEmpty()) return emptyList()
            val firstLower = lines.first().trim().lowercase(Locale.ROOT)
            val isWdCsv = firstLower.startsWith("tag_id,") || firstLower == "tag_id,name,category,count"
            val out = ArrayList<TagEntry>(lines.size)
            val startIdx = if (isWdCsv) 1 else 0
            for (idx in startIdx until lines.size) {
                val line = lines[idx].trim()
                if (line.isEmpty()) continue
                if (isWdCsv) {
                    val cols = parseCsvRow(line)
                    if (cols.size >= 3) {
                        val name = normalizeTagName(cols[1])
                        val category = cols[2].trim().toIntOrNull() ?: 0
                        out.add(TagEntry(name = name, category = category))
                    } else if (cols.size >= 2) {
                        out.add(TagEntry(name = normalizeTagName(cols[1]), category = 0))
                    } else {
                        out.add(TagEntry(name = normalizeTagName(line), category = 0))
                    }
                } else {
                    out.add(TagEntry(name = normalizeTagName(line), category = 0))
                }
            }
            return out
        }

        internal fun parseTranslationsFile(file: File): Map<String, List<String>> {
            val raw = file.readText(StandardCharsets.UTF_8)
                .replace("\r\n", "\n")
                .replace("\r", "\n")
            val map = LinkedHashMap<String, MutableList<String>>()
            for (line in raw.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val cols = parseCsvRow(trimmed)
                if (cols.size < 2) continue
                val enRaw = cols[0].trim().lowercase(Locale.ROOT)
                val zh = cols[1].trim()
                if (enRaw.isEmpty() || zh.isEmpty()) continue
                if (enRaw == "en" || enRaw == "tag" || enRaw == "name" || enRaw == "english") continue
                val enNorm = normalizeTagName(enRaw)
                for (key in setOf(enRaw, enNorm)) {
                    val list = map.getOrPut(key) { ArrayList() }
                    if (zh !in list) list.add(zh)
                }
            }
            return map
        }

        internal fun inferMediaDomain(selectedTags: List<Pair<String, Float>>): String {
            val names = selectedTags.map { it.first.lowercase(Locale.ROOT) }.toSet()
            return when {
                names.any { it == "comic" || it == "manga" || it == "speech bubble" || it == "4koma" } -> "comic"
                names.any { it == "screenshot" || it == "user interface" || it == "text focus" } -> "screenshot"
                names.any { it == "cosplay" } -> "cosplay"
                names.any { it == "3d" || it == "3d render" || it == "blender" || it == "cgi" } -> "3d_cg"
                names.any {
                    it == "photo (medium)" || it == "photorealistic" || it == "photograph" || it == "realistic"
                } -> "photo"
                names.any {
                    it == "anime" || it == "illustration" || it == "lineart" || it == "sketch" ||
                        it == "monochrome" || it == "cel shading" || it == "chibi" || it == "1girl" || it == "1boy"
                } -> "illustration"
                else -> "photo"
            }
        }
    }

    private val contract: ImportedSlotContract.SceneMultilabelTaggerContract =
        record.manifest.contract as? ImportedSlotContract.SceneMultilabelTaggerContract
            ?: error("ImportedMultilabelTaggerSceneProvider 需要 SceneMultilabelTaggerContract")

    private val modelDir = File(record.storageDirPath)
    private val mutex = Mutex()

    override val providerId: String = record.providerId
    override val displayName: String = record.displayName
    override val labels: List<String> by lazy {
        tagEntries.map { it.name }
    }

    private val tagEntries: List<TagEntry> by lazy {
        val key = if (record.manifest.files.containsKey("tags")) "tags" else "labels"
        parseTagsFile(File(modelDir, record.manifest.files.getValue(key)))
    }

    private val translations: Map<String, List<String>> by lazy {
        val rel = record.manifest.files["tagTranslations"] ?: return@lazy emptyMap()
        val file = File(modelDir, rel)
        if (file.isFile) parseTranslationsFile(file) else emptyMap()
    }

    @Volatile private var session: ImportedOnnxSessionHandle? = null
    @Volatile private var inputName: String = ""
    @Volatile private var isNhwc: Boolean = false

    override suspend fun classify(file: File): SceneProvider.SceneResult = withContext(Dispatchers.IO) {
        val targetDim = contract.imageSize
        val bitmap = bitmapDecoder(file, targetDim)
            ?: return@withContext SceneProvider.SceneResult("unknown", 0f)
        try {
            mutex.withLock {
                val sess = ensureSessionLocked()
                    ?: return@withLock SceneProvider.SceneResult("unknown", 0f)
                val buf = preprocessImage(bitmap, targetDim, isNhwc)
                val shape = if (isNhwc) {
                    longArrayOf(1L, targetDim.toLong(), targetDim.toLong(), 3L)
                } else {
                    longArrayOf(1L, 3L, targetDim.toLong(), targetDim.toLong())
                }
                val rawScores = sess.run(
                    mapOf(inputName to ImportedOnnxTensorInput.FloatTensor(buf, shape)),
                ).use { res ->
                    extractFirstRow(res.firstOutputValue)
                } ?: return@withLock SceneProvider.SceneResult("unknown", 0f)
                decodeScores(rawScores)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "导入多标签场景推理失败 ($providerId): ${file.name}", e)
            SceneProvider.SceneResult("unknown", 0f)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    override suspend fun release() {
        mutex.withLock {
            runCatching { session?.close() }
            session = null
            inputName = ""
        }
    }

    private fun ensureSessionLocked(): ImportedOnnxSessionHandle? {
        session?.let { return it }
        return try {
            val modelFile = File(modelDir, record.manifest.files.getValue("model"))
            val cacheKey = ImportedModelStorage.ortCacheKeyForProvider(providerId, "tagger")
            val created = onnxSessionFactory.createSession(
                cacheKey = cacheKey,
                modelFile = modelFile,
                disableXnnpack = false,
                intraOpThreads = OnnxThreadPolicy.resolve(OnnxThreadPolicy.WorkloadKind.SINGLE_FLIGHT_BACKGROUND),
            )
            val name = created.inputNames.first()
            val shape = created.inputShape(name)
            isNhwc = when (contract.layout) {
                ModelImportSpec.LAYOUT_NHWC -> true
                ModelImportSpec.LAYOUT_NCHW -> false
                else -> shape != null && shape.size == 4 && shape[3] == 3L && shape[1] != 3L
            }
            inputName = name
            session = created
            created
        } catch (e: Throwable) {
            Log.e(TAG, "加载导入多标签模型失败 ($providerId): ${e.message}", e)
            null
        }
    }

    internal fun preprocessImage(src: Bitmap, targetSize: Int, nhwc: Boolean): FloatBuffer {
        val w = src.width
        val h = src.height
        require(w > 0 && h > 0 && targetSize > 0) { "无效图像或目标尺寸: ${w}x$h -> $targetSize" }
        val side = maxOf(w, h)
        val padded = if (w != h) {
            val canvasBitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(canvasBitmap)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(src, ((side - w) / 2f), ((side - h) / 2f), null)
            canvasBitmap
        } else {
            src
        }
        val resized = if (side == targetSize) {
            padded
        } else {
            try {
                Bitmap.createScaledBitmap(padded, targetSize, targetSize, true)
            } finally {
                if (padded !== src && !padded.isRecycled) padded.recycle()
            }
        }
        val planeSize = targetSize * targetSize
        val px = IntArray(planeSize)
        try {
            resized.getPixels(px, 0, targetSize, 0, 0, targetSize, targetSize)
        } finally {
            if (resized !== src && !resized.isRecycled) resized.recycle()
        }

        val isBgr = contract.colorOrder == ModelImportSpec.COLOR_ORDER_BGR
        val scale = contract.scale
        val mean = contract.mean
        val std = contract.std
        val floats = FloatArray(planeSize * 3)
        if (nhwc) {
            for (i in 0 until planeSize) {
                val p = px[i]
                var c0 = (if (isBgr) (p and 0xFF) else ((p shr 16) and 0xFF)) * scale
                var c1 = ((p shr 8) and 0xFF) * scale
                var c2 = (if (isBgr) ((p shr 16) and 0xFF) else (p and 0xFF)) * scale
                if (mean != null) {
                    c0 -= mean[0]
                    c1 -= mean[1]
                    c2 -= mean[2]
                }
                if (std != null) {
                    c0 /= std[0]
                    c1 /= std[1]
                    c2 /= std[2]
                }
                val base = i * 3
                floats[base] = c0
                floats[base + 1] = c1
                floats[base + 2] = c2
            }
        } else {
            val gOffset = planeSize
            val bOffset = planeSize * 2
            for (i in 0 until planeSize) {
                val p = px[i]
                var c0 = (if (isBgr) (p and 0xFF) else ((p shr 16) and 0xFF)) * scale
                var c1 = ((p shr 8) and 0xFF) * scale
                var c2 = (if (isBgr) ((p shr 16) and 0xFF) else (p and 0xFF)) * scale
                if (mean != null) {
                    c0 -= mean[0]
                    c1 -= mean[1]
                    c2 -= mean[2]
                }
                if (std != null) {
                    c0 /= std[0]
                    c1 /= std[1]
                    c2 /= std[2]
                }
                floats[i] = c0
                floats[gOffset + i] = c1
                floats[bOffset + i] = c2
            }
        }
        val buf = ByteBuffer.allocateDirect(floats.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(floats)
        buf.rewind()
        return buf
    }

    internal fun decodeScores(rawScores: FloatArray): SceneProvider.SceneResult {
        val count = minOf(rawScores.size, tagEntries.size)
        if (count == 0) return SceneProvider.SceneResult("unknown", 0f)
        val shouldSigmoid = contract.applySigmoid ?: rawScores.take(count).any { it < 0f || it > 1f }
        val probs = FloatArray(count) { idx ->
            val v = rawScores[idx]
            if (!v.isFinite()) {
                0f
            } else if (shouldSigmoid) {
                val clamped = v.coerceIn(-40f, 40f)
                (1.0 / (1.0 + exp(-clamped.toDouble()))).toFloat()
            } else {
                v.coerceIn(0f, 1f)
            }
        }

        val ratingScores = ArrayList<Pair<String, Float>>()
        val generalSelected = ArrayList<Pair<String, Float>>()
        val charSelected = ArrayList<Pair<String, Float>>()
        for (i in 0 until count) {
            val entry = tagEntries[i]
            val p = probs[i]
            when (entry.category) {
                9 -> if (contract.includeRating) ratingScores.add(entry.name to p)
                4 -> if (p >= contract.characterThreshold) charSelected.add(entry.name to p)
                else -> if (p >= contract.generalThreshold) generalSelected.add(entry.name to p)
            }
        }
        generalSelected.sortByDescending { it.second }
        charSelected.sortByDescending { it.second }
        ratingScores.sortByDescending { it.second }

        val topRating = ratingScores.firstOrNull()
        val combined = ArrayList<Pair<String, Float>>(contract.maxTags)
        combined.addAll(generalSelected)
        combined.addAll(charSelected)
        combined.sortByDescending { it.second }
        val capped = combined.take(contract.maxTags)

        val aiLabels = ArrayList<String>(capped.size * 2)
        val allScores = LinkedHashMap<String, Float>(capped.size + 1)
        for ((name, score) in capped) {
            allScores[name] = score
            if (name !in aiLabels) aiLabels.add(name)
            translations[name.lowercase(Locale.ROOT)]?.forEach { zh ->
                if (zh !in aiLabels) aiLabels.add(zh)
            }
        }
        if (topRating != null && contract.includeRating) {
            allScores["rating:${topRating.first}"] = topRating.second
        }

        val mediaDomain = inferMediaDomain(capped)
        val topLabel = capped.firstOrNull()?.first ?: mediaDomain
        val topConf = capped.firstOrNull()?.second ?: 0f
        return SceneProvider.SceneResult(
            topLabel = topLabel,
            confidence = topConf,
            allScores = allScores,
            mediaDomain = mediaDomain,
            aiLabels = aiLabels,
        )
    }

    private fun extractFirstRow(value: Any?): FloatArray? = when (value) {
        is FloatArray -> value
        is Array<*> -> value.firstOrNull() as? FloatArray
        else -> null
    }
}
