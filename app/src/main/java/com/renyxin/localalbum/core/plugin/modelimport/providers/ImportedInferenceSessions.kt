package com.renyxin.localalbum.core.plugin.modelimport.providers

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import com.renyxin.localalbum.core.concurrent.OnnxOptimizationCache
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import org.tensorflow.lite.DataType as TfDataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel

sealed interface ImportedOnnxTensorInput {
    data class FloatTensor(val buffer: FloatBuffer, val shape: LongArray) : ImportedOnnxTensorInput
    data class Uint8Tensor(val buffer: ByteBuffer, val shape: LongArray) : ImportedOnnxTensorInput
    data class Int64Tensor(val buffer: LongBuffer, val shape: LongArray) : ImportedOnnxTensorInput
    data class Int32Tensor(val buffer: IntBuffer, val shape: LongArray) : ImportedOnnxTensorInput
}

interface ImportedOnnxRunResult : AutoCloseable {
    val outputs: Map<String, Any?>
    val firstOutputValue: Any?
}

interface ImportedOnnxSessionHandle : AutoCloseable {
    val inputNames: Set<String>
    fun inputDataType(inputName: String): TensorDataType
    fun inputShape(inputName: String): LongArray? = null
    fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult
}

interface ImportedOnnxSessionFactory {
    fun createSession(
        cacheKey: String,
        modelFile: File,
        disableXnnpack: Boolean,
        intraOpThreads: Int = 1,
    ): ImportedOnnxSessionHandle
}

class AndroidImportedOnnxSessionFactory(
    private val context: Context,
) : ImportedOnnxSessionFactory {

    override fun createSession(
        cacheKey: String,
        modelFile: File,
        disableXnnpack: Boolean,
        intraOpThreads: Int,
    ): ImportedOnnxSessionHandle {
        val env = NativeAiRuntime.getOrtEnvironment()
        val session = OnnxOptimizationCache.createCachedSession(
            context = context,
            env = env,
            cacheKey = cacheKey,
            sourcePath = modelFile.absolutePath,
        ) { optLevel, optimizedOutPath ->
            OrtSession.SessionOptions().apply {
                setOptimizationLevel(optLevel)
                if (!optimizedOutPath.isNullOrBlank()) {
                    setOptimizedModelFilePath(optimizedOutPath)
                }
                val safeThreads = intraOpThreads.coerceAtLeast(1)
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setIntraOpNumThreads(safeThreads)
                setInterOpNumThreads(1)
                if (safeThreads > 1 || !disableXnnpack) {
                    runCatching {
                        addConfigEntry("session.intra_op.allow_spinning", "0")
                        addConfigEntry("session.inter_op.allow_spinning", "0")
                    }
                }
                if (!disableXnnpack) {
                    // 固定输入形状的导入模型（CLIP 视觉/文本、图像分类器）启用 XNNPACK 与内存复用，
                    // 与内置模型保持同等推理加速能力。
                    setMemoryPatternOptimization(true)
                    setCPUArenaAllocator(true)
                    runCatching {
                        addXnnpack(mapOf("intra_op_num_threads" to safeThreads.toString()))
                    }
                } else {
                    // 避免 XNNPACK 与动态形状 arena 在 SCRFD/ArcFace/PP-OCR 上触发原生崩溃或内存膨胀
                    setMemoryPatternOptimization(false)
                    setCPUArenaAllocator(false)
                }
            }
        }
        return RealImportedOnnxSessionHandle(session, env)
    }

    private class RealImportedOnnxSessionHandle(
        private val session: OrtSession,
        private val env: OrtEnvironment,
    ) : ImportedOnnxSessionHandle {
        override val inputNames: Set<String>
            get() = session.inputNames

        override fun inputDataType(inputName: String): TensorDataType {
            val info = session.inputInfo[inputName]?.info as? TensorInfo
            return when (info?.type) {
                OnnxJavaType.FLOAT, OnnxJavaType.DOUBLE -> TensorDataType.FLOAT32
                OnnxJavaType.FLOAT16, OnnxJavaType.BFLOAT16 -> TensorDataType.FLOAT16
                OnnxJavaType.INT32, OnnxJavaType.INT16 -> TensorDataType.INT32
                OnnxJavaType.INT64 -> TensorDataType.INT64
                OnnxJavaType.INT8 -> TensorDataType.INT8
                OnnxJavaType.UINT8 -> TensorDataType.UINT8
                OnnxJavaType.BOOL -> TensorDataType.BOOL
                OnnxJavaType.STRING -> TensorDataType.STRING
                else -> throw IllegalArgumentException("不支持的 ONNX 输入数据类型: ${info?.type}")
            }
        }

        override fun inputShape(inputName: String): LongArray? {
            val info = session.inputInfo[inputName]?.info as? TensorInfo
            return info?.shape?.copyOf()
        }

        override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
            val tensors = ArrayList<OnnxTensor>(inputs.size)
            val feed = LinkedHashMap<String, OnnxTensor>(inputs.size)
            try {
                for ((name, spec) in inputs) {
                    val tensor = when (spec) {
                        is ImportedOnnxTensorInput.FloatTensor ->
                            OnnxTensor.createTensor(env, spec.buffer, spec.shape)
                        is ImportedOnnxTensorInput.Uint8Tensor ->
                            OnnxTensor.createTensor(env, spec.buffer, spec.shape, OnnxJavaType.UINT8)
                        is ImportedOnnxTensorInput.Int64Tensor ->
                            OnnxTensor.createTensor(env, spec.buffer, spec.shape)
                        is ImportedOnnxTensorInput.Int32Tensor ->
                            OnnxTensor.createTensor(env, spec.buffer, spec.shape)
                    }
                    tensors.add(tensor)
                    feed[name] = tensor
                }
                val result = session.run(feed)
                return RealImportedOnnxRunResult(result)
            } finally {
                for (t in tensors) {
                    runCatching { t.close() }
                }
            }
        }

        override fun close() {
            session.close()
        }
    }

    private class RealImportedOnnxRunResult(
        private val result: OrtSession.Result,
    ) : ImportedOnnxRunResult {
        override val outputs: Map<String, Any?> by lazy {
            val map = LinkedHashMap<String, Any?>()
            for (entry in result) {
                map[entry.key] = entry.value?.value
            }
            map
        }

        override val firstOutputValue: Any?
            get() {
                val it = result.iterator()
                return if (it.hasNext()) it.next().value?.value else null
            }

        override fun close() {
            result.close()
        }
    }
}

interface ImportedTfliteInterpreterHandle : AutoCloseable {
    val inputDataType: TensorDataType
    val outputElementCount: Int
    fun run(inputBuffer: ByteBuffer, outputArray: Array<FloatArray>)
}

interface ImportedTfliteInterpreterFactory {
    fun createInterpreter(modelFile: File): ImportedTfliteInterpreterHandle
}

class AndroidImportedTfliteInterpreterFactory : ImportedTfliteInterpreterFactory {
    override fun createInterpreter(modelFile: File): ImportedTfliteInterpreterHandle {
        val mapped = FileInputStream(modelFile).use { fis ->
            fis.channel.map(FileChannel.MapMode.READ_ONLY, 0L, modelFile.length())
        }
        val options = Interpreter.Options().apply {
            setNumThreads(1)
            setUseXNNPACK(false)
        }
        NativeAiRuntime.ensureNativePrerequisite()
        val interpreter = Interpreter(mapped, options)
        return RealImportedTfliteInterpreterHandle(interpreter)
    }

    private class RealImportedTfliteInterpreterHandle(
        private val interpreter: Interpreter,
    ) : ImportedTfliteInterpreterHandle {
        override val inputDataType: TensorDataType
            get() = when (val tfliteType = interpreter.getInputTensor(0).dataType()) {
                TfDataType.FLOAT32 -> TensorDataType.FLOAT32
                TfDataType.UINT8 -> TensorDataType.UINT8
                TfDataType.INT32 -> TensorDataType.INT32
                TfDataType.INT64 -> TensorDataType.INT64
                TfDataType.INT8 -> TensorDataType.INT8
                TfDataType.BOOL -> TensorDataType.BOOL
                TfDataType.STRING -> TensorDataType.STRING
                else -> throw IllegalArgumentException("不支持的 TFLite 张量数据类型: $tfliteType")
            }

        override val outputElementCount: Int
            get() = interpreter.getOutputTensor(0).shape().fold(1) { acc, dim -> acc * dim }

        override fun run(inputBuffer: ByteBuffer, outputArray: Array<FloatArray>) {
            interpreter.run(inputBuffer, outputArray)
        }

        override fun close() {
            interpreter.close()
        }
    }
}
