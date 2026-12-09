package com.renyxin.localalbum.core.plugin.capability.builtin

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.graphics.BitmapFactory
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.renyxin.localalbum.core.concurrent.AnalysisSchedulingMode
import com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
import com.renyxin.localalbum.core.concurrent.InferenceDispatchers
import com.renyxin.localalbum.core.concurrent.InferenceMetrics
import com.renyxin.localalbum.core.concurrent.OnnxOptimizationCache
import com.renyxin.localalbum.core.concurrent.OnnxThreadPolicy
import com.renyxin.localalbum.core.concurrent.ThermalGuard
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.plugin.capability.PipelinedSemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer
import java.util.EnumSet
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * EVA02-CLIP 模型规格定义。
 *
 * 保持同一无审查（Merged-2B）谱系，对真人照片与二次元插画/漫画/AIGC 均有优秀跨模态对齐能力：
 * - [Eva02ClipProvider.SPEC_B16_224]：轻量 512 维、224 输入，推理计算量约为 L/14@336 的 1/10；
 * - [Eva02ClipProvider.SPEC_L14_336]：既有 768 维、336 输入，保持完全向后兼容。
 */
data class Eva02ClipSpec(
    val providerId: String,
    val modelId: String,
    val displayName: String,
    val visualOnnx: String,
    val textOnnx: String,
    val imageSize: Int,
    val embeddingDim: Int,
    val modelVersion: Int,
    val skipEnglishTranslation: Boolean = false,
)

/**
 * EVA02-CLIP 跨模态语义嵌入 Provider — 支持 B-16(224) 与 L-14(336) 同系无审查模型。
 *
 * 视觉编码器与文本编码器完全拆分懒加载：
 * - 后台批量索引（[embedImage]）只加载视觉编码器，不占用文本编码器与 BPE 词表内存；
 * - 交互式搜索/零样本锚点编码（[embedText]）只加载文本编码器与分词器，秒级响应。
 *
 * 视觉单飞会话配合自适应 intra-op 线程（2~4 核）与 ONNX 优化图磁盘缓存（[OnnxOptimizationCache]），
 * 并通过 [AnalysisBitmapResolver] 优先复用已解码的 1280px 预览图或视频封面帧。
 */
class Eva02ClipProvider(
    private val context: Context,
    private val assetDir: String = DEFAULT_ASSET_DIR,
    private val spec: Eva02ClipSpec = resolvePreferredSpec(context, assetDir),
) : PipelinedSemanticEmbedProvider {

    companion object {
        private const val TAG = "Eva02Clip"
        const val DEFAULT_ASSET_DIR = "models/eva02_clip"
        private const val VISUAL_ONNX = "eva02_visual_336_int8.onnx"
        private const val TEXT_ONNX = "eva02_text_int8.onnx"

        /** 模型版本号（L-14-336 保持 v5 兼容既有索引空间）。 */
        const val MODEL_VERSION = 5

        val SPEC_L14_336 = Eva02ClipSpec(
            providerId = "builtin:eva02_clip",
            modelId = "eva02-clip-l14-336",
            displayName = "EVA02-CLIP-L/14 跨模态语义检索",
            visualOnnx = VISUAL_ONNX,
            textOnnx = TEXT_ONNX,
            imageSize = 336,
            embeddingDim = 768,
            modelVersion = MODEL_VERSION,
        )

        val SPEC_B16_224 = Eva02ClipSpec(
            providerId = "builtin:eva02_clip_b16",
            modelId = "eva02-clip-b16-224",
            displayName = "EVA02-CLIP-B/16 轻量跨模态语义检索",
            visualOnnx = "eva02_b16_visual_224_int8.onnx",
            textOnnx = "eva02_b16_text_int8.onnx",
            imageSize = 224,
            embeddingDim = 512,
            modelVersion = 1,
        )

        private const val CONTEXT_LENGTH = 77
        private val NORM_MEAN = floatArrayOf(0.48145466f, 0.4578275f, 0.40821073f)
        private val NORM_STD = floatArrayOf(0.26862954f, 0.26130258f, 0.27577711f)
        private val NORM_LUT_R = FloatArray(256) { ((it * (1f / 255f)) - NORM_MEAN[0]) * (1f / NORM_STD[0]) }
        private val NORM_LUT_G = FloatArray(256) { ((it * (1f / 255f)) - NORM_MEAN[1]) * (1f / NORM_STD[1]) }
        private val NORM_LUT_B = FloatArray(256) { ((it * (1f / 255f)) - NORM_MEAN[2]) * (1f / NORM_STD[2]) }

        /**
         * 自动探测可用模型规格：若轻量同系无审查 B-16(224) 已放置于 `filesDir/models/eva02_clip/`
         * 或 `assets/models/eva02_clip/` 则优先选用，否则无缝回退内置 L-14(336)。
         */
        fun resolvePreferredSpec(context: Context, assetDir: String = DEFAULT_ASSET_DIR): Eva02ClipSpec {
            val workDir = File(context.filesDir, "models/eva02_clip")
            val b16LocalReady = File(workDir, SPEC_B16_224.visualOnnx).let { it.isFile && it.length() > 0L } &&
                File(workDir, SPEC_B16_224.textOnnx).let { it.isFile && it.length() > 0L }
            if (b16LocalReady) return SPEC_B16_224
            val assetList = runCatching { context.assets.list(assetDir)?.toSet() }.getOrNull().orEmpty()
            val b16AssetReady = SPEC_B16_224.visualOnnx in assetList && SPEC_B16_224.textOnnx in assetList
            return if (b16AssetReady) SPEC_B16_224 else SPEC_L14_336
        }
    }

    override val providerId: String = spec.providerId
    override val modelId: String = spec.modelId
    override val modelVersion: Int = spec.modelVersion
    override val displayName: String = spec.displayName
    override val embeddingDim: Int = spec.embeddingDim
    override val skipEnglishTranslation: Boolean = spec.skipEnglishTranslation
    private val imageSize: Int = spec.imageSize

    private val env: OrtEnvironment by lazy { NativeAiRuntime.getOrtEnvironment() }
    private val visualInitMutex = Mutex()
    private val textInitMutex = Mutex()
    private val textRunMutex = Mutex()

    @Volatile private var visualSession: OrtSession? = null
    @Volatile private var textSession: OrtSession? = null
    @Volatile private var tokenizer: ClipBpeTokenizer? = null
    @Volatile private var visualInputName: String = ""
    @Volatile private var textInputName: String = ""

    // 视觉 session 单飞（有界原生内存，内部启用多核 intra-op 并行）
    private val visualPoolSize: Int = 1
    private val visualSessionPool = ConcurrentLinkedDeque<OrtSession>()
    private val visualSemaphore = Semaphore(visualPoolSize)
    private val visualPoolMutex = Mutex()
    @Volatile private var visualModelPath: String? = null

    private val workDir: File by lazy { File(context.filesDir, "models/eva02_clip") }

    private val accelerationPrefs by lazy {
        context.getSharedPreferences("acceleration_policy", Context.MODE_PRIVATE)
    }

    private fun isVisualNnapiEnabled(): Boolean = false

    private fun disableVisualNnapi() {
        accelerationPrefs.edit().putBoolean("eva02_visual_nnapi_disabled:v1", true).apply()
    }

    private fun adaptiveIntraOpThreads(isVisual: Boolean): Int =
        OnnxThreadPolicy.resolve(
            if (isVisual) OnnxThreadPolicy.WorkloadKind.SINGLE_FLIGHT_BACKGROUND
            else OnnxThreadPolicy.WorkloadKind.LIGHTWEIGHT_TEXT,
        )

    /** 视觉模型固定单飞与固定输入形状，可安全启用 memoryPattern 与 arena 避免逐图反复 malloc/free。 */
    private fun createSessionOptions(
        useNnapi: Boolean,
        isVisual: Boolean,
        optLevel: OrtSession.SessionOptions.OptLevel = OrtSession.SessionOptions.OptLevel.ALL_OPT,
        optimizedOutPath: String? = null,
    ): OrtSession.SessionOptions {
        val threads = adaptiveIntraOpThreads(isVisual)
        return OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setOptimizationLevel(optLevel)
            if (!optimizedOutPath.isNullOrBlank()) {
                setOptimizedModelFilePath(optimizedOutPath)
            }
            // 视觉/文本均为固定形状单飞会话，启用固定形状内存复用显著降低 CPU 分配开销，
            // 阶段切换时由 release() 关闭会话即可完整归还内存。
            setMemoryPatternOptimization(true)
            setCPUArenaAllocator(true)
            if (useNnapi) {
                addNnapi(
                    EnumSet.of(
                        ai.onnxruntime.providers.NNAPIFlags.USE_FP16,
                        ai.onnxruntime.providers.NNAPIFlags.CPU_DISABLED,
                    ),
                )
                Log.i(TAG, "EVA02 visual ONNX NNAPI 候选后端已启用")
            } else {
                // XNNPACK EP 有独立的 intra_op_num_threads 选项；传空 Map 会退化为单线程执行。
                // 同时关闭 ORT CPU 线程池自旋，避免与 XNNPACK 内部 pthreadpool 抢核并降低大核发热。
                runCatching {
                    addConfigEntry("session.intra_op.allow_spinning", "0")
                    addConfigEntry("session.inter_op.allow_spinning", "0")
                    addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                }.onFailure { Log.w(TAG, "XNNPACK 启用失败: ${it.message}") }
            }
        }
    }

    private fun createVisualSession(path: String): OrtSession {
        if (!isVisualNnapiEnabled()) {
            return OnnxOptimizationCache.createCachedSession(
                context = context,
                env = env,
                cacheKey = "${spec.modelId}_visual_cpu",
                sourcePath = path,
            ) { optLevel, outPath ->
                createSessionOptions(
                    useNnapi = false,
                    isVisual = true,
                    optLevel = optLevel,
                    optimizedOutPath = outPath,
                )
            }
        }
        return try {
            createSessionOptions(useNnapi = true, isVisual = true).use { opts ->
                env.createSession(path, opts)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "EVA02 visual NNAPI 初始化失败，熔断并回退 CPU", error)
            disableVisualNnapi()
            OnnxOptimizationCache.createCachedSession(
                context = context,
                env = env,
                cacheKey = "${spec.modelId}_visual_cpu",
                sourcePath = path,
            ) { optLevel, outPath ->
                createSessionOptions(
                    useNnapi = false,
                    isVisual = true,
                    optLevel = optLevel,
                    optimizedOutPath = outPath,
                )
            }
        }
    }

    /** 仅加载视觉编码器（用于后台索引，避免加载文本编码器与 BPE 词表）。 */
    private suspend fun ensureVisualLoaded(): Boolean {
        if (visualSession != null) return true
        return visualInitMutex.withLock {
            if (visualSession != null) return@withLock true
            try {
                Log.i(TAG, "开始按需加载 EVA02 视觉编码器 (${spec.modelId})…")
                val visualFile = resolveOrCopyModelFile(spec.visualOnnx)
                visualModelPath = visualFile.absolutePath
                val vs = createVisualSession(visualFile.absolutePath)
                visualInputName = vs.inputNames.first()
                visualSession = vs
                visualSessionPool.clear()
                visualSessionPool.add(vs)
                Log.i(TAG, "EVA02 视觉编码器就绪: ${spec.modelId}, size=${visualFile.length() / 1024}KB")
                true
            } catch (e: Throwable) {
                Log.e(TAG, "EVA02 视觉编码器加载失败: ${e.javaClass.simpleName}: ${e.message}", e)
                false
            }
        }
    }

    /** 仅加载文本编码器与 BPE 分词器（用于语义搜索与零样本锚点编码，不加载大体积视觉模型）。 */
    private suspend fun ensureTextLoaded(): Boolean {
        if (textSession != null && tokenizer != null) return true
        return textInitMutex.withLock {
            if (textSession != null && tokenizer != null) return@withLock true
            try {
                Log.i(TAG, "开始按需加载 EVA02 文本编码器 (${spec.modelId})…")
                val textFile = resolveOrCopyModelFile(spec.textOnnx)
                val tk = tokenizer ?: ClipBpeTokenizer(context, assetDir, CONTEXT_LENGTH).also {
                    tokenizer = it
                }
                val ts = OnnxOptimizationCache.createCachedSession(
                    context = context,
                    env = env,
                    cacheKey = "${spec.modelId}_text_cpu",
                    sourcePath = textFile.absolutePath,
                ) { optLevel, outPath ->
                    createSessionOptions(
                        useNnapi = false,
                        isVisual = false,
                        optLevel = optLevel,
                        optimizedOutPath = outPath,
                    )
                }
                textInputName = ts.inputNames.first()
                textSession = ts
                Log.i(TAG, "EVA02 文本编码器就绪: ${spec.modelId}, vocab=${tk.vocabSize}")
                true
            } catch (e: Throwable) {
                Log.e(TAG, "EVA02 文本编码器加载失败: ${e.javaClass.simpleName}: ${e.message}", e)
                false
            }
        }
    }

    /**
     * 优先使用用户放入 `filesDir/models/eva02_clip/` 的同系模型，否则从 assets 复制并写版本标记。
     */
    private fun resolveOrCopyModelFile(modelFileName: String): File {
        workDir.mkdirs()
        val target = File(workDir, modelFileName)
        val marker = File(workDir, ".copied_v${spec.modelVersion}_$modelFileName")
        val assetExists = runCatching {
            context.assets.list(assetDir)?.contains(modelFileName) == true
        }.getOrDefault(false)
        if (!assetExists && target.isFile && target.length() > 0L) {
            return target
        }
        if (target.exists() && target.length() > 0 && marker.exists()) return target
        context.assets.open("$assetDir/$modelFileName").use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        marker.createNewFile()
        return target
    }

    override suspend fun prepareImageInput(
        file: File,
        context: SemanticEmbedProvider.ImageContext?,
    ): Any? = withContext(Dispatchers.IO) {
        // 优先复用 ThumbnailCacheDao 中已解码并旋转校正的 1280px 预览图（对 B-16 甚至允许复用 256px grid 或视频封面帧）
        val minCacheDim = if (imageSize <= 224) 256 else 512
        val bitmap = AnalysisBitmapResolver.decodeForAnalysis(
            originalFile = file,
            maxDim = (imageSize * 2).coerceAtLeast(512),
            minAcceptableCacheDim = minCacheDim,
            allowVideoPoster = true,
            allowCroppedGridFallback = imageSize <= 224,
        ) ?: return@withContext null
        try {
            preprocessImage(bitmap)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "EVA02 图像预处理失败: ${file.name}", e)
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
        val input = preparedInput as? java.nio.FloatBuffer ?: return@withContext null
        if (!ensureVisualLoaded()) return@withContext null
        try {
            // 视觉模型是语义扫描主瓶颈；统一记录 CPU/NNAPI 的 P50/P95 对照数据。
            withVisualSession { session ->
                input.rewind()
                val tensor = OnnxTensor.createTensor(
                    env, input,
                    longArrayOf(1, 3, imageSize.toLong(), imageSize.toLong()),
                )
                try {
                    val backend = if (isVisualNnapiEnabled()) {
                        InferenceMetrics.Backend.ONNX_NNAPI
                    } else {
                        InferenceMetrics.Backend.CPU_DEFAULT
                    }
                    InferenceMetrics.measure("model:eva02_visual:onnx", backend) {
                        session.run(mapOf(visualInputName to tensor))
                    }.use { result ->
                        val vec = extractPooledVector(result, embeddingDim)
                        vec?.let { l2Normalize(it) }
                    }
                } finally {
                    runCatching { tensor.close() }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "EVA02 图像嵌入失败: ${file.name}", e)
            null
        }
    }

    override suspend fun embedImage(
        file: File,
        context: SemanticEmbedProvider.ImageContext?,
    ): FloatArray? = withContext(Dispatchers.IO) {
        if (!ensureVisualLoaded()) return@withContext null
        val prepared = prepareImageInput(file, context) ?: return@withContext null
        embedPreparedInput(prepared, file, context)
    }

    private val visualGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * 从视觉 session 池获取实例执行推理；归还前核对代次，若推理期间触发 release() 则立即关闭防止泄漏。
     */
    private suspend fun <T> withVisualSession(block: suspend (OrtSession) -> T): T {
        val gen = visualGeneration.get()
        val path = visualModelPath ?: throw IllegalStateException("EVA02 visual 未加载")
        return visualSemaphore.withPermit {
            var reusableSession = visualSessionPool.poll() ?: visualPoolMutex.withLock {
                if (visualGeneration.get() != gen || visualSession == null) {
                    throw IllegalStateException("EVA02 visual 已在推理等待期间释放")
                }
                visualSessionPool.poll() ?: createVisualSession(path)
            }
            try {
                block(reusableSession)
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException || !isVisualNnapiEnabled()) throw error
                Log.w(TAG, "EVA02 visual NNAPI 推理失败，熔断并以 CPU 重试", error)
                runCatching { reusableSession.close() }
                disableVisualNnapi()
                reusableSession = createVisualSession(path)
                block(reusableSession)
            } finally {
                val returned = visualPoolMutex.withLock {
                    if (visualGeneration.get() == gen && visualSession != null) {
                        visualSessionPool.add(reusableSession)
                        true
                    } else {
                        false
                    }
                }
                if (!returned) {
                    runCatching { reusableSession.close() }
                }
            }
        }
    }

    @Suppress("unused")
    private fun visualSessionRef(): OrtSession? = visualSession

    override suspend fun embedText(query: String): FloatArray = withContext(Dispatchers.IO) {
        if (!ensureTextLoaded()) {
            Log.e(TAG, "embedText: ensureTextLoaded 返回 false，文本模型未就绪")
            return@withContext FloatArray(embeddingDim)
        }
        textRunMutex.withLock {
            val session = textSession ?: return@withLock FloatArray(embeddingDim)
            val tk = tokenizer ?: return@withLock FloatArray(embeddingDim)
            try {
                val effectiveQuery = if (skipEnglishTranslation) {
                    query.trim()
                } else {
                    com.renyxin.localalbum.core.search.BilingualQueryBridge.toClipPrompt(query)
                }
                val ids = tk.encode(effectiveQuery)
                val longBuf = LongBuffer.wrap(ids)
                val vec = OnnxTensor.createTensor(env, longBuf, longArrayOf(1, CONTEXT_LENGTH.toLong())).use { tensor ->
                    session.run(mapOf(textInputName to tensor)).use { result ->
                        extractPooledVector(result, embeddingDim)
                    }
                }
                if (vec == null || vec.all { it == 0f }) {
                    Log.e(TAG, "embedText: 推理返回空向量或全零向量, vec=${vec?.size}")
                    FloatArray(embeddingDim)
                } else {
                    Log.d(TAG, "embedText: 成功 (${spec.modelId}), dim=${vec.size}, prompt=$effectiveQuery")
                    l2Normalize(vec)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "embedText: 文本嵌入失败: $query", e)
                FloatArray(embeddingDim)
            }
        }
    }

    override suspend fun release() {
        visualInitMutex.withLock {
            visualPoolMutex.withLock {
                visualGeneration.incrementAndGet()
                visualSession = null
                val toClose = ArrayList<OrtSession>()
                while (true) {
                    toClose += visualSessionPool.poll() ?: break
                }
                toClose.forEach { runCatching { it.close() } }
                visualModelPath = null
            }
        }
        textInitMutex.withLock {
            textRunMutex.withLock {
                runCatching { textSession?.close() }
                textSession = null
                tokenizer = null
            }
        }
    }

    // ---- 图像预处理：短边缩放到 imageSize + 中心子矩形直接取像素 + 256 项 LUT 归一化，CHW ----

    internal fun preprocessImage(bitmap: Bitmap): java.nio.FloatBuffer {
        val size = imageSize
        val w = bitmap.width
        val h = bitmap.height
        val scale = size.toFloat() / minOf(w, h)
        val sw = (w * scale).toInt().coerceAtLeast(size)
        val sh = (h * scale).toInt().coerceAtLeast(size)
        val scaled = if (sw != w || sh != h) Bitmap.createScaledBitmap(bitmap, sw, sh, true) else bitmap
        val x = ((sw - size) / 2).coerceAtLeast(0)
        val y = ((sh - size) / 2).coerceAtLeast(0)
        val planeSize = size * size
        val px = IntArray(planeSize)
        try {
            // 直接从 scaled 的中心 (x, y) 子区域提取像素，省去一次中间裁剪 Bitmap 的分配与拷贝
            scaled.getPixels(px, 0, size, x, y, size, size)
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
        val floats = FloatArray(planeSize * 3)
        val lutR = NORM_LUT_R
        val lutG = NORM_LUT_G
        val lutB = NORM_LUT_B
        val gOffset = planeSize
        val bOffset = planeSize * 2
        for (i in 0 until planeSize) {
            val argb = px[i]
            floats[i] = lutR[(argb shr 16) and 0xFF]
            floats[gOffset + i] = lutG[(argb shr 8) and 0xFF]
            floats[bOffset + i] = lutB[argb and 0xFF]
        }
        val buf = ByteBuffer.allocateDirect(planeSize * 3 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(floats)
        buf.rewind()
        return buf
    }

    /**
     * 从 ONNX 输出中提取池化后的 [dim] 维向量。
     * EVA02 输出 `*_embeddings`([1,dim])，优先取一维输出；若仅有多维输出则对 token 维取均值。
     */
    private fun extractPooledVector(result: OrtSession.Result, dim: Int): FloatArray? {
        for (entry in result) {
            val value = entry.value.value ?: continue
            // 一维输出 [1, dim]
            if (value is Array<*> && value.size == 1 && value[0] is FloatArray) {
                val arr = value[0] as FloatArray
                if (arr.size == dim) return arr
            }
        }
        // 兜底：取第一个 [1, N, dim] 输出，对 N 维均值池化
        for (entry in result) {
            val value = entry.value.value ?: continue
            if (value is Array<*> && value.size == 1 && value[0] is Array<*>) {
                val tokens = value[0] as Array<*>
                if (tokens.isNotEmpty() && tokens[0] is FloatArray && (tokens[0] as FloatArray).size == dim) {
                    val out = FloatArray(dim)
                    for (t in tokens) {
                        val fa = t as FloatArray
                        for (i in 0 until dim) out[i] += fa[i]
                    }
                    val inv = 1f / tokens.size
                    for (i in 0 until dim) out[i] *= inv
                    return out
                }
            }
        }
        return null
    }

    private fun l2Normalize(vec: FloatArray): FloatArray {
        var sum = 0.0
        for (v in vec) sum += (v * v).toDouble()
        val norm = kotlin.math.sqrt(sum)
        if (norm > 1e-6f) {
            val inv = (1.0 / norm).toFloat()
            for (i in vec.indices) vec[i] *= inv
        }
        return vec
    }

}
