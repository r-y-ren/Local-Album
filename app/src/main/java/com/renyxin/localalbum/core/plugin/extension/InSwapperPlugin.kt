package com.renyxin.localalbum.core.plugin.extension

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.renyxin.localalbum.LocalAlbumApplication
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import com.renyxin.localalbum.core.image.RobustImageDecode
import com.renyxin.localalbum.core.plugin.PluginContext
import com.renyxin.localalbum.core.plugin.PluginInput
import com.renyxin.localalbum.core.plugin.PluginJsonCodec
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.plugin.PluginOutput
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import com.renyxin.localalbum.core.storage.ExternalShareCache
import com.renyxin.localalbum.core.storage.MediaLocator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.geometry.Geometry
import org.opencv.imgproc.Imgproc
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * InSwapper 换脸插件 — 使用 inswapper_128.onnx 进行真实换脸（拓展功能）。
 *
 * 作为交互式拓展插件，不参与批处理管道，由用户在详情页/插件管理页主动触发。
 *
 * ## 推理流程（对齐 ComfyUI-ReActor / InsightFace 原生实现）
 *
 * 1. 从源图检测人脸 → 取最大脸的 ArcFace 嵌入（512 维），L2 归一化得 normed_embedding
 * 2. **emap 变换**：`latent = normed_embedding @ emap`（emap 从模型 initializer 提取，构建期
 *    导出为 assets/models/emap_512.bin），再 L2 归一化 —— inswapper_128.onnx 的强制要求
 * 3. 从目标图高精度检测人脸 → 取最大脸 5 关键点，用全 5 点最小二乘相似变换（FaceAlignmentMath）+ X 偏移
 *    对齐到 128×128（保存仿射矩阵 M）
 * 4. inswapper_128.onnx 输入：target=[1,3,128,128]（对齐底图）、source=[1,512]（emap latent）
 *    输出：output=[1,3,128,128]（换脸后裁剪）
 * 5. **diff-mask 贴回**：用 |fake - alignedTarget| 差异图 + 全白 mask 逆变换回原图，
 *    erode/dilate/GaussianBlur 生成软 mask，alpha 混合（InsightFace 原生 paste-back）
 *
 * ## 输入约定
 *
 * [PluginInput.MultiModalInput] 携带两张图：首张为**源人脸图**，次张为**目标图**。
 * 若仅传入单张图，则退化为"自换脸"（源=目标），仅作演示。
 *
 * @param modelManager 模型管理器（管理 inswapper_128.onnx 生命周期）
 * @param faceProviderFactory 人脸能力工厂，惰性获取当前激活的 [FaceProvider]（检测+嵌入）
 */
class InSwapperPlugin internal constructor(
    private val modelManager: ModelManager,
    private val faceProviderFactory: () -> FaceProvider?,
    private val faceModelIdsFactory: () -> List<String>,
    private val runtimeInitializer: () -> Unit,
    private val externalShareCacheProvider: () -> ExternalShareCache? = { null },
) : OnDemandGenerativePlugin {

    constructor(
        modelManager: ModelManager,
        faceProviderFactory: () -> FaceProvider? = { null },
        faceModelIdsFactory: () -> List<String> = { emptyList() },
        externalShareCacheProvider: () -> ExternalShareCache? = { null },
    ) : this(
        modelManager = modelManager,
        faceProviderFactory = faceProviderFactory,
        faceModelIdsFactory = faceModelIdsFactory,
        runtimeInitializer = NativeAiRuntime::ensureFaceSwapRuntime,
        externalShareCacheProvider = externalShareCacheProvider,
    )

    companion object {
        private const val TAG = "InSwapper"
        private const val CONSUMER_ID_PREFIX = "InSwapper:execute"
        const val MODEL_ID = "model:inswapper"
        internal const val INPUT_SIZE = 128
        internal const val SOURCE_EMBED_DIM = 512
        /** emap 矩阵维度（inswapper_128 最后一个 initializer 为 512×512） */
        internal const val EMAP_DIM = 512
        /** assets 中 emap 二进制文件路径（构建期由 scripts/extract_emap.py 导出） */
        private const val EMAP_ASSET_PATH = "models/emap_512.bin"
        /** 目标底图解码上限：12MP~16MP 保持 1:1 原始分辨率，同时避免 50MP+ 原图触发原生内存 OOM */
        private const val MAX_TARGET_DIM = 4096

        private val consumerSeq = AtomicLong(0L)

        /**
         * 将嵌入向量规整为指定维度（截断或补零），并 L2 归一化。
         */
        internal fun normalizeTo(vec: FloatArray, dim: Int): FloatArray {
            require(dim > 0) { "Target embedding dimension must be positive: $dim" }
            val out = FloatArray(dim)
            val n = minOf(vec.size, dim)
            var sum = 0.0
            for (i in 0 until n) {
                val v = vec[i]
                require(v.isFinite()) { "Source embedding contains non-finite value at $i: $v" }
                out[i] = v
                val d = v.toDouble()
                sum += d * d
            }
            val norm = sqrt(sum)
            require(norm.isFinite() && norm > 1e-6) {
                "Source embedding norm is invalid: $norm"
            }
            for (i in 0 until dim) {
                out[i] = (out[i].toDouble() / norm).toFloat()
            }
            return out
        }

        /**
         * emap 变换：`latent = normedEmbed(1×dim) @ emap(dim×dim)`，再 L2 归一化。
         */
        internal fun applyEmapMatrix(
            normedEmbed: FloatArray,
            emapMatrix: FloatArray,
            dim: Int = EMAP_DIM,
        ): FloatArray {
            require(dim > 0 && normedEmbed.size == dim && emapMatrix.size == dim * dim) {
                "Invalid emap dimensions: embed=${normedEmbed.size}, emap=${emapMatrix.size}, dim=$dim"
            }
            for (i in 0 until dim) {
                require(normedEmbed[i].isFinite()) {
                    "Normalized embedding contains non-finite value at $i: ${normedEmbed[i]}"
                }
            }
            val rawLatent = DoubleArray(dim)
            var sumSq = 0.0
            for (j in 0 until dim) {
                var s = 0.0
                // emap 行主序: emap[i*dim + j] 表示第 i 行第 j 列
                // latent[j] = sum_i embed[i] * emap[i][j]
                var i = 0
                while (i < dim) {
                    val mVal = emapMatrix[i * dim + j].toDouble()
                    if (!mVal.isFinite()) {
                        throw IllegalStateException("InSwapper emap contains non-finite value at ($i,$j)")
                    }
                    s += normedEmbed[i].toDouble() * mVal
                    i++
                }
                if (!s.isFinite()) {
                    throw IllegalStateException("InSwapper source latent overflowed at $j")
                }
                rawLatent[j] = s
                sumSq += s * s
            }
            val norm = sqrt(sumSq)
            if (!norm.isFinite() || norm <= 1e-6) {
                throw IllegalStateException("InSwapper source latent norm invalid: $norm")
            }
            return FloatArray(dim) { j -> (rawLatent[j] / norm).toFloat() }
        }

        /**
         * 解析 inswapper_128 ONNX 输出（期望 [1, 3, 128, 128]），严格校验形状、行宽与有限性。
         */
        internal fun parseSwapOutputFrame(
            outputValue: Any?,
            inputSize: Int = INPUT_SIZE,
        ): Array<FloatArray> {
            val batch = outputValue as? Array<*>
                ?: throw IllegalStateException("InSwapper 输出非数组类型: ${outputValue?.javaClass?.name}")
            if (batch.isEmpty()) {
                throw IllegalStateException("InSwapper 输出 batch 为空")
            }
            val channels = batch[0] as? Array<*>
                ?: throw IllegalStateException("InSwapper 输出缺少通道维度")
            if (channels.size < 3) {
                throw IllegalStateException("InSwapper 输出通道数不足: ${channels.size}")
            }
            return Array(3) { c ->
                val rows = channels[c] as? Array<*>
                    ?: throw IllegalStateException("InSwapper 通道 $c 非二维数组")
                if (rows.size != inputSize) {
                    throw IllegalStateException("InSwapper 通道 $c 高度异常: ${rows.size} != $inputSize")
                }
                val plane = FloatArray(inputSize * inputSize)
                for (y in 0 until inputSize) {
                    val row = rows[y] as? FloatArray
                        ?: throw IllegalStateException("InSwapper 通道 $c 第 $y 行非 FloatArray")
                    if (row.size != inputSize) {
                        throw IllegalStateException("InSwapper 通道 $c 第 $y 行宽度异常: ${row.size} != $inputSize")
                    }
                    val rowOffset = y * inputSize
                    for (x in 0 until inputSize) {
                        val v = row[x]
                        if (!v.isFinite()) {
                            throw IllegalStateException("InSwapper 输出包含非有限像素值: c=$c, y=$y, x=$x, v=$v")
                        }
                        plane[rowOffset + x] = v
                    }
                }
                plane
            }
        }
    }

    private lateinit var manifest: PluginManifest
    @Volatile private var descriptorReady = false
    private val _runtimeState = MutableStateFlow(OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD)
    override val runtimeState: StateFlow<OnDemandRuntimeState> = _runtimeState.asStateFlow()

    /** emap is resident only while an admitted interactive execution owns the heavy lane. */
    @Volatile private var emap: FloatArray? = null
    /** Descriptor initialization stores only the application context; no asset is copied here. */
    @Volatile private var appContext: Context? = null

    override fun getId() = "plugin.inswapper"

    override fun getManifest(): PluginManifest {
        if (!::manifest.isInitialized) {
            val json = """
            {
                "pluginId": "plugin.inswapper",
                "name": "InSwapper 换脸",
                "version": "1.1.0",
                "author": "LocalAlbum",
                "taskType": "GENERATIVE",
                "modelFormat": "ONNX",
                "modelFilePath": "models/inswapper_128.onnx",
                "entryClass": "com.renyxin.localalbum.core.plugin.extension.InSwapperPlugin",
                "inputTensors": [
                    {"name": "target", "dataType": "FLOAT32", "shape": [1, 3, 128, 128]},
                    {"name": "source", "dataType": "FLOAT32", "shape": [1, 512]}
                ],
                "outputTensors": [
                    {"name": "output", "dataType": "FLOAT32", "shape": [1, 3, 128, 128]}
                ],
                "preprocessing": {
                    "resizeWidth": 128, "resizeHeight": 128,
                    "normalizeMean": [0.0, 0.0, 0.0],
                    "normalizeStd": [255.0, 255.0, 255.0]
                },
                "pipelineStage": "generative",
                "description": "InSwapper 真实换脸插件: 检测人脸 → ArcFace 嵌入 → inswapper 推理 → 贴回原图"
            }
            """.trimIndent()
            manifest = PluginJsonCodec.manifestFromJson(json)
        }
        return manifest
    }

    override fun getInputSchema() = listOf(
        com.renyxin.localalbum.core.plugin.FeatureSchema.FieldSpec(
            "target", com.renyxin.localalbum.core.plugin.FeatureSchema.DataType.FLOAT_ARRAY,
            listOf(1, 3, INPUT_SIZE, INPUT_SIZE),
        ),
    )

    override fun getOutputSchema() = com.renyxin.localalbum.core.plugin.FeatureSchema(
        pluginId = getId(), featureType = "generated_image", fields = listOf(),
    )

    override suspend fun initialize(context: Context, pluginContext: PluginContext) {
        appContext = context.applicationContext
        modelManager.registerModel(
            ModelManager.ModelDescriptor(
                modelId = MODEL_ID,
                displayName = "InSwapper 128",
                format = PluginManifest.ModelFormat.ONNX,
                fileUrl = "",
                inputShape = listOf(1, 3, INPUT_SIZE, INPUT_SIZE),
                outputShape = intArrayOf(1, 3, INPUT_SIZE, INPUT_SIZE),
                fileSizeBytes = 554_300_000,
                memoryFootprintBytes = 20_000_000,
                runtime = ModelManager.ModelRuntime.ONNX,
                assetFileName = "inswapper_128.onnx",
            )
        )
        descriptorReady = true
        _runtimeState.value = OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD
        Log.i(TAG, "InSwapper descriptor registered; native runtime remains unloaded")
    }

    /**
     * 从 assets 加载 emap 矩阵（float32 行主序，[EMAP_DIM]×[EMAP_DIM]，小端序）。
     * 文件由构建期脚本 scripts/extract_emap.py 从 inswapper_128.onnx 的最后一个 initializer 导出。
     */
    private fun loadEmap(): FloatArray? {
        return try {
            val ctx = appContext ?: return null
            val expected = EMAP_DIM * EMAP_DIM
            ctx.assets.open(EMAP_ASSET_PATH).use { input ->
                val bytes = ByteArray(expected * 4)
                var read = 0
                while (read < bytes.size) {
                    val n = input.read(bytes, read, bytes.size - read)
                    if (n < 0) break
                    read += n
                }
                if (read != bytes.size || input.read() != -1) {
                    Log.w(TAG, "emap 文件大小不符: 期望 ${bytes.size}，实际 $read")
                    return null
                }
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val arr = FloatArray(expected)
                buf.get(arr)
                if (arr.any { !it.isFinite() }) {
                    Log.w(TAG, "emap 文件包含非有限数值")
                    return null
                }
                arr
            }
        } catch (e: Exception) {
            Log.w(TAG, "加载 emap 失败: ${e.message}")
            null
        }
    }

    /**
     * emap 变换：`latent = normedEmbed(1×512) @ emap(512×512)`，再 L2 归一化。
     * 这是 inswapper_128.onnx 对 source 输入的强制要求（参照 ReActor inswap.py:INSwapper.get）。
     */
    private fun applyEmap(normedEmbed: FloatArray): FloatArray {
        val m = checkNotNull(emap) { "InSwapper emap matrix is not loaded" }
        return applyEmapMatrix(normedEmbed, m, EMAP_DIM)
    }

    override fun isReady() = descriptorReady

    override suspend fun execute(input: PluginInput): PluginOutput.ImageOutput = withContext(Dispatchers.IO) {
        if (!descriptorReady) {
            throw FaceSwapExecutionPolicy.descriptorFailure()
        }
        _runtimeState.value = if (EnhancementResourceGate.isCoreRequested) {
            OnDemandRuntimeState.WAITING_FOR_CORE
        } else {
            OnDemandRuntimeState.LOADING
        }
        try {
            EnhancementResourceGate.withInteractiveAi(
                onWaitingForCore = {
                    _runtimeState.value = OnDemandRuntimeState.WAITING_FOR_CORE
                },
            ) {
                executeAdmitted(input)
            }
        } finally {
            // Cancellation and pre-session compatibility failures can happen before executeAdmitted()
            // installs its model cleanup boundary. Never leave a usable descriptor in a transient or
            // sticky ERROR state; capability compatibility is derived independently by the UI.
            if (
                _runtimeState.value == OnDemandRuntimeState.WAITING_FOR_CORE ||
                _runtimeState.value == OnDemandRuntimeState.LOADING ||
                (_runtimeState.value == OnDemandRuntimeState.ERROR && descriptorReady)
            ) {
                _runtimeState.value = FaceSwapExecutionPolicy.idleState(descriptorReady)
            }
        }
    }

    private suspend fun executeAdmitted(input: PluginInput): PluginOutput.ImageOutput {
        _runtimeState.value = OnDemandRuntimeState.LOADING
        val faceProvider = faceProviderFactory()
        val compatibilityFailure = FaceSwapExecutionPolicy.compatibilityFailure(
            providerDisplayName = faceProvider?.displayName,
            embeddingDim = faceProvider?.embeddingDim,
            supportsFivePointLandmarks = faceProvider?.supportsFivePointLandmarks == true,
        )
        if (compatibilityFailure != null) throw compatibilityFailure
        checkNotNull(faceProvider)

        val faceModelIds = faceModelIdsFactory()
        val modelIds = (faceModelIds + MODEL_ID).distinct()
        val consumerId = "$CONSUMER_ID_PREFIX:session:${consumerSeq.incrementAndGet()}"
        val registered = mutableListOf<String>()
        return try {
            // The interactive lane is already owned here. Native load order is strict and neither
            // this method nor descriptor initialization is reachable from automatic Lite stages.
            runtimeInitializer()
            modelManager.prepareBundledModels(modelIds)
            for (modelId in modelIds) {
                modelManager.registerConsumer(modelId, consumerId)
                registered += modelId
            }
            for (modelId in modelIds) {
                modelManager.ensureModelReady(modelId).getOrThrow()
            }
            emap = checkNotNull(loadEmap()) {
                "Required InSwapper emap asset is missing: $EMAP_ASSET_PATH"
            }
            _runtimeState.value = OnDemandRuntimeState.READY
            executeLoaded(input, faceProvider)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Log.e(TAG, "换脸交互资源加载或执行失败", error)
            _runtimeState.value = OnDemandRuntimeState.ERROR
            throw FaceSwapExecutionPolicy.operationalFailure(error)
        } finally {
            withContext(NonCancellable) {
                emap = null
                registered.asReversed().forEach { modelId ->
                    modelManager.unregisterConsumer(modelId, consumerId)
                }
                modelIds.asReversed().forEach(modelManager::evictModelIfUnused)
                if (faceModelIds.isEmpty()) {
                    runCatching { faceProvider.release() }
                }
            }
            // Native/model failures are retryable after the failed session has been fully cleaned.
            _runtimeState.value = FaceSwapExecutionPolicy.idleState(descriptorReady)
        }
    }

    private suspend fun executeLoaded(
        input: PluginInput,
        faceProvider: FaceProvider,
    ): PluginOutput.ImageOutput {
        Log.i(TAG, "换脸 execute 开始, input=${input::class.simpleName}")
        val images = when (input) {
            is PluginInput.MultiModalInput -> input.inputs.filterIsInstance<PluginInput.ImageInput>()
            is PluginInput.ImageInput -> listOf(input)
            else -> emptyList()
        }
        if (images.isEmpty()) {
            Log.w(TAG, "换脸失败: 无图像输入")
            return PluginOutput.ImageOutput(null, sourcePath = "")
        }

        val sourceInput = images.first()
        val targetInput = images.getOrElse(1) { sourceInput }
        val targetPath = targetInput.filePath
        val targetBitmapWasSupplied = targetInput.bitmap != null
        var targetBmp: Bitmap? = targetInput.bitmap
        if (targetBmp != null && (targetBmp.width <= 0 || targetBmp.height <= 0)) {
            return PluginOutput.ImageOutput(null, sourcePath = targetPath)
        }

        var affineM: Mat? = null
        var alignedTargetMat: Mat? = null
        var alignedTargetBmp: Bitmap? = null
        var swappedCrop: Bitmap? = null
        return try {
            // 先高精度提取源人脸特征，使源图位图在解码全分辨率目标底图前即可回收，降低峰值内存
            val sourceFace = detectLargestFace(faceProvider, sourceInput.filePath)
            if (sourceFace?.landmarks == null) {
                Log.w(TAG, "换脸失败: 源图未检测到带关键点的人脸 ${sourceInput.filePath}")
                return PluginOutput.ImageOutput(null, sourcePath = targetPath)
            }
            var embedNormSq = 0.0
            var embedFinite = true
            for (value in sourceFace.embedding) {
                if (!value.isFinite()) {
                    embedFinite = false
                    break
                }
                val d = value.toDouble()
                embedNormSq += d * d
            }
            val embedNorm = sqrt(embedNormSq)
            if (!embedFinite || !embedNorm.isFinite() || embedNorm < 1e-3) {
                Log.w(TAG, "换脸失败: 源人脸嵌入无效")
                return PluginOutput.ImageOutput(null, sourcePath = targetPath)
            }
            val sourceLatent = applyEmap(normalizeTo(sourceFace.embedding, SOURCE_EMBED_DIM))

            val resolvedTargetBmp = targetBmp ?: decodeBitmapFullResolution(targetPath)?.also { targetBmp = it }
                ?: return PluginOutput.ImageOutput(null, sourcePath = targetPath)
            if (resolvedTargetBmp.width <= 0 || resolvedTargetBmp.height <= 0) {
                return PluginOutput.ImageOutput(null, sourcePath = targetPath)
            }

            val targetFace = if (sourceInput.filePath == targetPath) {
                sourceFace
            } else {
                detectLargestFace(faceProvider, targetPath)
            }
            val targetLandmarks = targetFace?.landmarks
            if (
                targetLandmarks == null ||
                targetLandmarks.size < 10 ||
                (0 until 10).any { !targetLandmarks[it].isFinite() }
            ) {
                Log.w(TAG, "换脸失败: 底图未检测到带有效关键点的人脸 $targetPath")
                return PluginOutput.ImageOutput(null, sourcePath = targetPath)
            }

            val targetLandmarksPx = FaceAligner.denormalizeLandmarks(
                targetLandmarks,
                resolvedTargetBmp.width,
                resolvedTargetBmp.height,
            )
            val stableAffine = FaceAligner.computeAffineMatrix(targetLandmarksPx, INPUT_SIZE)
            affineM = stableAffine
            if (!isValidAffineMatrix(stableAffine)) {
                Log.w(TAG, "换脸失败: 关键点仿射矩阵为空或退化")
                return PluginOutput.ImageOutput(null, sourcePath = targetPath)
            }

            val stableAlignedMat = FaceAligner.warpAffineMat(resolvedTargetBmp, stableAffine, INPUT_SIZE)
            alignedTargetMat = stableAlignedMat
            val stableAlignedBitmap = FaceAligner.matBGRToBitmap(stableAlignedMat)
            alignedTargetBmp = stableAlignedBitmap

            val stableSwapped = modelManager.withOnnxSession(MODEL_ID) { session ->
                runSwap(session, stableAlignedBitmap, sourceLatent)
            }
            swappedCrop = stableSwapped

            val result = pasteBackDiffMask(
                resolvedTargetBmp,
                stableSwapped,
                stableAlignedMat,
                stableAffine,
            )
            Log.i(TAG, "换脸完成: ${result.width}x${result.height}")
            PluginOutput.ImageOutput(result, sourcePath = targetPath)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            // Unexpected OpenCV/ONNX/provider failures are actionable and must not be collapsed into
            // the normal "no face detected" empty result.
            Log.e(TAG, "换脸执行失败", error)
            throw error
        } finally {
            swappedCrop?.let { if (!it.isRecycled) it.recycle() }
            alignedTargetBmp?.let { if (!it.isRecycled) it.recycle() }
            alignedTargetMat?.release()
            affineM?.release()
            if (!targetBitmapWasSupplied) {
                targetBmp?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    private fun isValidAffineMatrix(affine: Mat): Boolean {
        if (affine.empty() || affine.rows() != 2 || affine.cols() != 3) return false
        val a = affine.get(0, 0)?.firstOrNull() ?: return false
        val b = affine.get(0, 1)?.firstOrNull() ?: return false
        val tx = affine.get(0, 2)?.firstOrNull() ?: return false
        val c = affine.get(1, 0)?.firstOrNull() ?: return false
        val d = affine.get(1, 1)?.firstOrNull() ?: return false
        val ty = affine.get(1, 2)?.firstOrNull() ?: return false
        if (
            !a.isFinite() || !b.isFinite() || !tx.isFinite() ||
            !c.isFinite() || !d.isFinite() || !ty.isFinite()
        ) {
            return false
        }
        val det = a * d - b * c
        return det.isFinite() && abs(det) >= 1e-12
    }

    override suspend fun releaseRuntimeResources() {
        EnhancementResourceGate.withInteractiveAi {
            emap = null
            val faceModelIds = faceModelIdsFactory()
            (faceModelIds + MODEL_ID).distinct().asReversed().forEach {
                modelManager.evictModelIfUnused(it)
            }
            if (faceModelIds.isEmpty()) {
                runCatching { faceProviderFactory()?.release() }
            }
            if (descriptorReady) {
                _runtimeState.value = OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD
            }
        }
    }

    override suspend fun release() {
        descriptorReady = false
        releaseRuntimeResources()
        _runtimeState.value = OnDemandRuntimeState.ERROR
    }

    // ---- 人脸检测辅助 ----

    /** 解析本地或 `ext://` 媒体为可读本地文件。 */
    private suspend fun resolveReadableFile(path: String): File? {
        if (!MediaLocator.isExternalPath(path)) {
            return File(path).takeIf { it.exists() }
        }
        val cache = externalShareCacheProvider()
            ?: (appContext as? LocalAlbumApplication)?.container?.externalShareCache
            ?: return null
        return cache.getOrFetch(path)
    }

    /** 检测图中最大人脸（含 bbox、嵌入、5关键点），走高分辨率解码避免源脸下采样失真；无脸或文件不可用时返回 null */
    private suspend fun detectLargestFace(
        provider: FaceProvider,
        path: String,
    ): FaceProvider.DetectedFace? {
        val file = resolveReadableFile(path) ?: return null
        val faces = provider.detectFacesHighRes(file)
        if (faces.isEmpty()) return null
        return faces.maxByOrNull { faceArea(it.box) }
    }

    private fun faceArea(box: RectF): Float =
        (box.right - box.left).coerceAtLeast(0f) * (box.bottom - box.top).coerceAtLeast(0f)

    // ---- ONNX 推理 ----

    private fun runSwap(
        session: OrtSession,
        targetBmp: Bitmap,
        sourceEmbed: FloatArray,
        env: OrtEnvironment = NativeAiRuntime.getOrtEnvironment(),
    ): Bitmap {
        // 按名称约定识别 target(图像) 与 source(嵌入) 两个输入
        // inswapper_128 的标准输入名为 "target"([1,3,128,128]) 与 "source"([1,512])
        val inputNames = session.inputNames.toList()
        if (inputNames.size < 2) {
            throw IllegalStateException("InSwapper 输入数不足: $inputNames")
        }
        val targetName = inputNames.firstOrNull { it.equals("target", true) } ?: inputNames[0]
        val sourceName = inputNames.firstOrNull { it.equals("source", true) && it != targetName }
            ?: inputNames.first { it != targetName }

        var targetTensor: OnnxTensor? = null
        var sourceTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        return try {
            targetTensor = OnnxTensor.createTensor(
                env, preprocessImage(targetBmp),
                longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong()),
            )
            sourceTensor = OnnxTensor.createTensor(
                env, java.nio.FloatBuffer.wrap(sourceEmbed),
                longArrayOf(1, sourceEmbed.size.toLong()),
            )
            result = session.run(mapOf(targetName to targetTensor, sourceName to sourceTensor))
            val iterator = result.iterator()
            if (!iterator.hasNext()) {
                throw IllegalStateException("InSwapper ONNX 输出为空")
            }
            val firstOutput = iterator.next()
            val outputValue = firstOutput.value.value
            Log.i(TAG, "runSwap 输出: name=${firstOutput.key}, info=${firstOutput.value.info}, valueClass=${outputValue?.javaClass?.name}")
            // inswapper_128 输出形状 [1,3,128,128]，ONNX Runtime Java 反序列化为
            // Array<Array<Array<FloatArray>>>（4D 嵌套）。提取 [0][c] 得到每通道的 [128][128]，
            // 再扁平化为 FloatArray(128*128)，构造 [3][128*128] 的 frame 供 postprocessImage 使用。
            val frame = parseSwapOutputFrame(outputValue, INPUT_SIZE)
            Log.i(TAG, "runSwap frame: channels=${frame.size}, hw=${frame.firstOrNull()?.size}")
            postprocessImage(frame)
        } finally {
            runCatching { result?.close() }
            runCatching { sourceTensor?.close() }
            runCatching { targetTensor?.close() }
        }
    }

    /** 预处理：NCHW，归一化 pixel/255.0（Reactor 标准：均值0，标准差255） */
    private fun preprocessImage(bitmap: Bitmap): java.nio.FloatBuffer {
        val buf = ByteBuffer.allocateDirect(INPUT_SIZE * INPUT_SIZE * 3 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        val px = IntArray(INPUT_SIZE * INPUT_SIZE)
        bitmap.getPixels(px, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        for (c in 0 until 3) {
            for (i in px.indices) {
                val raw = (px[i] shr (16 - 8 * c)) and 0xFF
                buf.put(raw / 255.0f)
            }
        }
        buf.rewind()
        return buf
    }

    /** 后处理：[3,H,W] float → Bitmap（反归一化 ×255，clamp 0..255） */
    private fun postprocessImage(frame: Array<FloatArray>): Bitmap {
        val h = INPUT_SIZE
        val w = INPUT_SIZE
        val px = IntArray(h * w)
        for (i in 0 until h * w) {
            val r = ((frame[0][i] * 255.0f).coerceIn(0f, 255f)).toInt()
            val g = ((frame[1][i] * 255.0f).coerceIn(0f, 255f)).toInt()
            val b = ((frame[2][i] * 255.0f).coerceIn(0f, 255f)).toInt()
            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * InsightFace 原生 diff-mask 贴回（ReActor inswap.py:paste_back 移植）。
     *
     * 相比 seamlessClone 泊松融合，diff-mask alpha 混合更稳定、无色偏，且更快：
     * 1. 计算仿射矩阵 M 的逆矩阵 M⁻¹
     * 2. 用 M⁻¹ 将 128×128 换脸脸 warp 回原图尺寸
     * 3. 全白 mask（128×128）warp 回原图 → 阈值(>20)清理边缘插值
     * 4. 由非零区域估算 mask_size，erode + GaussianBlur 生成软 mask
     * 5. mask/255 归一化到 [0,1]，扩为 3 通道
     * 6. alpha 混合：result = mask * fake + (1-mask) * target
     *
     * @param target 原始底图
     * @param swapped 128×128 换脸结果
     * @param aimg 对齐底图 Mat（BGR 128×128），预留用于差异 mask 细化（当前按 ReActor 用白 mask）
     * @param affineM 底图→128 对齐的仿射矩阵（2×3）
     * @return 融合后的最终 Bitmap
     */
    @Suppress("UNUSED_PARAMETER")
    private fun pasteBackDiffMask(
        target: Bitmap,
        swapped: Bitmap,
        aimg: Mat,
        affineM: Mat,
    ): Bitmap {
        val mats = MatResourceScope()
        return try {
            val tw = target.width
            val th = target.height
            val targetSize = Size(tw.toDouble(), th.toDouble())

            // 1. 逆矩阵 M⁻¹
            Log.i(TAG, "pb: step1 invertAffine begin")
            val invAffine = mats.track(FaceAligner.invertAffine(affineM))
            Log.i(TAG, "pb: step1 invertAffine done")

            // 2. 换脸脸 warp 回原图尺寸（128×128 放大贴回高分辨率底图使用双三次插值，避免双线性模糊与锯齿）
            val bgrFake = mats.track(FaceAligner.bitmapToMatBGR(swapped))
            val bgrFakeWarped = mats.track(Mat())
            Imgproc.warpAffine(bgrFake, bgrFakeWarped, invAffine, targetSize,
                Imgproc.INTER_CUBIC, 0 /* BORDER_CONSTANT */, Scalar.all(0.0))
            mats.release(bgrFake)
            Log.i(TAG, "pb: step2 warpFake done ${bgrFakeWarped.cols()}x${bgrFakeWarped.rows()}")

            // 3. 全白 mask (128×128, float32) warp 回原图
            val imgWhite = mats.track(Mat(INPUT_SIZE, INPUT_SIZE, CvType.CV_32F, Scalar.all(255.0)))
            val imgWhiteWarped = mats.track(Mat())
            Imgproc.warpAffine(imgWhite, imgWhiteWarped, invAffine, targetSize,
                Imgproc.INTER_LINEAR, 0 /* BORDER_CONSTANT */, Scalar.all(0.0))
            mats.release(imgWhite)
            mats.release(invAffine)
            Log.i(TAG, "pb: step3 warpWhite done")

            // 4. 阈值 >20 → 255（清理近边缘插值伪影）
            Imgproc.threshold(imgWhiteWarped, imgWhiteWarped, 20.0, 255.0, Imgproc.THRESH_BINARY)
            Log.i(TAG, "pb: step4 threshold done, type=${imgWhiteWarped.type()}, channels=${imgWhiteWarped.channels()}")

            // 5. 由非零区域估算 mask_size，确定 erode/blur kernel 大小
            val nonZero = mats.track(Mat())
            Core.findNonZero(imgWhiteWarped, nonZero)
            var maskSize = 0.0
            if (nonZero.rows() > 0) {
                val rect = Geometry.boundingRect(nonZero)
                maskSize = sqrt(rect.height.toDouble() * rect.width.toDouble())
                Log.i(TAG, "pb: step5 nonzero=${nonZero.rows()}, rect=${rect.width}x${rect.height}, maskSize=$maskSize")
            } else {
                Log.w(TAG, "pb: step5 nonzero empty!")
            }
            mats.release(nonZero)

            if (!maskSize.isFinite() || maskSize <= 0.0) {
                throw IllegalStateException("InSwapper 贴回蒙版为空，无法完成融合")
            }

            // erode img_mask: k = max(mask_size/10, 10)
            var k = (maskSize / 10).toInt().coerceAtLeast(10)
            val erodeKernel = mats.track(Imgproc.getStructuringElement(
                Imgproc.MORPH_RECT, Size(k.toDouble(), k.toDouble())
            ))
            Imgproc.erode(imgWhiteWarped, imgWhiteWarped, erodeKernel)
            mats.release(erodeKernel)
            // GaussianBlur img_mask: k = max(mask_size/20, 5)
            k = (maskSize / 20).toInt().coerceAtLeast(5)
            val bSize = Size((k * 2 + 1).toDouble(), (k * 2 + 1).toDouble())
            Imgproc.GaussianBlur(imgWhiteWarped, imgWhiteWarped, bSize, 0.0)
            Log.i(TAG, "pb: step5 erode/blur done")

            // 6. img_mask / 255 → [0,1]，扩为 3 通道（用 cvtColor GRAY2BGR，避免 merge 同一 Mat 3 次的潜在问题）
            val imgMask = mats.track(Mat())
            Core.divide(imgWhiteWarped, Scalar.all(255.0), imgMask, 1.0, CvType.CV_32F)
            mats.release(imgWhiteWarped)
            Log.i(TAG, "pb: step6 divide done, type=${imgMask.type()}")
            val mask3c = mats.track(Mat())
            Imgproc.cvtColor(imgMask, mask3c, Imgproc.COLOR_GRAY2BGR)
            mats.release(imgMask)
            Log.i(TAG, "pb: step6 gray2bgr done, channels=${mask3c.channels()}")

            // 7. 原地 alpha 混合：result = mask3c * bgrFakeWarped + (1-mask3c) * target（峰值仅 3 个全分辨率 CV_32FC3 Mat）
            val bgrFakeF = mats.track(Mat())
            bgrFakeWarped.convertTo(bgrFakeF, CvType.CV_32F)
            mats.release(bgrFakeWarped)
            val targetMat = mats.track(FaceAligner.bitmapToMatBGR(target))
            val targetF = mats.track(Mat())
            targetMat.convertTo(targetF, CvType.CV_32F)
            mats.release(targetMat)
            Log.i(TAG, "pb: step7 convert done, fake=${bgrFakeF.cols()}x${bgrFakeF.rows()}, tgt=${targetF.cols()}x${targetF.rows()}, mask=${mask3c.cols()}x${mask3c.rows()}")

            Core.multiply(bgrFakeF, mask3c, bgrFakeF)
            // invMask = 1 - mask3c（OpenCV 5.0 Java 无 subtract(Scalar, Mat) 重载，用原地 -mask+1 等价）
            Core.multiply(mask3c, Scalar.all(-1.0), mask3c)
            Core.add(mask3c, Scalar.all(1.0), mask3c)
            Core.multiply(targetF, mask3c, targetF)
            mats.release(mask3c)
            Core.add(bgrFakeF, targetF, bgrFakeF)
            mats.release(targetF)
            Log.i(TAG, "pb: step7 blend done")

            // 8. → uint8 → Bitmap
            val result8u = mats.track(Mat())
            bgrFakeF.convertTo(result8u, CvType.CV_8U)
            mats.release(bgrFakeF)
            val output = FaceAligner.matBGRToBitmap(result8u)
            mats.release(result8u)
            Log.i(TAG, "pb: step8 done, output=${output.width}x${output.height}")
            output
        } finally {
            mats.releaseAll()
        }
    }

    /** Identity-based tracker that releases every OpenCV allocation on success or failure. */
    private class MatResourceScope {
        private val tracked = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Mat, Boolean>(),
        )

        fun track(mat: Mat): Mat = mat.also(tracked::add)

        fun release(mat: Mat) {
            if (tracked.remove(mat)) runCatching(mat::release)
        }

        fun releaseAll() {
            tracked.toList().asReversed().forEach { runCatching(it::release) }
            tracked.clear()
        }
    }

    /**
     * 高分辨率方向感知解码：对标 InsightFace 的 EXIF 方向校正与 16-bit PNG / ARGB_8888 兜底，
     * ≤4096px 保持 1:1 原始分辨率，对 16MP~50MP+ 超大图精确缩放到 [MAX_TARGET_DIM] 而非 2 的幂砍半。
     */
    private suspend fun decodeBitmapFullResolution(path: String): Bitmap? {
        return try {
            val file = resolveReadableFile(path) ?: return null
            RobustImageDecode.decodeFileScaledWithExif(file, maxDim = MAX_TARGET_DIM)
        } catch (_: Exception) {
            null
        }
    }
}
