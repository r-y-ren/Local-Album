package com.renyxin.localalbum.core.plugin.modelimport.providers

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.renyxin.localalbum.core.concurrent.OnnxThreadPolicy
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.PipelinedSemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ImportedSlotContract
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import com.renyxin.localalbum.core.plugin.modelimport.SemanticEncodedText
import com.renyxin.localalbum.core.plugin.modelimport.SemanticTextTokenizer
import com.renyxin.localalbum.core.plugin.modelimport.SemanticTextTokenizerLoader
import com.renyxin.localalbum.core.search.BilingualQueryBridge
import com.renyxin.localalbum.edition.EditionConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer

/**
 * 本地导入的 `semantic` 槽位（`clip_dual_encoder_onnx`）Provider。
 *
 * - 构造时不触发任何原生运行时初始化；视觉与文本会话分别按需懒加载。
 * - `modelId`、`modelVersion`、`embeddingDim`、`providerId` 精确透传给 [SemanticVectorSpace.from]，
 *   确保向量空间与内置模型完全隔离。
 */
class ImportedClipSemanticProvider internal constructor(
    private val record: ImportedModelRecord,
    private val sessionFactory: ImportedOnnxSessionFactory,
    private val bitmapDecoder: suspend (File, Int) -> Bitmap?,
    private val tokenizerLoader: SemanticTextTokenizerLoader,
) : PipelinedSemanticEmbedProvider {

    internal constructor(
        record: ImportedModelRecord,
        sessionFactory: ImportedOnnxSessionFactory,
        bitmapDecoder: suspend (File, Int) -> Bitmap?,
    ) : this(
        record = record,
        sessionFactory = sessionFactory,
        bitmapDecoder = bitmapDecoder,
        tokenizerLoader = EditionConfiguration.createSemanticTextTokenizerLoader(),
    )

    constructor(
        context: Context,
        record: ImportedModelRecord,
    ) : this(
        record = record,
        sessionFactory = AndroidImportedOnnxSessionFactory(context.applicationContext),
        bitmapDecoder = { file, imageSize ->
            val minCacheDim = if (imageSize <= 224) 256 else 512
            AnalysisBitmapResolver.decodeForAnalysis(
                originalFile = file,
                maxDim = (imageSize * 2).coerceAtLeast(512),
                minAcceptableCacheDim = minCacheDim,
                allowVideoPoster = true,
                allowCroppedGridFallback = imageSize <= 224,
            )
        },
    )

    companion object {
        private const val TAG = "ImportedClipSemantic"
    }

    private val contract: ImportedSlotContract.SemanticClipContract =
        record.manifest.contract as? ImportedSlotContract.SemanticClipContract
            ?: error("ImportedClipSemanticProvider 需要 SemanticClipContract")

    private val modelDir = File(record.storageDirPath)

    override val providerId: String = record.providerId
    override val modelId: String = record.modelId
    override val modelVersion: Int = record.modelVersion
    override val displayName: String = record.displayName
    override val embeddingDim: Int = contract.embeddingDim
    override val skipEnglishTranslation: Boolean = contract.skipEnglishTranslation

    private val visualMutex = Mutex()
    private val textMutex = Mutex()

    @Volatile private var visualSession: ImportedOnnxSessionHandle? = null
    @Volatile private var visualInputName: String = ""

    @Volatile private var textSession: ImportedOnnxSessionHandle? = null
    @Volatile private var textInputName: String = ""
    @Volatile private var textInputType: TensorDataType = TensorDataType.INT64
    @Volatile private var tokenizer: SemanticTextTokenizer? = null

    private val effectiveSeqLen: Int =
        if (record.manifest.schemaVersion >= 2) contract.maxSeqLen else contract.contextLength

    private val normLutR = FloatArray(256) { ((it * (1f / 255f)) - contract.mean[0]) * (1f / contract.std[0]) }
    private val normLutG = FloatArray(256) { ((it * (1f / 255f)) - contract.mean[1]) * (1f / contract.std[1]) }
    private val normLutB = FloatArray(256) { ((it * (1f / 255f)) - contract.mean[2]) * (1f / contract.std[2]) }

    override suspend fun prepareImageInput(
        file: File,
        context: SemanticEmbedProvider.ImageContext?,
    ): Any? = withContext(Dispatchers.IO) {
        val bitmap = bitmapDecoder(file, contract.imageSize) ?: return@withContext null
        try {
            preprocessImage(bitmap)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "导入语义图像预处理内存不足: ${file.name}", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "导入语义图像预处理失败: ${file.name}", e)
            null
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    override suspend fun embedPreparedInput(
        preparedInput: Any,
        file: File,
        context: SemanticEmbedProvider.ImageContext?,
    ): FloatArray? = withContext(Dispatchers.IO) {
        val inputBuffer = preparedInput as? FloatBuffer ?: return@withContext null
        visualMutex.withLock {
            val session = ensureVisualSessionLocked() ?: return@withLock null
            try {
                inputBuffer.rewind()
                val shape = longArrayOf(
                    1L,
                    3L,
                    contract.imageSize.toLong(),
                    contract.imageSize.toLong(),
                )
                session.run(
                    mapOf(visualInputName to ImportedOnnxTensorInput.FloatTensor(inputBuffer, shape)),
                ).use { result ->
                    val vec = extractPooledVector(result.outputs, embeddingDim) ?: return@use null
                    if (contract.l2Normalize) l2Normalize(vec) else vec
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "导入语义图像推理失败: ${file.name}", e)
                null
            }
        }
    }

    override suspend fun embedImage(
        file: File,
        context: SemanticEmbedProvider.ImageContext?,
    ): FloatArray? = withContext(Dispatchers.IO) {
        val prepared = prepareImageInput(file, context) ?: return@withContext null
        embedPreparedInput(prepared, file, context)
    }

    override suspend fun embedText(query: String): FloatArray = withContext(Dispatchers.IO) {
        textMutex.withLock {
            val session = ensureTextSessionLocked() ?: return@withLock FloatArray(embeddingDim)
            val tk = tokenizer ?: return@withLock FloatArray(embeddingDim)
            try {
                val effectiveQuery = if (skipEnglishTranslation) {
                    query.trim()
                } else {
                    BilingualQueryBridge.toClipPrompt(query)
                }
                val encoded = tk.encode(effectiveQuery, effectiveSeqLen)
                val feed = buildTextFeedInputs(session, encoded, effectiveSeqLen)

                val vec = session.run(feed).use { result ->
                    extractPooledVector(
                        outputs = result.outputs,
                        dim = embeddingDim,
                        pooling = contract.pooling,
                        attentionMask = encoded.attentionMask,
                    )
                }
                if (vec == null || vec.all { it == 0f }) {
                    FloatArray(embeddingDim)
                } else if (contract.l2Normalize) {
                    l2Normalize(vec)
                } else {
                    vec
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "导入语义文本推理失败 (len=${query.length})", e)
                FloatArray(embeddingDim)
            }
        }
    }

    override suspend fun release() {
        visualMutex.withLock {
            runCatching { visualSession?.close() }
            visualSession = null
            visualInputName = ""
        }
        textMutex.withLock {
            runCatching { textSession?.close() }
            textSession = null
            textInputName = ""
            tokenizer = null
        }
    }

    private fun ensureVisualSessionLocked(): ImportedOnnxSessionHandle? {
        visualSession?.let { return it }
        return try {
            val relPath = record.manifest.files.getValue("visualModel")
            val visualFile = File(modelDir, relPath)
            val cacheKey = ImportedModelStorage.ortCacheKeyForProvider(providerId, "visual")
            val session = sessionFactory.createSession(
                cacheKey = cacheKey,
                modelFile = visualFile,
                disableXnnpack = false,
                intraOpThreads = OnnxThreadPolicy.resolve(OnnxThreadPolicy.WorkloadKind.SINGLE_FLIGHT_BACKGROUND),
            )
            visualInputName = session.inputNames.first()
            visualSession = session
            session
        } catch (e: Throwable) {
            Log.e(TAG, "加载导入语义视觉模型失败 ($providerId): ${e.message}", e)
            null
        }
    }

    private fun ensureTextSessionLocked(): ImportedOnnxSessionHandle? {
        textSession?.let { if (tokenizer != null) return it }
        return try {
            if (tokenizer == null) {
                tokenizer = tokenizerLoader.load(record)
            }
            val textFile = File(modelDir, record.manifest.files.getValue("textModel"))
            val cacheKey = ImportedModelStorage.ortCacheKeyForProvider(providerId, "text")
            val session = sessionFactory.createSession(
                cacheKey = cacheKey,
                modelFile = textFile,
                disableXnnpack = false,
                intraOpThreads = OnnxThreadPolicy.resolve(OnnxThreadPolicy.WorkloadKind.LIGHTWEIGHT_TEXT),
            )
            val inputName = contract.inputBindings?.inputIdsName ?: session.inputNames.first()
            textInputName = inputName
            textInputType = session.inputDataType(inputName)
            textSession = session
            session
        } catch (e: Throwable) {
            Log.e(TAG, "加载导入语义文本模型失败 ($providerId): ${e.message}", e)
            null
        }
    }

    internal fun buildTextFeedInputs(
        session: ImportedOnnxSessionHandle,
        encoded: SemanticEncodedText,
        seqLen: Int,
    ): Map<String, ImportedOnnxTensorInput> {
        val shape = longArrayOf(1L, seqLen.toLong())
        val bindings = contract.inputBindings
        val forcedType = when (bindings?.dtype) {
            "int32" -> TensorDataType.INT32
            "int64" -> TensorDataType.INT64
            else -> null
        }

        fun toTensorInput(name: String, values: LongArray): ImportedOnnxTensorInput {
            val dt = forcedType ?: session.inputDataType(name)
            return if (dt == TensorDataType.INT32) {
                val ints = IntArray(values.size) { i -> values[i].toInt() }
                ImportedOnnxTensorInput.Int32Tensor(IntBuffer.wrap(ints), shape)
            } else {
                ImportedOnnxTensorInput.Int64Tensor(LongBuffer.wrap(values), shape)
            }
        }

        val feed = LinkedHashMap<String, ImportedOnnxTensorInput>(3)
        if (bindings != null) {
            feed[bindings.inputIdsName] = toTensorInput(bindings.inputIdsName, encoded.inputIds)
            bindings.attentionMaskName?.let { maskName ->
                feed[maskName] = toTensorInput(maskName, encoded.attentionMask)
            }
            bindings.tokenTypeIdsName?.let { typeName ->
                feed[typeName] = toTensorInput(typeName, encoded.tokenTypeIds)
            }
        } else {
            val singleName = textInputName.ifEmpty { session.inputNames.first() }
            feed[singleName] = toTensorInput(singleName, encoded.inputIds)
        }
        return feed
    }

    internal fun preprocessImage(bitmap: Bitmap): FloatBuffer {
        val size = contract.imageSize
        val prepared = if (contract.resizeMode == ModelImportSpec.RESIZE_SQUASH) {
            squashResize(bitmap, size)
        } else {
            centerCrop(bitmap, size)
        }
        val planeSize = size * size
        val px = IntArray(planeSize)
        try {
            prepared.getPixels(px, 0, size, 0, 0, size, size)
        } finally {
            if (prepared !== bitmap && !prepared.isRecycled) prepared.recycle()
        }
        val floats = FloatArray(planeSize * 3)
        val lutR = normLutR
        val lutG = normLutG
        val lutB = normLutB
        val gOffset = planeSize
        val bOffset = planeSize * 2
        for (i in 0 until planeSize) {
            val argb = px[i]
            floats[i] = lutR[(argb shr 16) and 0xFF]
            floats[gOffset + i] = lutG[(argb shr 8) and 0xFF]
            floats[bOffset + i] = lutB[argb and 0xFF]
        }
        val buf = ByteBuffer.allocateDirect(planeSize * 3 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buf.put(floats)
        buf.rewind()
        return buf
    }

    private fun squashResize(src: Bitmap, size: Int): Bitmap {
        val w = src.width
        val h = src.height
        require(w > 0 && h > 0 && size > 0) {
            "无效图像或目标尺寸: ${w}x$h -> $size"
        }
        return if (w == size && h == size) {
            src
        } else {
            Bitmap.createScaledBitmap(src, size, size, true)
        }
    }

    private fun centerCrop(src: Bitmap, size: Int): Bitmap {
        val w = src.width
        val h = src.height
        require(w > 0 && h > 0 && size > 0) {
            "无效图像或目标尺寸: ${w}x$h -> $size"
        }
        val shortSide = minOf(w, h)
        val cropX = (w - shortSide) / 2
        val cropY = (h - shortSide) / 2
        val square = if (w != shortSide || h != shortSide) {
            Bitmap.createBitmap(src, cropX, cropY, shortSide, shortSide)
        } else {
            src
        }
        if (shortSide == size) {
            return square
        }
        return try {
            Bitmap.createScaledBitmap(square, size, size, true)
        } finally {
            if (square !== src && !square.isRecycled) {
                square.recycle()
            }
        }
    }

    internal fun extractPooledVector(
        outputs: Map<String, Any?>,
        dim: Int,
        pooling: String = ModelImportSpec.POOLING_MEAN,
        attentionMask: LongArray? = null,
    ): FloatArray? {
        for (value in outputs.values) {
            if (value is Array<*> && value.size == 1 && value[0] is FloatArray) {
                val arr = value[0] as FloatArray
                if (arr.size == dim) return arr.copyOf()
            }
        }
        for (value in outputs.values) {
            if (value is Array<*> && value.size == 1 && value[0] is Array<*>) {
                val tokens = value[0] as Array<*>
                if (tokens.isNotEmpty() && tokens[0] is FloatArray && (tokens[0] as FloatArray).size == dim) {
                    return when (pooling) {
                        ModelImportSpec.POOLING_CLS,
                        ModelImportSpec.POOLING_FIRST_OUTPUT,
                        -> (tokens[0] as FloatArray).copyOf()
                        ModelImportSpec.POOLING_EOS -> {
                            val lastActive = attentionMask?.indexOfLast { it == 1L } ?: -1
                            val idx = if (lastActive in tokens.indices) lastActive else tokens.lastIndex
                            (tokens[idx] as FloatArray).copyOf()
                        }
                        else -> {
                            val out = FloatArray(dim)
                            var count = 0
                            for (tIdx in tokens.indices) {
                                if (attentionMask != null && tIdx < attentionMask.size && attentionMask[tIdx] != 1L) {
                                    continue
                                }
                                val fa = tokens[tIdx] as FloatArray
                                for (i in 0 until dim) out[i] += fa[i]
                                count++
                            }
                            if (count == 0) {
                                for (t in tokens) {
                                    val fa = t as FloatArray
                                    for (i in 0 until dim) out[i] += fa[i]
                                    count++
                                }
                            }
                            val inv = 1f / count
                            for (i in 0 until dim) out[i] *= inv
                            out
                        }
                    }
                }
            }
        }
        return null
    }

    internal fun l2Normalize(vec: FloatArray): FloatArray {
        var sum = 0.0
        for (v in vec) sum += (v * v).toDouble()
        val norm = kotlin.math.sqrt(sum)
        if (norm > 1e-6) {
            val inv = (1.0 / norm).toFloat()
            for (i in vec.indices) vec[i] *= inv
        }
        return vec
    }
}
