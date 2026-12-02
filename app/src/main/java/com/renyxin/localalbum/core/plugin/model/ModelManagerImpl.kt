package com.renyxin.localalbum.core.plugin.model

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.renyxin.localalbum.core.concurrent.AccelerationBackend
import com.renyxin.localalbum.core.concurrent.AccelerationPolicyRegistry
import com.renyxin.localalbum.core.concurrent.InferenceMetrics
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.File
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.zip.ZipInputStream

/**
 * 模型管理器默认实现（Phase 0 改进计划 + ONNX 扩展）。
 *
 * 支持两种运行时：
 * - TFLite: 通过 [Interpreter] 推理
 * - ONNX: 通过 [OrtSession] 推理
 *
 * 内部组件：
 * - [downloadManager]（注入的 [ModelDownloadManagerV2]）— 下载与缓存
 * - TFLite [Interpreter] 池 — 加载/卸载
 * - ONNX [OrtSession] 池 — 加载/卸载
 * - 状态追踪 — [StateFlow] 驱动
 */
class ModelManagerImpl(
    private val context: Context,
    private val downloadManager: ModelDownloadManagerV2,
) : ModelManager {

    companion object {
        private const val TAG = "ModelManager"

        /** 模型管理器持久化标记使用的 SharedPreferences 文件名。 */
        private const val PREFS_NAME = "model_manager_prefs"

        /** 「随包内置模型已复制到本地」标记的 key（v2：换名以重置旧版标记）。 */
        private const val KEY_BUNDLED_MODELS_COPIED = "bundled_models_copied_v2"
    }

    /** Phase 6: 推理调度器（优先级队列 + 并发控制） */

    /** Phase 6: 模型版本追踪器（持久化版本号，检测升级触发重建） */

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    /** Serializes consumer admission with exact eviction so a new consumer cannot race a close. */
    private val consumerLifecycle = ModelConsumerLifecycle()

    // ---- 内部存储 ----

    // 修复：改用 ConcurrentHashMap，避免 evictModel/getInterpreter 等无锁访问与
    // ensureModelReady/runInference 锁内访问并发修改导致 ConcurrentModificationException。
    private val descriptors = java.util.concurrent.ConcurrentHashMap<String, ModelManager.ModelDescriptor>()
    private val interpreters = java.util.concurrent.ConcurrentHashMap<String, Interpreter>()
    private val onnxSessions = java.util.concurrent.ConcurrentHashMap<String, OrtSession>()
    private val stateFlows = java.util.concurrent.ConcurrentHashMap<String, MutableStateFlow<ModelManager.ModelState>>()
    private val allStatesFlow = MutableStateFlow<List<ModelManager.ModelState>>(emptyList())

    /**
     * 修复：按 modelId 的推理锁。TFLite Interpreter / ONNX Session 非线程安全，
     * 同一模型的并发推理需串行；不同模型可并发，避免原全局 mutex 把所有推理串行化。
     */
    private val inferenceLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private fun inferenceLockFor(modelId: String): Mutex =
        inferenceLocks.computeIfAbsent(modelId) { Mutex() }

    // ---- TFLite Interpreter 池（多核并行优化）----
    //
    // TFLite Interpreter 实例非线程安全，同一实例并发 run 会崩溃。
    // 为支持文件级并行推理，维护一个由共享只读 MappedByteBuffer 创建的
    // Interpreter 池：每个并发 worker 通过信号量获取独立实例，实现真正的多核并行。
    // 模型权重通过 mmap 共享，多实例仅额外占用各自的中间张量内存。

    /** 每个 modelId 的共享只读模型缓冲区（mmap），供池中多个 Interpreter 复用。 */
    private val tfliteBuffers = java.util.concurrent.ConcurrentHashMap<String, MappedByteBuffer>()

    /** 每个 modelId 的空闲 Interpreter 队列（线程安全）。 */
    private val tfliteFreePools = java.util.concurrent.ConcurrentHashMap<String, ConcurrentLinkedDeque<Interpreter>>()

    /** 每个 modelId 的信号量，限制并发推理数 = 池大小。 */
    private val tfliteSemaphores = java.util.concurrent.ConcurrentHashMap<String, Semaphore>()

    /**
     * CPU 模型保持多实例并行；未来通过真机验证启用的硬件后端固定从单飞开始，
     * 避免多个 session 争用同一 NPU。
     */
    private fun tflitePolicy(modelId: String) = AccelerationPolicyRegistry.forTflite(context, modelId)

    private fun tflitePoolSize(modelId: String): Int = tflitePolicy(modelId).poolSize

    private fun onnxPolicy(modelId: String) = AccelerationPolicyRegistry.forOnnx(context, modelId)

    private fun onnxPoolSize(modelId: String): Int = onnxPolicy(modelId).poolSize

    private fun tfliteMetricsBackend(modelId: String): InferenceMetrics.Backend =
        tflitePolicy(modelId).effectiveBackend.metricsBackend

    private fun onnxMetricsBackend(modelId: String): InferenceMetrics.Backend =
        onnxPolicy(modelId).effectiveBackend.metricsBackend

    /** 池操作互斥锁（仅保护「取出或创建」的检查-创建原子性，run 不持锁）。 */
    private val tflitePoolMutex = Mutex()

    // ---- ONNX Session 池（多核并行优化）----
    //
    // 单个 OrtSession 的 intra-op 线程池为 session 级共享，setIntraOpNumThreads(1) 后
    // 线程池仅 1 线程，多个并发 session.run 会被该线程池串行化（单核瓶颈根因）。
    // 本池为每个并发 worker 提供独立 session（各自独立线程池），让 N 个并发推理跑在 N 核上。
    // 多个 session 共享同一模型文件的 mmap 只读页，内存代价仅为各 session 的内部张量缓冲。

    /** 每个 modelId 的模型文件路径，用于按需创建新 session。 */
    private val onnxModelPaths = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 每个 modelId 的空闲 OrtSession 队列。 */
    private val onnxFreePools = java.util.concurrent.ConcurrentHashMap<String, ConcurrentLinkedDeque<OrtSession>>()

    /** 每个 modelId 的信号量，限制并发推理数 = 池大小。 */
    private val onnxSemaphores = java.util.concurrent.ConcurrentHashMap<String, Semaphore>()

    /** ONNX 池操作互斥锁。 */
    private val onnxPoolMutex = Mutex()

    // ---- ONNX 环境 ----

    private val ortEnv: OrtEnvironment by lazy { NativeAiRuntime.getOrtEnvironment() }

    /**
     * 创建配置好的 ONNX SessionOptions：intra/inter op 线程设为 1（配合文件级并行，
     * 避免 oversubscription），启用 XNNPACK（ARM NEON 优化）。
     *
     * 例外（XNNPACK EP 下会触发原生崩溃 SIGABRT/SIGSEGV，需禁用）：
     * - model:insightface_det — SCRFD det_10g createSession 在 XNNPACK 下 abort
     * - model:paddleocr_det / model:paddleocr_rec — PP-OCRv5/v6 rec session.run 在
     *   XNNPACK 下 SIGSEGV（det 正常但 rec 崩溃，输入形状已验证匹配，排除形状问题）。
     *   禁用 XNNPACK 后回退到默认 CPU EP，OCR 推理仍可正常完成。
     * - model:insightface_rec — w600k_r50 session.run 在 XNNPACK 下破坏原生堆，
     *   后续 Bitmap 操作（recycle/getInfo/allocate）随机命中已释放内存而 SIGBUS/SIGSEGV
     *   （OnePlus PLC110/Android 16，40000+ 张批量人脸识别时必现；堆损坏特征为崩溃点漂移）。
     */
    private fun createOnnxSessionOptions(
        modelId: String = "",
        optLevel: OrtSession.SessionOptions.OptLevel = OrtSession.SessionOptions.OptLevel.ALL_OPT,
        optimizedOutPath: String? = null,
    ): OrtSession.SessionOptions =
        OrtSession.SessionOptions().apply {
            val threads = com.renyxin.localalbum.core.concurrent.OnnxThreadPolicy.resolveForModel(modelId)
            setOptimizationLevel(optLevel)
            if (!optimizedOutPath.isNullOrBlank()) {
                setOptimizedModelFilePath(optimizedOutPath)
            }
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            if (threads > 1) {
                // 多线程 CPU EP / XNNPACK 均关闭自旋等待，避免空闲核心空转引起发热与抢核。
                runCatching {
                    addConfigEntry("session.intra_op.allow_spinning", "0")
                    addConfigEntry("session.inter_op.allow_spinning", "0")
                }
            }
            // 长批次中 arena 会按历史峰值保留原生工作区；多个模型再乘以对象池大小后
            // 会造成 GB 级常驻。关闭两项缓存，使单次推理结束后工作区可被系统回收。
            setMemoryPatternOptimization(false)
            setCPUArenaAllocator(false)
            if (onnxPolicy(modelId).effectiveBackend == AccelerationBackend.ONNX_NNAPI) {
                // CPU_DISABLED 防止模型仅部分分区后把未支持算子静默留在 CPU，确保本轮
                // smoke test 测到的是实际 NNAPI 图覆盖；失败会触发 CPU session 回退。
                addNnapi(
                    java.util.EnumSet.of(
                        ai.onnxruntime.providers.NNAPIFlags.USE_FP16,
                        ai.onnxruntime.providers.NNAPIFlags.CPU_DISABLED,
                    ),
                )
                Log.i(TAG, "ONNX NNAPI 候选后端已启用: $modelId")
            } else {
                // XNNPACK 不兼容模型黑名单：禁用 XNNPACK 以避免原生层崩溃
                val xnnpackBlocklist = setOf(
                    "model:insightface_det",
                    "model:insightface_rec",
                    "model:paddleocr_det",
                    "model:paddleocr_rec",
                )
                if (modelId !in xnnpackBlocklist) {
                    runCatching {
                        if (threads > 1) {
                            addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                        } else {
                            addXnnpack(emptyMap())
                        }
                    }.onFailure { Log.w(TAG, "XNNPACK 启用失败，回退默认 EP: ${it.message}") }
                } else {
                    Log.d(TAG, "模型 $modelId 禁用 XNNPACK（XNNPACK EP 兼容性，回退默认 CPU EP，threads=$threads）")
                }
            }
        }

    private fun createOnnxSession(modelPath: String, modelId: String): OrtSession {
        val useNnapi = onnxPolicy(modelId).effectiveBackend == AccelerationBackend.ONNX_NNAPI
        if (!useNnapi) {
            // InSwapper (529 MB) 为按需单次交互模型，不在 codeCacheDir 落盘第二份 529 MB 优化图，
            // 直接在内存执行 BASIC_OPT 避免首次换脸因写盘和全图优化导致长时间卡顿或超时。
            if (modelId == "model:inswapper") {
                return createOnnxSessionOptions(
                    modelId = modelId,
                    optLevel = OrtSession.SessionOptions.OptLevel.BASIC_OPT,
                    optimizedOutPath = null,
                ).use { opts ->
                    ortEnv.createSession(modelPath, opts)
                }
            }
            return com.renyxin.localalbum.core.concurrent.OnnxOptimizationCache.createCachedSession(
                context = context,
                env = ortEnv,
                cacheKey = "mm_${modelId}_cpu",
                sourcePath = modelPath,
            ) { optLevel, outPath ->
                createOnnxSessionOptions(modelId, optLevel, outPath)
            }
        }
        return try {
            createOnnxSessionOptions(modelId).use { opts ->
                ortEnv.createSession(modelPath, opts)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "ONNX NNAPI 初始化失败，熔断并回退 CPU: $modelId", error)
            AccelerationPolicyRegistry.disableOnnxNnapi(context, modelId)
            com.renyxin.localalbum.core.concurrent.OnnxOptimizationCache.createCachedSession(
                context = context,
                env = ortEnv,
                cacheKey = "mm_${modelId}_cpu",
                sourcePath = modelPath,
            ) { optLevel, outPath ->
                createOnnxSessionOptions(modelId, optLevel, outPath)
            }
        }
    }

    /** 追踪绑定到每个 TFLite Interpreter 的 NnApiDelegate，关闭 Interpreter 时同步释放原生句柄。 */
    private val interpreterDelegates = java.util.concurrent.ConcurrentHashMap<Interpreter, NnApiDelegate>()

    private fun closeInterpreter(interpreter: Interpreter) {
        runCatching { interpreter.close() }
        interpreterDelegates.remove(interpreter)?.let { delegate ->
            runCatching { delegate.close() }
        }
    }

    /**
     * 创建配置好的 TFLite Interpreter.Options：单线程（配合文件级并行）+ XNNPACK。
     */
    private fun createTfliteOptionsWithDelegate(modelId: String): Pair<Interpreter.Options, NnApiDelegate?> {
        var createdDelegate: NnApiDelegate? = null
        val options = Interpreter.Options().apply {
            val policy = tflitePolicy(modelId)
            setNumThreads(1)
            if (policy.effectiveBackend == AccelerationBackend.TFLITE_NNAPI) {
                val cacheDir = File(context.codeCacheDir, "nnapi").apply { mkdirs() }
                val delegate = NnApiDelegate(
                    NnApiDelegate.Options()
                        .setExecutionPreference(NnApiDelegate.Options.EXECUTION_PREFERENCE_SUSTAINED_SPEED)
                        .setAllowFp16(true)
                        .setCacheDir(cacheDir.absolutePath)
                        .setModelToken(modelId.replace(Regex("[^A-Za-z0-9_.-]"), "_")),
                )
                createdDelegate = delegate
                addDelegate(delegate)
                Log.i(TAG, "TFLite NNAPI 候选后端已启用: $modelId")
            } else {
                setUseXNNPACK(true)
            }
        }
        return options to createdDelegate
    }

    private fun createTfliteInterpreter(buffer: MappedByteBuffer, modelId: String): Interpreter {
        // Keep the native prerequisite outside the backend fallback. A shim failure is not an NNAPI
        // failure and must never be followed by an unguarded Interpreter construction.
        NativeAiRuntime.ensureNativePrerequisite()
        val (primaryOptions, primaryDelegate) = createTfliteOptionsWithDelegate(modelId)
        return try {
            Interpreter(buffer, primaryOptions).also { interp ->
                if (primaryDelegate != null) interpreterDelegates[interp] = primaryDelegate
            }
        } catch (error: Throwable) {
            primaryDelegate?.let { runCatching { it.close() } }
            if (tflitePolicy(modelId).effectiveBackend != AccelerationBackend.TFLITE_NNAPI) throw error
            Log.w(TAG, "TFLite NNAPI 初始化失败，熔断并回退 XNNPACK: $modelId", error)
            AccelerationPolicyRegistry.disableTfliteNnapi(context, modelId)
            val (fallbackOptions, fallbackDelegate) = createTfliteOptionsWithDelegate(modelId)
            try {
                Interpreter(buffer, fallbackOptions).also { interp ->
                    if (fallbackDelegate != null) interpreterDelegates[interp] = fallbackDelegate
                }
            } catch (fallbackError: Throwable) {
                fallbackDelegate?.let { runCatching { it.close() } }
                throw fallbackError
            }
        }
    }

    // ---- 已加载模型的总内存估算（原子计数 + 生命周期锁防止 load/evict 竞态） ----

    private val lifecycleLock = Any()
    private val totalMemoryBytes = java.util.concurrent.atomic.AtomicLong(0L)

    // ---- 内置模型复制标记 (SharedPreferences key) ----

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val bundledCopiedKey = KEY_BUNDLED_MODELS_COPIED

    // ===================== 注册 =====================

    override fun registerModel(descriptor: ModelManager.ModelDescriptor) {
        descriptors[descriptor.modelId] = descriptor
        val state = ModelManager.ModelState(
            modelId = descriptor.modelId,
            status = ModelManager.ModelStatus.NOT_DOWNLOADED,
        )
        stateFlows[descriptor.modelId] = MutableStateFlow(state)
        emitAllStates()
        Log.d(TAG, "模型已注册: ${descriptor.modelId} (${descriptor.runtime})")
    }

    // ===================== 生命周期 =====================

    /**
     * 确保模型处于可推理状态（NOT_DOWNLOADED → DOWNLOADING → DOWNLOADED → LOADING → LOADED）。
     *
     * 状态机转换：
     * 1. 未注册 → 直接返回 failure（IllegalStateException），不产生状态变更；
     * 2. 已 LOADED（对应运行时的实例池仍持有实例）→ 幂等返回 success(modelFile)；
     * 3. asset 旁路：先尝试把 [ModelManager.ModelDescriptor.assetFileName] 命名的随包资产
     *    重命名为 `modelId` 规范文件名，命中即视为已就绪，跳过下载；
     * 4. NOT_DOWNLOADED / ERROR → 经注入的 [downloadManager] 下载（带 SHA-256 校验与进度
     *    回写），失败则置 ERROR 并返回 failure；
     * 5. 加载（mmap 模型文件 → 创建 TFLite Interpreter / ONNX session 并初始化对应实例池），
     *    成功置 LOADED，异常置 ERROR 并返回 failure。
     *
     * 并发语义：整段持实例级 [mutex]（同一 [ModelManagerImpl] 内同一时刻仅一个模型在
     * 准备），文件级下载互斥进一步由 [ModelDownloadManagerV2.ensureModel] 内的 per-file
     * Mutex 保证；推理不持此锁（见按 modelId 的 inferenceLocks）。
     *
     * @param modelId 已注册的模型 ID
     * @return success(模型文件) 或 failure（未注册/下载失败/文件缺失/加载异常）
     */
    override suspend fun ensureModelReady(modelId: String): Result<File> {
        val descriptor = descriptors[modelId]
            ?: return Result.failure(IllegalStateException("模型未注册: $modelId"))

        return mutex.withLock {
            val current = stateFlows[modelId]?.value ?: return@withLock Result.failure(
                IllegalStateException("模型状态不存在: $modelId")
            )

            // 已加载 (TFLite 或 ONNX)
            if (current.status == ModelManager.ModelStatus.LOADED) {
                if (descriptor.runtime == ModelManager.ModelRuntime.TFLITE && interpreters.containsKey(modelId))
                    return@withLock Result.success(getModelFile(modelId, descriptor))
                if (descriptor.runtime == ModelManager.ModelRuntime.ONNX && onnxSessions.containsKey(modelId))
                    return@withLock Result.success(getModelFile(modelId, descriptor))
            }

            // 尝试从 assetFileName 自动重命名资产文件到 modelId 命名格式
            resolveAssetFile(modelId, descriptor)

            // 下载 (仅当 fileUrl 非空且模型未内置时)
            if (current.status == ModelManager.ModelStatus.NOT_DOWNLOADED ||
                current.status == ModelManager.ModelStatus.ERROR
            ) {
                val modelFile = getModelFile(modelId, descriptor)
                // 如果内置模型已复制到本地，跳过下载
                if (!modelFile.exists() && descriptor.fileUrl.isNotBlank()) {
                    updateState(modelId, ModelManager.ModelStatus.DOWNLOADING, progress = 0f)

                    val ext = if (descriptor.runtime == ModelManager.ModelRuntime.ONNX) ".onnx" else ".tflite"
                    val result = downloadManager.ensureModel(
                        modelFileName = "$modelId$ext",
                        url = descriptor.fileUrl,
                        expectedSha256 = descriptor.expectedSha256,
                        progress = { downloaded, total ->
                            val p = if (total > 0) downloaded.toFloat() / total else 0f
                            updateState(modelId, ModelManager.ModelStatus.DOWNLOADING, progress = p)
                        },
                    )

                    if (result == null) {
                        updateState(modelId, ModelManager.ModelStatus.ERROR)
                        return@withLock Result.failure(RuntimeException("模型下载失败: $modelId"))
                    }
                }
                updateState(modelId, ModelManager.ModelStatus.DOWNLOADED, progress = 1f)
            }

            // 加载到内存
            val modelFile = getModelFile(modelId, descriptor)
            if (!modelFile.exists()) {
                updateState(modelId, ModelManager.ModelStatus.ERROR)
                return@withLock Result.failure(RuntimeException("模型文件不存在: $modelId -> ${modelFile.absolutePath}"))
            }

            updateState(modelId, ModelManager.ModelStatus.LOADING)
            val loadStartedAt = SystemClock.elapsedRealtime()
            try {
                when (descriptor.runtime) {
                    ModelManager.ModelRuntime.TFLITE -> {
                        val tfliteBuffer: MappedByteBuffer = FileInputStream(modelFile).use { fis ->
                            fis.channel.map(FileChannel.MapMode.READ_ONLY, 0, modelFile.length())
                        }
                        // 首个实例放入池（单线程 + XNNPACK，配合文件级并行）
                        val interpreter = createTfliteInterpreter(tfliteBuffer, modelId)
                        val freePool = ConcurrentLinkedDeque<Interpreter>().apply { add(interpreter) }
                        val semaphore = Semaphore(tflitePoolSize(modelId))
                        synchronized(lifecycleLock) {
                            // 缓存共享只读 buffer，供 Interpreter 池创建多实例
                            tfliteBuffers[modelId] = tfliteBuffer
                            tfliteFreePools[modelId] = freePool
                            tfliteSemaphores[modelId] = semaphore
                            interpreters[modelId] = interpreter
                            totalMemoryBytes.addAndGet(descriptor.memoryFootprintBytes)
                        }
                    }
                    ModelManager.ModelRuntime.ONNX -> {
                        // intra/inter op = 1 + XNNPACK，配合文件级并行避免 oversubscription
                        val session = createOnnxSession(modelFile.absolutePath, modelId)
                        val freePool = ConcurrentLinkedDeque<OrtSession>().apply { add(session) }
                        val semaphore = Semaphore(onnxPoolSize(modelId))
                        synchronized(lifecycleLock) {
                            onnxSessions[modelId] = session
                            // 初始化 session 池：缓存路径 + 首个实例入池 + 信号量
                            onnxModelPaths[modelId] = modelFile.absolutePath
                            onnxFreePools[modelId] = freePool
                            onnxSemaphores[modelId] = semaphore
                            totalMemoryBytes.addAndGet(descriptor.memoryFootprintBytes)
                        }
                    }
                }

                updateState(modelId, ModelManager.ModelStatus.LOADED, loadedInMemory = true)
                val loadElapsedMs = SystemClock.elapsedRealtime() - loadStartedAt
                InferenceMetrics.record(
                    operation = "model:$modelId:load",
                    backend = if (descriptor.runtime == ModelManager.ModelRuntime.TFLITE) {
                        tfliteMetricsBackend(modelId)
                    } else {
                        onnxMetricsBackend(modelId)
                    },
                    elapsedMs = loadElapsedMs,
                    success = true,
                )
                Log.i(
                    TAG,
                    "模型加载成功: $modelId (${descriptor.runtime}, ${modelFile.length() / 1024}KB, ${loadElapsedMs}ms)",
                )
                Result.success(modelFile)
            } catch (e: Exception) {
                InferenceMetrics.record(
                    operation = "model:$modelId:load",
                    backend = InferenceMetrics.Backend.CPU_DEFAULT,
                    elapsedMs = SystemClock.elapsedRealtime() - loadStartedAt,
                    success = false,
                )
                Log.e(TAG, "模型加载失败: $modelId", e)
                updateState(modelId, ModelManager.ModelStatus.ERROR)
                Result.failure(e)
            }
        }
    }

    // ===================== Interpreter / Session 访问 =====================

    @Deprecated("Interpreter 非线程安全，并发推理请使用 withInterpreter", level = DeprecationLevel.WARNING)
    override fun getInterpreter(modelId: String): Interpreter? {
        return interpreters[modelId]
    }

    @Deprecated("单 session 并发 run 受线程池串行化，并发推理请使用 withOnnxSession", level = DeprecationLevel.WARNING)
    override fun getOnnxSession(modelId: String): OrtSession? {
        return onnxSessions[modelId]
    }

    override suspend fun <T> withOnnxSession(modelId: String, block: (OrtSession) -> T): T {
        val semaphore = onnxSemaphores[modelId]
        val path = onnxModelPaths[modelId]
        if (semaphore == null || path == null) {
            // 模型未通过池加载，回退到单实例 + 锁
            val single = onnxSessions[modelId]
                ?: throw IllegalStateException("ONNX 模型未加载: $modelId")
            return inferenceLockFor(modelId).withLock { block(single) }
        }

        return semaphore.withPermit {
            // 池引用在取得 permit 后重读：permit 等待期间的 evictModel 会移除 map 条目并
            // close 池内 session，沿用旧引用会向已脱离的 deque 取出/归还实例（审计 F-P1-3）。
            val freePool = onnxFreePools[modelId]
                ?: throw IllegalStateException("ONNX 模型已在推理等待期间被卸载: $modelId")
            // 优先取空闲 session；无则创建新 session（独立 intra-op 线程池）
            val session = freePool.poll() ?: onnxPoolMutex.withLock {
                freePool.poll() ?: createOnnxSession(path, modelId)
            }
            var reusableSession = session
            try {
                InferenceMetrics.measure(
                    operation = "model:$modelId:onnx",
                    backend = onnxMetricsBackend(modelId),
                ) {
                    block(session)
                }
            } catch (error: Throwable) {
                if (error is CancellationException ||
                    onnxPolicy(modelId).effectiveBackend != AccelerationBackend.ONNX_NNAPI
                ) {
                    throw error
                }

                // CPU_DISABLED 的 NNAPI smoke test 遇到图覆盖或驱动错误时，立即熔断
                // 并在当前请求内创建 CPU session 重试，避免单个候选模型中断整批扫描。
                Log.w(TAG, "ONNX NNAPI 推理失败，熔断并以 CPU 重试: $modelId", error)
                runCatching { session.close() }
                AccelerationPolicyRegistry.disableOnnxNnapi(context, modelId)
                reusableSession = createOnnxSession(path, modelId)
                onnxSessions[modelId] = reusableSession
                InferenceMetrics.measure(
                    operation = "model:$modelId:onnx:fallback",
                    backend = InferenceMetrics.Backend.CPU_DEFAULT,
                ) {
                    block(reusableSession)
                }
            } finally {
                // 归还前重读：池已被驱逐移除时直接关闭实例，避免悬挂在脱离 map 的 deque 上泄漏。
                val returnPool = onnxFreePools[modelId]
                if (returnPool != null) returnPool.add(reusableSession) else runCatching { reusableSession.close() }
            }
        }
    }

    override suspend fun <T> withInterpreter(modelId: String, block: (Interpreter) -> T): T {
        val semaphore = tfliteSemaphores[modelId]
        val buffer = tfliteBuffers[modelId]
        if (semaphore == null || buffer == null) {
            // 模型未通过池加载（可能是 ONNX 或未就绪），回退到单实例 + 锁
            val single = interpreters[modelId]
                ?: throw IllegalStateException("TFLite 模型未加载: $modelId")
            return inferenceLockFor(modelId).withLock { block(single) }
        }

        return semaphore.withPermit {
            // 池引用在取得 permit 后重读，理由同 withOnnxSession（审计 F-P1-3）。
            val freePool = tfliteFreePools[modelId]
                ?: throw IllegalStateException("TFLite 模型已在推理等待期间被卸载: $modelId")
            // 优先取空闲实例；无则从共享 buffer 创建新实例（池未满时）
            val interpreter = freePool.poll() ?: tflitePoolMutex.withLock {
                freePool.poll() ?: createTfliteInterpreter(buffer, modelId)
            }
            var reusableInterpreter = interpreter
            try {
                InferenceMetrics.measure(
                    operation = "model:$modelId:tflite",
                    backend = tfliteMetricsBackend(modelId),
                ) {
                    block(interpreter)
                }
            } catch (error: Throwable) {
                if (error is CancellationException ||
                    tflitePolicy(modelId).effectiveBackend != AccelerationBackend.TFLITE_NNAPI
                ) {
                    throw error
                }

                // NNAPI 的运行时失败不能让 Provider 降级成启发式结果：熔断该模型后在
                // 同一请求内用 XNNPACK 重试，并将替换后的 CPU Interpreter 放回对象池。
                Log.w(TAG, "TFLite NNAPI 推理失败，熔断并以 XNNPACK 重试: $modelId", error)
                closeInterpreter(interpreter)
                AccelerationPolicyRegistry.disableTfliteNnapi(context, modelId)
                reusableInterpreter = createTfliteInterpreter(buffer, modelId)
                InferenceMetrics.measure(
                    operation = "model:$modelId:tflite:fallback",
                    backend = InferenceMetrics.Backend.CPU_XNNPACK,
                ) {
                    block(reusableInterpreter)
                }
            } finally {
                // 归还前重读：池已被驱逐移除时直接关闭实例（含绑定的 NnApiDelegate），避免泄漏。
                val returnPool = tfliteFreePools[modelId]
                if (returnPool != null) returnPool.add(reusableInterpreter) else closeInterpreter(reusableInterpreter)
            }
        }
    }

    // ===================== 推理 =====================

    override suspend fun runInference(
        modelId: String,
        inputs: Map<String, Any>,
        outputNames: List<String>,
    ): Map<String, Any> {
        val descriptor = descriptors[modelId]
            ?: throw IllegalStateException("模型未注册: $modelId")

        // 修复：使用按 modelId 的推理锁替代全局 mutex，允许不同模型并发推理，
        // 同时保证同一模型的推理串行（Interpreter/Session 非线程安全）。
        return inferenceLockFor(modelId).withLock {
            when (descriptor.runtime) {
                ModelManager.ModelRuntime.TFLITE -> {
                    val interpreter = interpreters[modelId]
                        ?: throw IllegalStateException("TFLite 模型未加载: $modelId")

                    val inputArray = descriptor.inputShape.mapIndexed { i, _ ->
                        val key = "input_$i"
                        inputs[key] ?: inputs.values.firstOrNull()
                            ?: throw IllegalArgumentException("缺少输入张量: $key")
                    }.toTypedArray()

                    // descriptor.outputShape 描述单个输出的形状；
                    // 需先按形状预分配输出容器并以输出索引为 key 放入 outputMap，
                    // 否则 runForMultipleInputsOutputs 会因空 map 抛 IllegalArgumentException。
                    val outputTotal = descriptor.outputShape.fold(1) { acc, d -> acc * d }
                    val outputContainer = Array(1) { FloatArray(outputTotal) }
                    val outputMap = mutableMapOf<Int, Any>(0 to outputContainer)
                    interpreter.runForMultipleInputsOutputs(inputArray, outputMap)

                    val result = mutableMapOf<String, Any>()
                    val name = outputNames.firstOrNull() ?: "output_0"
                    result[name] = outputContainer[0]
                    result
                }
                ModelManager.ModelRuntime.ONNX -> {
                    val session = onnxSessions[modelId]
                        ?: throw IllegalStateException("ONNX 模型未加载: $modelId")

                    val env = NativeAiRuntime.getOrtEnvironment()
                    val inputTensors = mutableMapOf<String, OnnxTensor>()
                    try {
                        // 构建输入张量
                        val inputKeys = if (inputs.size == 1 && inputs.containsKey("input")) {
                            // 单输入模型: 使用 "input" 键
                            mapOf("input" to inputs["input"]!!)
                        } else {
                            inputs
                        }

                        for ((name, data) in inputKeys) {
                            when (data) {
                                is FloatArray -> {
                                    inputTensors[name] = OnnxTensor.createTensor(
                                        env, java.nio.FloatBuffer.wrap(data), longArrayOf(1, data.size.toLong())
                                    )
                                }
                                is Array<*> -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val arr = data as Array<FloatArray>
                                    val flatSize = arr.size * arr[0].size
                                    val flat = FloatArray(flatSize)
                                    for (i in arr.indices) {
                                        arr[i].copyInto(flat, i * arr[0].size)
                                    }
                                    inputTensors[name] = OnnxTensor.createTensor(
                                        env, java.nio.FloatBuffer.wrap(flat),
                                        longArrayOf(arr.size.toLong(), arr[0].size.toLong())
                                    )
                                }
                                else -> throw IllegalArgumentException(
                                    "不支持的输入类型: ${data::class.simpleName} (模型: $modelId)"
                                )
                            }
                        }

                        session.run(inputTensors).use { result ->
                            val outputMap = mutableMapOf<String, Any>()
                            for (entry in result) {
                                outputMap[entry.key] = entry.value.value
                            }
                            outputMap
                        }
                    } finally {
                        inputTensors.values.forEach { runCatching { it.close() } }
                    }
                }
            }
        }
    }

    // ===================== 查询 =====================

    override fun getModelState(modelId: String): StateFlow<ModelManager.ModelState> {
        return stateFlows[modelId] ?: MutableStateFlow(
            ModelManager.ModelState(modelId, ModelManager.ModelStatus.ERROR)
        )
    }

    override fun getAllModelStates(): StateFlow<List<ModelManager.ModelState>> {
        return allStatesFlow.asStateFlow()
    }

    // ===================== 内存管理 =====================

    override fun evictModel(modelId: String) {
        val removedTflitePool: ConcurrentLinkedDeque<Interpreter>?
        val removedSingleInterpreter: Interpreter?
        val removedOnnxPool: ConcurrentLinkedDeque<OrtSession>?
        val removedSingleOnnx: OrtSession?
        val wasLoaded: Boolean

        synchronized(lifecycleLock) {
            // TFLite：池中包含所有未借出的 Interpreter 实例（含 interpreters 中的首个），统一由池关闭；
            // 已借出的实例在 withInterpreter 的 finally 中检测到池已移除时自行关闭，避免 UAF。
            removedSingleInterpreter = interpreters.remove(modelId)
            removedTflitePool = tfliteFreePools.remove(modelId)
            tfliteBuffers.remove(modelId)
            tfliteSemaphores.remove(modelId)

            // ONNX：同理，由池关闭空闲 session；借出中的 session 在 withOnnxSession finally 中自行关闭。
            removedSingleOnnx = onnxSessions.remove(modelId)
            removedOnnxPool = onnxFreePools.remove(modelId)
            onnxModelPaths.remove(modelId)
            onnxSemaphores.remove(modelId)

            wasLoaded = removedSingleInterpreter != null ||
                removedTflitePool != null ||
                removedSingleOnnx != null ||
                removedOnnxPool != null

            if (wasLoaded) {
                val footprint = descriptors[modelId]?.memoryFootprintBytes ?: 0L
                if (footprint > 0L) {
                    totalMemoryBytes.updateAndGet { current -> (current - footprint).coerceAtLeast(0L) }
                }
            }
        }

        if (removedTflitePool != null) {
            removedTflitePool.forEach { closeInterpreter(it) }
        } else if (removedSingleInterpreter != null) {
            closeInterpreter(removedSingleInterpreter)
        }

        if (removedOnnxPool != null) {
            removedOnnxPool.forEach { runCatching { it.close() } }
        } else if (removedSingleOnnx != null) {
            runCatching { removedSingleOnnx.close() }
        }

        if (wasLoaded) {
            updateState(modelId, ModelManager.ModelStatus.DOWNLOADED, loadedInMemory = false)
            Log.i(TAG, "模型已卸载: $modelId")
        }
    }

    override fun evictModelIfUnused(modelId: String): Boolean = consumerLifecycle.evictIfUnused(
        modelId = modelId,
        isLoaded = {
            interpreters.containsKey(modelId) || onnxSessions.containsKey(modelId)
        },
        evict = { evictModel(modelId) },
    )

    override fun evictUnusedModels() {
        val candidates = (interpreters.keys + onnxSessions.keys).distinct()
        val evicted = candidates.filter { evictModelIfUnused(it) }
        if (evicted.isNotEmpty()) {
            val freedBytes = evicted.sumOf { descriptors[it]?.memoryFootprintBytes ?: 0L }
            Log.i(TAG, "淘汰未使用模型: ${evicted.joinToString()}, 释放约 ${freedBytes / 1024 / 1024}MB")
        }
    }

    fun getConsumerCount(modelId: String): Int = consumerLifecycle.consumerIds(modelId).size

    override fun getTotalMemoryFootprint(): Long = totalMemoryBytes.get()

    // ===================== 消费者管理 =====================

    override fun registerConsumer(modelId: String, consumerId: String) {
        val consumerIds = consumerLifecycle.register(modelId, consumerId) { updated ->
            stateFlows[modelId]?.update { state -> state.copy(consumerIds = updated) }
        }
        Log.d(TAG, "消费者注册: $consumerId → $modelId (count=${consumerIds.size})")
    }

    override fun unregisterConsumer(modelId: String, consumerId: String) {
        val consumerIds = consumerLifecycle.unregister(modelId, consumerId) { updated ->
            stateFlows[modelId]?.update { state -> state.copy(consumerIds = updated) }
        }
        Log.d(TAG, "消费者注销: $consumerId → $modelId (count=${consumerIds.size})")
    }

    // ===================== 内置模型管理 =====================

    override fun getRegisteredModelIds(): List<String> = descriptors.keys.toList()

    /** Resolves only explicitly requested bundled model files; it never loads a native runtime. */
    override suspend fun prepareBundledModels(modelIds: Collection<String>): Int =
        withContext(Dispatchers.IO) {
            var prepared = 0
            for (modelId in modelIds.distinct()) {
                val descriptor = descriptors[modelId] ?: continue
                if (descriptor.assetFileName.isNullOrEmpty()) continue
                val current = stateFlows[modelId]?.value?.status
                if (current == ModelManager.ModelStatus.LOADED) continue

                try {
                    resolveAssetFile(modelId, descriptor)
                    val modelFile = getModelFile(modelId, descriptor)
                    if (modelFile.exists() && modelFile.length() > 0) {
                        updateState(modelId, ModelManager.ModelStatus.DOWNLOADED, progress = 1f)
                        prepared++
                        Log.i(TAG, "内置模型已就绪: $modelId (${modelFile.name})")
                    } else {
                        Log.w(TAG, "内置模型文件未就位: $modelId (asset=${descriptor.assetFileName})")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "准备内置模型失败: $modelId", e)
                }
            }
            Log.i(TAG, "目标内置模型准备完成: $prepared/${modelIds.distinct().size}")
            prepared
        }

    override suspend fun copyBundledModels(): Int = withContext(Dispatchers.IO) {
        if (prefs.getBoolean(bundledCopiedKey, false)) {
            Log.d(TAG, "内置模型已复制过，跳过")
            return@withContext 0
        }

        val modelDir = downloadManager.getModelDir()
        var copied = 0

        try {
            val assetModelDir = "models"
            val assetsList = context.assets.list(assetModelDir)
            if (assetsList.isNullOrEmpty()) {
                Log.d(TAG, "assets/models/ 为空，无内置模型可复制")
                return@withContext 0
            }

            for (name in assetsList) {
                val assetPath = "$assetModelDir/$name"
                val destFile = File(modelDir, name)

                try {
                    // 检查是否为子目录 (assets 不支持 list 递归，需判断)
                    val subList = context.assets.list(assetPath)
                    if (subList != null && subList.isNotEmpty()) {
                        // 子目录: 递归复制
                        copied += copyAssetDir(assetPath, File(modelDir, name))
                        continue
                    }

                    // 单个文件
                    if (destFile.exists() && destFile.length() > 0) {
                        Log.d(TAG, "模型已存在，跳过: $name")
                        copied++
                        continue
                    }

                    copyAssetFile(assetPath, destFile)
                    Log.i(TAG, "内置模型复制成功: $name (${destFile.length() / 1024}KB)")

                    // 处理 zip 文件解压
                    if (name.endsWith(".zip")) {
                        copied += extractZip(destFile, modelDir)
                    } else {
                        copied++
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "内置模型处理失败: $name", e)
                    destFile.delete()
                }
            }

            prefs.edit().putBoolean(bundledCopiedKey, true).apply()
            Log.i(TAG, "内置模型复制完成: $copied 个文件")
        } catch (e: Exception) {
            Log.w(TAG, "读取 assets/models/ 失败", e)
        }

        copied
    }

    /** 递归复制 assets 子目录 */
    private fun copyAssetDir(assetDir: String, destDir: File): Int {
        var count = 0
        if (!destDir.exists()) destDir.mkdirs()

        val entries = context.assets.list(assetDir) ?: return 0
        for (entry in entries) {
            val assetPath = "$assetDir/$entry"
            val destFile = File(destDir, entry)

            val subList = context.assets.list(assetPath)
            if (subList != null && subList.isNotEmpty()) {
                count += copyAssetDir(assetPath, destFile)
            } else {
                if (!destFile.exists() || destFile.length() == 0L) {
                    copyAssetFile(assetPath, destFile)
                    Log.d(TAG, "复制: $assetPath → ${destFile.absolutePath}")
                }
                count++
            }
        }
        return count
    }

    /** 单个 assets 文件复制 */
    private fun copyAssetFile(assetPath: String, destFile: File) {
        context.assets.open(assetPath).use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
    }

    /** 解压 zip 文件到目标目录 */
    private fun extractZip(zipFile: File, destDir: File): Int {
        var count = 0
        val buffer = ByteArray(8192)
        try {
            ZipInputStream(zipFile.inputStream()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val entryFile = File(destDir, entry.name)
                    if (entry.isDirectory) {
                        entryFile.mkdirs()
                    } else {
                        entryFile.parentFile?.mkdirs()
                        entryFile.outputStream().use { output ->
                            var len: Int
                            while (zis.read(buffer).also { len = it } > 0) {
                                output.write(buffer, 0, len)
                            }
                        }
                        count++
                        Log.i(TAG, "解压: ${entry.name} (${entryFile.length() / 1024}KB)")
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            Log.i(TAG, "zip 解压完成: ${zipFile.name} → $count 个文件")
        } catch (e: Exception) {
            Log.e(TAG, "zip 解压失败: ${zipFile.name}", e)
        }
        return count
    }

    // ===================== 内部 =====================

    /**
     * 将内置资产模型解析为其 modelId 对应的本地文件。
     *
     * 采用「直接从 assets 复制」而非「重命名 modelDir 中已复制文件」的方式，原因：
     * 1. 不依赖 [copyBundledModels] 的后台延迟复制，消除首秒竞态；
     * 2. 复制而非移动，避免多 Provider 共享同一资产文件（如 w600k_r50.onnx）时冲突；
     * 3. 对 buffalo_l.zip 内的成员按需解压单个 entry，无需预先解压整个 zip。
     */
    private fun resolveAssetFile(modelId: String, descriptor: ModelManager.ModelDescriptor) {
        val targetFile = getModelFile(modelId, descriptor)
        if (targetFile.exists() && targetFile.length() > 0) return

        targetFile.parentFile?.mkdirs()
        val assetName = descriptor.assetFileName

        // 1. 直接从 assets 复制单文件模型（inswapper/sam2/PP-OCR/Moondream2）
        if (assetName != null) {
            val assetPath = if (descriptor.assetSubDir != null) {
                "models/${descriptor.assetSubDir}/$assetName"
            } else {
                "models/$assetName"
            }
            if (copyAssetTo(assetPath, targetFile)) {
                Log.i(TAG, "从 assets 复制模型: $assetPath → ${targetFile.name}")
                return
            }

            // 2. buffalo_l.zip 内的成员（det_10g.onnx / w600k_r50.onnx 等）按需解压
            if (extractFromZipAsset("models/buffalo_l.zip", assetName, targetFile)) {
                Log.i(TAG, "从 buffalo_l.zip 解压模型: $assetName → ${targetFile.name}")
                return
            }
        }

        // 3. 兼容：copyBundledModels 已将资产复制到 modelDir（含子目录），从那里复制
        val modelDir = downloadManager.getModelDir()
        if (assetName != null) {
            val copied = if (descriptor.assetSubDir != null) {
                File(modelDir, "${descriptor.assetSubDir}/$assetName")
            } else {
                File(modelDir, assetName)
            }
            if (copied.exists() && copied.length() > 0 && copyFile(copied, targetFile)) {
                Log.i(TAG, "从 modelDir 复制资产: ${copied.name} → ${targetFile.name}")
                return
            }
        } else if (descriptor.assetSubDir != null) {
            val subDir = File(modelDir, descriptor.assetSubDir)
            subDir.listFiles()?.firstOrNull { it.isFile && it.length() > 0 }?.let { f ->
                if (copyFile(f, targetFile)) {
                    Log.i(TAG, "从 modelDir 子目录复制: ${descriptor.assetSubDir}/${f.name} → ${targetFile.name}")
                    return
                }
            }
        }

        // 4. 兜底：扫描 modelDir 下以 modelId 简化名开头的文件
        val simpleId = modelId.substringAfterLast(":").replace("_", "-")
        val candidates = modelDir.listFiles { f ->
            f.isFile && f.name.contains(simpleId, ignoreCase = true)
        }
        if (candidates != null && candidates.isNotEmpty()) {
            copyFile(candidates.first(), targetFile)
            Log.i(TAG, "模糊匹配复制: ${candidates.first().name} → ${targetFile.name}")
        }
    }

    /** 从 assets 复制单个文件到目标文件，成功返回 true */
    private fun copyAssetTo(assetPath: String, targetFile: File): Boolean {
        return try {
            context.assets.open(assetPath).use { input ->
                targetFile.outputStream().use { output -> input.copyTo(output) }
            }
            targetFile.exists() && targetFile.length() > 0
        } catch (_: Exception) {
            false
        }
    }

    /** 从 assets 中的 zip 包解压指定 entry 到目标文件，成功返回 true */
    private fun extractFromZipAsset(zipAssetPath: String, entryName: String, targetFile: File): Boolean {
        return try {
            context.assets.open(zipAssetPath).use { stream ->
                ZipInputStream(stream).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name == entryName) {
                            targetFile.outputStream().use { output -> zis.copyTo(output) }
                            return targetFile.exists() && targetFile.length() > 0
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /** 复制本地文件到目标文件，成功返回 true */
    private fun copyFile(src: File, dst: File): Boolean {
        return try {
            src.inputStream().use { input ->
                dst.outputStream().use { output -> input.copyTo(output) }
            }
            dst.exists() && dst.length() > 0
        } catch (_: Exception) {
            false
        }
    }

    private fun getModelFile(modelId: String, descriptor: ModelManager.ModelDescriptor? = null): File {
        val d = descriptor ?: descriptors[modelId]
        val ext = if (d?.runtime == ModelManager.ModelRuntime.ONNX) ".onnx" else ".tflite"
        return File(downloadManager.getModelDir(), "$modelId$ext")
    }

    private fun updateState(
        modelId: String,
        status: ModelManager.ModelStatus,
        progress: Float? = null,
        loadedInMemory: Boolean? = null,
    ) {
        stateFlows[modelId]?.update { current ->
            current.copy(
                status = status,
                progress = progress ?: current.progress,
                loadedInMemory = loadedInMemory ?: current.loadedInMemory,
            )
        }
        emitAllStates()
    }

    private fun emitAllStates() {
        allStatesFlow.value = stateFlows.values.map { it.value }
    }
}
