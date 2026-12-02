package com.renyxin.localalbum.core.plugin.modelimport

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.tensorflow.lite.DataType as TfDataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel

/**
 * 运行时模型张量探测与哑推理自检抽象（允许 JVM 单元测试注入假实现或故障注入器）。
 */
interface ModelRuntimeVerifier {

    data class ProbedTensor(
        val name: String,
        val dataType: TensorDataType,
        val shape: LongArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ProbedTensor) return false
            return name == other.name && dataType == other.dataType && shape.contentEquals(other.shape)
        }

        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + dataType.hashCode()
            result = 31 * result + shape.contentHashCode()
            return result
        }
    }

    data class ProbedOutput(
        val name: String,
        val dataType: TensorDataType,
        val shape: LongArray,
        val floatValues: FloatArray?,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ProbedOutput) return false
            return name == other.name &&
                dataType == other.dataType &&
                shape.contentEquals(other.shape) &&
                floatValues.contentEquals(other.floatValues)
        }

        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + dataType.hashCode()
            result = 31 * result + shape.contentHashCode()
            result = 31 * result + (floatValues?.contentHashCode() ?: 0)
            return result
        }
    }

    sealed interface DummyInputSpec {
        data class Float4d(val shape: LongArray, val fillValue: Float = 0f) : DummyInputSpec {
            override fun equals(other: Any?): Boolean =
                this === other || (other is Float4d && shape.contentEquals(other.shape) && fillValue == other.fillValue)
            override fun hashCode(): Int = 31 * shape.contentHashCode() + fillValue.hashCode()
        }

        data class Uint84d(val shape: LongArray, val fillByte: Byte = 0) : DummyInputSpec {
            override fun equals(other: Any?): Boolean =
                this === other || (other is Uint84d && shape.contentEquals(other.shape) && fillByte == other.fillByte)
            override fun hashCode(): Int = 31 * shape.contentHashCode() + fillByte.hashCode()
        }

        data class TokenIds2d(val shape: LongArray, val tokenIds: LongArray, val dataType: TensorDataType) : DummyInputSpec {
            override fun equals(other: Any?): Boolean =
                this === other || (
                    other is TokenIds2d &&
                        shape.contentEquals(other.shape) &&
                        tokenIds.contentEquals(other.tokenIds) &&
                        dataType == other.dataType
                    )
            override fun hashCode(): Int {
                var result = shape.contentHashCode()
                result = 31 * result + tokenIds.contentHashCode()
                result = 31 * result + dataType.hashCode()
                return result
            }
        }
    }

    suspend fun verifyOnnx(
        modelFile: File,
        timeoutMs: Long,
        planInputs: (inputs: List<ProbedTensor>, outputs: List<ProbedTensor>) -> Map<String, DummyInputSpec>,
        validateOutputs: (outputs: List<ProbedOutput>) -> Unit,
    )

    suspend fun verifyTflite(
        modelFile: File,
        timeoutMs: Long,
        planInput: (inputs: List<ProbedTensor>, outputs: List<ProbedTensor>) -> DummyInputSpec,
        validateOutputs: (outputs: List<ProbedOutput>) -> Unit,
    )
}

/**
 * Android 生产环境运行时校验器：
 * - ONNX: 仅通过 [NativeAiRuntime.getOrtEnvironment] 获取环境，禁止注册任何 custom op 库，
 *   强制单线程 SEQUENTIAL、禁用 memoryPattern / cpuArena / XNNPACK / NNAPI，执行一次有界超时哑推理。
 * - TFLite: 构造 `Interpreter` 前就近调用 [NativeAiRuntime.ensureNativePrerequisite]，单线程 CPU 哑推理。
 */
class AndroidModelRuntimeVerifier : ModelRuntimeVerifier {

    companion object {
        internal const val MAX_DUMMY_TENSOR_BYTES: Long = 256L * 1024L * 1024L

        internal fun checkedElementCount(
            shape: LongArray,
            bytesPerElem: Int,
            label: String,
            maxBytes: Long = MAX_DUMMY_TENSOR_BYTES,
        ): Int {
            if (shape.isEmpty()) {
                throw ModelImportException("$label 张量形状不能为空")
            }
            var count = 1L
            for (dim in shape) {
                if (dim <= 0L) {
                    throw ModelImportException("$label 张量包含非正维度: ${shape.contentToString()}")
                }
                if (dim > Long.MAX_VALUE / count) {
                    throw ModelImportException("$label 张量元素数量溢出: ${shape.contentToString()}")
                }
                count *= dim
            }
            if (bytesPerElem <= 0 || count > maxBytes / bytesPerElem) {
                throw ModelImportException(
                    "$label 张量内存占用超限 (${count * bytesPerElem} > $maxBytes): ${shape.contentToString()}",
                )
            }
            return count.toInt()
        }
    }

    override suspend fun verifyOnnx(
        modelFile: File,
        timeoutMs: Long,
        planInputs: (inputs: List<ModelRuntimeVerifier.ProbedTensor>, outputs: List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
        validateOutputs: (outputs: List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
    ) {
        withTimeout(timeoutMs) {
            withContext(Dispatchers.IO) {
                val env = NativeAiRuntime.getOrtEnvironment()
                var session: OrtSession? = null
                val createdTensors = ArrayList<OnnxTensor>()
                try {
                    session = OrtSession.SessionOptions().use { opts ->
                        opts.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                        opts.setIntraOpNumThreads(1)
                        opts.setInterOpNumThreads(1)
                        opts.setMemoryPatternOptimization(false)
                        opts.setCPUArenaAllocator(false)
                        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
                        env.createSession(modelFile.absolutePath, opts)
                    }

                    val probedInputs = session.inputInfo.entries.map { (name, nodeInfo) ->
                        val tensorInfo = nodeInfo.info as? TensorInfo
                            ?: throw ModelImportException("ONNX 输入 '$name' 不是有效的 TensorInfo")
                        ModelRuntimeVerifier.ProbedTensor(
                            name = name,
                            dataType = mapOnnxJavaType(tensorInfo.type),
                            shape = tensorInfo.shape,
                        )
                    }
                    val probedOutputs = session.outputInfo.entries.map { (name, nodeInfo) ->
                        val tensorInfo = nodeInfo.info as? TensorInfo
                            ?: throw ModelImportException("ONNX 输出 '$name' 不是有效的 TensorInfo")
                        ModelRuntimeVerifier.ProbedTensor(
                            name = name,
                            dataType = mapOnnxJavaType(tensorInfo.type),
                            shape = tensorInfo.shape,
                        )
                    }

                    val feedSpecs = planInputs(probedInputs, probedOutputs)
                    val feed = LinkedHashMap<String, OnnxTensor>(feedSpecs.size)
                    for ((inputName, spec) in feedSpecs) {
                        val tensor = when (spec) {
                            is ModelRuntimeVerifier.DummyInputSpec.Float4d -> {
                                val count = checkedElementCount(spec.shape, 4, "ONNX float input '$inputName'")
                                val buf = ByteBuffer.allocateDirect(count * 4)
                                    .order(ByteOrder.nativeOrder())
                                    .asFloatBuffer()
                                if (spec.fillValue == 0f) {
                                    buf.put(FloatArray(count))
                                } else {
                                    buf.put(FloatArray(count) { spec.fillValue })
                                }
                                buf.rewind()
                                OnnxTensor.createTensor(env, buf, spec.shape)
                            }
                            is ModelRuntimeVerifier.DummyInputSpec.Uint84d -> {
                                val count = checkedElementCount(spec.shape, 1, "ONNX uint8 input '$inputName'")
                                val buf = ByteBuffer.allocateDirect(count).order(ByteOrder.nativeOrder())
                                if (spec.fillByte != 0.toByte()) {
                                    buf.put(ByteArray(count) { spec.fillByte })
                                } else {
                                    buf.put(ByteArray(count))
                                }
                                buf.rewind()
                                OnnxTensor.createTensor(env, buf, spec.shape, OnnxJavaType.UINT8)
                            }
                            is ModelRuntimeVerifier.DummyInputSpec.TokenIds2d -> {
                                if (spec.dataType == TensorDataType.INT32) {
                                    val ints = IntArray(spec.tokenIds.size) { i -> spec.tokenIds[i].toInt() }
                                    OnnxTensor.createTensor(env, IntBuffer.wrap(ints), spec.shape)
                                } else {
                                    OnnxTensor.createTensor(env, LongBuffer.wrap(spec.tokenIds), spec.shape)
                                }
                            }
                        }
                        createdTensors.add(tensor)
                        feed[inputName] = tensor
                    }

                    val probedRunOutputs = session.run(feed).use { result ->
                        val outList = ArrayList<ModelRuntimeVerifier.ProbedOutput>()
                        for (entry in result) {
                            val onnxTensor = entry.value as? OnnxTensor
                            val info = onnxTensor?.info
                                ?: throw ModelImportException("ONNX 输出 '${entry.key}' 不是有效的张量类型")
                            val shape = info.shape
                            val dtype = mapOnnxJavaType(info.type)
                            val rawValue = entry.value.value
                            val floats = flattenToFloatArray(rawValue)
                            if (floats != null) {
                                for (v in floats) {
                                    if (!v.isFinite()) {
                                        throw ModelImportException("ONNX 哑推理输出 '${entry.key}' 包含非有限值 (NaN/Inf)")
                                    }
                                }
                            }
                            outList.add(
                                ModelRuntimeVerifier.ProbedOutput(
                                    name = entry.key,
                                    dataType = dtype,
                                    shape = shape,
                                    floatValues = floats,
                                ),
                            )
                        }
                        outList
                    }
                    if (probedRunOutputs.isEmpty()) {
                        throw ModelImportException("ONNX 哑推理未返回任何输出张量")
                    }
                    validateOutputs(probedRunOutputs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ModelImportException) {
                    throw e
                } catch (e: Throwable) {
                    throw ModelImportException("ONNX 运行时哑推理失败 (${modelFile.name}): ${e.message}", e)
                } finally {
                    for (t in createdTensors) {
                        runCatching { t.close() }
                    }
                    runCatching { session?.close() }
                }
            }
        }
    }

    override suspend fun verifyTflite(
        modelFile: File,
        timeoutMs: Long,
        planInput: (inputs: List<ModelRuntimeVerifier.ProbedTensor>, outputs: List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
        validateOutputs: (outputs: List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
    ) {
        withTimeout(timeoutMs) {
            withContext(Dispatchers.IO) {
                var interpreter: Interpreter? = null
                try {
                    val mappedBuffer = FileInputStream(modelFile).use { fis ->
                        fis.channel.map(FileChannel.MapMode.READ_ONLY, 0L, modelFile.length())
                    }
                    val options = Interpreter.Options().apply {
                        setNumThreads(1)
                        setUseXNNPACK(false)
                    }
                    NativeAiRuntime.ensureNativePrerequisite()
                    interpreter = Interpreter(mappedBuffer, options)

                    val probedInputs = (0 until interpreter.inputTensorCount).map { idx ->
                        val t = interpreter.getInputTensor(idx)
                        ModelRuntimeVerifier.ProbedTensor(
                            name = t.name().ifBlank { "input_$idx" },
                            dataType = mapTfliteDataType(t.dataType()),
                            shape = t.shape().map { it.toLong() }.toLongArray(),
                        )
                    }
                    val probedOutputs = (0 until interpreter.outputTensorCount).map { idx ->
                        val t = interpreter.getOutputTensor(idx)
                        ModelRuntimeVerifier.ProbedTensor(
                            name = t.name().ifBlank { "output_$idx" },
                            dataType = mapTfliteDataType(t.dataType()),
                            shape = t.shape().map { it.toLong() }.toLongArray(),
                        )
                    }

                    val inputSpec = planInput(probedInputs, probedOutputs)
                    val inputBuffer = when (inputSpec) {
                        is ModelRuntimeVerifier.DummyInputSpec.Float4d -> {
                            val count = checkedElementCount(inputSpec.shape, 4, "TFLite float input")
                            ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).apply {
                                val fb = asFloatBuffer()
                                fb.put(FloatArray(count) { inputSpec.fillValue })
                                rewind()
                            }
                        }
                        is ModelRuntimeVerifier.DummyInputSpec.Uint84d -> {
                            val count = checkedElementCount(inputSpec.shape, 1, "TFLite uint8 input")
                            ByteBuffer.allocateDirect(count).order(ByteOrder.nativeOrder()).apply {
                                put(ByteArray(count) { inputSpec.fillByte })
                                rewind()
                            }
                        }
                        is ModelRuntimeVerifier.DummyInputSpec.TokenIds2d -> {
                            throw ModelImportException("TFLite 场景分类器不支持 TokenIds2d 输入")
                        }
                    }

                    val primaryOut = probedOutputs.firstOrNull()
                        ?: throw ModelImportException("TFLite 模型无输出张量")
                    if (primaryOut.dataType != TensorDataType.FLOAT32) {
                        throw ModelImportException("TFLite 仅支持 FLOAT32 输出，实际=${primaryOut.dataType}")
                    }
                    val outElements = checkedElementCount(
                        primaryOut.shape.map { it.coerceAtLeast(1L) }.toLongArray(),
                        4,
                        "TFLite output",
                    )
                    val outputBuffer = ByteBuffer.allocateDirect(outElements * 4).order(ByteOrder.nativeOrder())
                    interpreter.run(inputBuffer, outputBuffer)
                    val actualOutShape = interpreter.getOutputTensor(0).shape().map { it.toLong() }.toLongArray()
                    outputBuffer.rewind()
                    val outFloats = FloatArray(outElements)
                    outputBuffer.asFloatBuffer().get(outFloats)
                    for (v in outFloats) {
                        if (!v.isFinite()) {
                            throw ModelImportException("TFLite 哑推理输出包含非有限值 (NaN/Inf)")
                        }
                    }

                    validateOutputs(
                        listOf(
                            ModelRuntimeVerifier.ProbedOutput(
                                name = primaryOut.name,
                                dataType = primaryOut.dataType,
                                shape = actualOutShape,
                                floatValues = outFloats,
                            ),
                        ),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ModelImportException) {
                    throw e
                } catch (e: Throwable) {
                    throw ModelImportException("TFLite 运行时哑推理失败 (${modelFile.name}): ${e.message}", e)
                } finally {
                    runCatching { interpreter?.close() }
                }
            }
        }
    }

    private fun mapOnnxJavaType(type: OnnxJavaType): TensorDataType = when (type) {
        OnnxJavaType.FLOAT, OnnxJavaType.DOUBLE -> TensorDataType.FLOAT32
        OnnxJavaType.FLOAT16, OnnxJavaType.BFLOAT16 -> TensorDataType.FLOAT16
        OnnxJavaType.INT32, OnnxJavaType.INT16 -> TensorDataType.INT32
        OnnxJavaType.INT64 -> TensorDataType.INT64
        OnnxJavaType.INT8 -> TensorDataType.INT8
        OnnxJavaType.UINT8 -> TensorDataType.UINT8
        OnnxJavaType.BOOL -> TensorDataType.BOOL
        OnnxJavaType.STRING -> TensorDataType.STRING
        else -> throw ModelImportException("不支持的 ONNX 张量数据类型: $type")
    }

    private fun mapTfliteDataType(type: TfDataType): TensorDataType = when (type) {
        TfDataType.FLOAT32 -> TensorDataType.FLOAT32
        TfDataType.INT32 -> TensorDataType.INT32
        TfDataType.UINT8 -> TensorDataType.UINT8
        TfDataType.INT64 -> TensorDataType.INT64
        TfDataType.INT8 -> TensorDataType.INT8
        TfDataType.BOOL -> TensorDataType.BOOL
        TfDataType.STRING -> TensorDataType.STRING
        else -> throw ModelImportException("不支持的 TFLite 张量数据类型: $type")
    }

    private fun flattenToFloatArray(value: Any?): FloatArray? = when (value) {
        null -> null
        is FloatArray -> value
        is Array<*> -> {
            val out = ArrayList<Float>()
            fun collect(node: Any?) {
                when (node) {
                    is FloatArray -> for (f in node) out.add(f)
                    is Array<*> -> for (child in node) collect(child)
                }
            }
            collect(value)
            if (out.isEmpty()) null else out.toFloatArray()
        }
        else -> null
    }
}
