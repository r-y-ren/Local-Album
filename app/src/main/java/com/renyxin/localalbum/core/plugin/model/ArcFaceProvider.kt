package com.renyxin.localalbum.core.plugin.model

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.plugin.capability.FaceEmbedder
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * ArcFace 人脸嵌入 Provider — 纯嵌入器实现（Phase 3 拆分）。
 *
 * 仅负责对裁剪后的人脸区域提取 512 维嵌入向量，不再做假检测框。
 * 人脸检测由 [FaceDetector] 负责，组合逻辑由 [ComposedFaceProvider] 处理。
 *
 * ## 模型信息
 *
 * - 模型: w600k_r50.onnx (ArcFace r100, InsightFace buffalo_l 识别模型)
 * - 输入: 112×112 RGB, NCHW, FLOAT32, [-1, 1] ((x/127.5)-1)
 * - 输出: 512 维 L2 归一化嵌入向量
 * - 来源: 内置 assets/models/buffalo_l.zip (与 InsightFace REC 共用同一模型文件)
 */
class ArcFaceProvider internal constructor(
    private val modelManager: ModelManager,
    @Suppress("unused") private val context: Context,
    private val sessionRunner: SessionRunner,
) : FaceEmbedder {

    constructor(
        modelManager: ModelManager,
        context: Context,
    ) : this(
        modelManager = modelManager,
        context = context,
        sessionRunner = DefaultSessionRunner(modelManager),
    )

    internal interface RunResult : AutoCloseable {
        val hasOutput: Boolean
        val firstOutputValue: Any?
    }

    internal interface SessionHandle {
        val inputNames: Set<String>
        fun createFloatTensor(buffer: FloatBuffer, shape: LongArray): AutoCloseable
        fun run(inputName: String, tensor: AutoCloseable): RunResult
    }

    internal interface SessionRunner {
        suspend fun <T> withSession(modelId: String, block: (SessionHandle) -> T): T
    }

    private class DefaultSessionRunner(
        private val modelManager: ModelManager,
    ) : SessionRunner {
        override suspend fun <T> withSession(modelId: String, block: (SessionHandle) -> T): T =
            modelManager.withOnnxSession(modelId) { ortSession ->
                val env = NativeAiRuntime.getOrtEnvironment()
                block(RealSessionHandle(ortSession, env))
            }
    }

    private class RealSessionHandle(
        private val session: ai.onnxruntime.OrtSession,
        private val env: OrtEnvironment,
    ) : SessionHandle {
        override val inputNames: Set<String>
            get() = session.inputNames

        override fun createFloatTensor(buffer: FloatBuffer, shape: LongArray): AutoCloseable =
            OnnxTensor.createTensor(env, buffer, shape)

        override fun run(inputName: String, tensor: AutoCloseable): RunResult {
            val ortResult = session.run(mapOf(inputName to (tensor as OnnxTensor)))
            return RealRunResult(ortResult)
        }
    }

    private class RealRunResult(
        private val result: ai.onnxruntime.OrtSession.Result,
    ) : RunResult {
        private val firstEntry: Map.Entry<String, ai.onnxruntime.OnnxValue>? by lazy {
            val iterator = result.iterator()
            if (iterator.hasNext()) iterator.next() else null
        }

        override val hasOutput: Boolean
            get() = firstEntry != null

        override val firstOutputValue: Any?
            get() = firstEntry?.value?.value

        override fun close() {
            result.close()
        }
    }

    companion object {
        private const val TAG = "ArcFace"

        const val MODEL_ID = "model:arcface"
        const val INPUT_SIZE = 112
        const val EMBEDDING_DIM = 512

        private val consumerSeq = AtomicLong(0L)

        internal fun extractEmbeddingVector(value: Any?): FloatArray? = when (value) {
            is FloatArray -> value.takeIf { it.size == EMBEDDING_DIM }?.copyOf()
            is Array<*> -> (value.singleOrNull() as? FloatArray)?.takeIf { it.size == EMBEDDING_DIM }?.copyOf()
            else -> null
        }

        internal fun l2NormalizeOrNull(vec: FloatArray): FloatArray? {
            if (vec.isEmpty()) return null
            var sumSq = 0.0
            for (v in vec) {
                if (!v.isFinite()) return null
                val d = v.toDouble()
                sumSq += d * d
            }
            val norm = sqrt(sumSq)
            if (!norm.isFinite() || norm <= 1e-6) return null
            for (i in vec.indices) {
                vec[i] = (vec[i].toDouble() / norm).toFloat()
            }
            return vec
        }
    }

    override val embedderId = MODEL_ID
    override val displayName = "ArcFace 人脸识别 (512-dim)"
    override val embeddingDim = EMBEDDING_DIM

    init {
        modelManager.registerModel(
            ModelManager.ModelDescriptor(
                modelId = MODEL_ID,
                displayName = displayName,
                format = PluginManifest.ModelFormat.ONNX,
                fileUrl = "",
                inputShape = listOf(1, 3, INPUT_SIZE, INPUT_SIZE),
                outputShape = intArrayOf(1, EMBEDDING_DIM),
                fileSizeBytes = 174_400_000,
                memoryFootprintBytes = 80_000_000,
                runtime = ModelManager.ModelRuntime.ONNX,
                assetFileName = "w600k_r50.onnx",
            )
        )
    }

    override suspend fun embed(faceCrop: Bitmap): FloatArray? {
        if (faceCrop.isRecycled || faceCrop.width <= 0 || faceCrop.height <= 0) {
            return null
        }
        // 登记消费者：并行阶段收尾的 evictUnusedModels 不得驱逐正在使用的 session（审计 F-P1-3）。
        val consumerId = "$MODEL_ID:${consumerSeq.incrementAndGet()}"
        modelManager.registerConsumer(MODEL_ID, consumerId)
        try {
            val modelResult = modelManager.ensureModelReady(MODEL_ID)
            modelResult.exceptionOrNull()?.let { cause ->
                throw IllegalStateException("ArcFace 模型未就绪 ($MODEL_ID): ${cause.message}", cause)
            }

            val resized = if (faceCrop.width == INPUT_SIZE && faceCrop.height == INPUT_SIZE) {
                faceCrop
            } else {
                Bitmap.createScaledBitmap(faceCrop, INPUT_SIZE, INPUT_SIZE, true)
            }
            val buf = preprocess(resized)

            // 通过 session 池获取独立 session（独立 intra-op 线程池），实现多核并行；
            // ONNX / 取消异常必须向上传播，不得吞为 null 导致上游清空已有面部记录。
            return sessionRunner.withSession(MODEL_ID) { session ->
                val inputName = session.inputNames.firstOrNull()
                    ?: throw IllegalStateException("ArcFace session has no input names")
                session.createFloatTensor(
                    buf,
                    longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong()),
                ).use { tensor ->
                    session.run(inputName, tensor).use { result ->
                        if (!result.hasOutput) {
                            throw IllegalStateException("ArcFace ONNX output is empty")
                        }
                        val emb = extractEmbeddingVector(result.firstOutputValue)
                            ?: throw IllegalStateException("ArcFace output missing or invalid embedding shape")
                        l2NormalizeOrNull(emb)
                            ?: throw IllegalStateException("ArcFace output has non-finite or near-zero norm")
                    }
                }
            }
        } finally {
            modelManager.unregisterConsumer(MODEL_ID, consumerId)
        }
    }

    override suspend fun release() {
        modelManager.evictModelIfUnused(MODEL_ID)
        Log.d(TAG, "ArcFace 模型已请求按需回收")
    }

    // ---- 预处理 ----

    /** NCHW，RGB，归一化到 [-1,1] ((x/127.5)-1) */
    private fun preprocess(bitmap: Bitmap): FloatBuffer {
        val s = INPUT_SIZE
        val buf = ByteBuffer.allocateDirect(s * s * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val pixels = IntArray(s * s)
        bitmap.getPixels(pixels, 0, s, 0, 0, s, s)
        for (c in 0 until 3) {
            for (p in pixels) {
                val raw = (p shr (16 - 8 * c) and 0xFF)
                buf.put(raw / 127.5f - 1f)
            }
        }
        buf.rewind()
        return buf
    }
}
