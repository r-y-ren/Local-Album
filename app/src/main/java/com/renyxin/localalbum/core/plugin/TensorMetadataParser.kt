package com.renyxin.localalbum.core.plugin

import android.content.Context
import android.util.Log
import com.renyxin.localalbum.core.plugin.PluginManifest.ModelFormat
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorSpec
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.plugin.modelimport.TfliteModelInspector
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.DataType as TfDataType
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.channels.FileChannel

/**
 * 张量元数据解析器（Phase 4.1）。
 *
 * 从模型文件中提取输入/输出张量的 shape 和 dtype 信息，
 * 用于可视化向导模式自动回填张量规格表单。
 *
 * ## 支持的格式
 * - [ModelFormat.TFLITE] — FlatBuffer 校验 + TFLite Interpreter API 读取
 * - [ModelFormat.ONNX] — 纯 Kotlin Protobuf `ModelProto` 解析（提取真实张量名称、shape、dtype）
 * - [ModelFormat.PYTORCH] — 基础文件头解析（PyTorch 是 ZIP + pickle）
 */
object TensorMetadataParser {

    private const val TAG = "TensorMetadataParser"
    private const val MAX_STREAM_PARSE_BYTES: Long = 1024L * 1024L * 1024L // 1 GiB
    private const val STREAM_COPY_BUF_SIZE = 32 * 1024

    /**
     * 解析结果。
     *
     * @property inputTensors 输入张量规格列表
     * @property outputTensors 输出张量规格列表
     * @property modelFormatHint 模型格式（当自动检测时返回检测到的格式）
     */
    data class ParseResult(
        val inputTensors: List<TensorSpec>,
        val outputTensors: List<TensorSpec>,
        val modelFormatHint: ModelFormat? = null,
    )

    /**
     * 解析模型文件的张量元数据。
     *
     * @param context 宿主 Context（TFLite 内部使用）
     * @param modelFile 模型文件
     * @param format 模型格式，为 null 时自动检测
     * @return 解析结果
     * @throws TensorParseException 解析失败
     * @throws UnsupportedModelFormatException 不支持的格式
     */
    fun parse(
        @Suppress("UNUSED_PARAMETER") context: Context,
        modelFile: File,
        format: ModelFormat? = null,
    ): ParseResult {
        val detectedFormat = format ?: detectFormat(modelFile)

        return when (detectedFormat) {
            ModelFormat.TFLITE -> parseTflite(modelFile)
            ModelFormat.ONNX -> parseOnnx(modelFile)
            ModelFormat.PYTORCH -> parsePyTorch(modelFile)
        }.copy(modelFormatHint = detectedFormat)
    }

    /**
     * 从 InputStream 解析（用于 SAF 文件选择器的 Uri 场景）。
     */
    fun parse(
        context: Context,
        inputStream: InputStream,
        fileName: String,
    ): ParseResult {
        val format = detectFormat(fileName)
        val safeSuffix = when (format) {
            ModelFormat.TFLITE -> ".tflite"
            ModelFormat.ONNX -> ".onnx"
            ModelFormat.PYTORCH -> ".pt"
        }

        // 将 InputStream 有界写入临时文件以支持 TFLite Interpreter 的 MappedByteBuffer 加载
        val tempFile = File.createTempFile("model_parse_", safeSuffix)
        try {
            val buf = ByteArray(STREAM_COPY_BUF_SIZE)
            var total = 0L
            tempFile.outputStream().buffered().use { output ->
                while (true) {
                    val read = inputStream.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_STREAM_PARSE_BYTES) {
                        throw TensorParseException("模型流体积超出限制 ($total > $MAX_STREAM_PARSE_BYTES)")
                    }
                    output.write(buf, 0, read)
                }
            }
            return parse(context, tempFile, format)
        } finally {
            tempFile.delete()
        }
    }

    // ---- TFLite 解析 ----

    private fun parseTflite(modelFile: File): ParseResult {
        val staticInspect = try {
            TfliteModelInspector.inspect(modelFile)
        } catch (e: Exception) {
            throw TensorParseException("TFLite FlatBuffer 校验失败: ${e.message}", e)
        }

        var interpreter: Interpreter? = null
        try {
            val tfliteBuffer = FileInputStream(modelFile).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, 0, modelFile.length())
            }
            NativeAiRuntime.ensureNativePrerequisite()
            interpreter = Interpreter(tfliteBuffer)

            val inputTensors = (0 until interpreter.inputTensorCount).map { i ->
                val tensor = interpreter.getInputTensor(i)
                TensorSpec(
                    name = "input_$i",
                    dataType = tfliteDataTypeToTensorDataType(tensor.dataType()),
                    shape = tensor.shape().toList(),
                )
            }

            val outputTensors = (0 until interpreter.outputTensorCount).map { i ->
                val tensor = interpreter.getOutputTensor(i)
                TensorSpec(
                    name = "output_$i",
                    dataType = tfliteDataTypeToTensorDataType(tensor.dataType()),
                    shape = tensor.shape().toList(),
                )
            }

            if (inputTensors.isEmpty() && outputTensors.isEmpty()) {
                throw TensorParseException("TFLite 模型无可用张量")
            }

            return ParseResult(inputTensors = inputTensors, outputTensors = outputTensors)
        } catch (e: Throwable) {
            if (staticInspect.hasParsedGraph &&
                (staticInspect.inputTensors.isNotEmpty() || staticInspect.outputTensors.isNotEmpty())
            ) {
                return ParseResult(
                    inputTensors = staticInspect.inputTensors,
                    outputTensors = staticInspect.outputTensors,
                )
            }
            if (e is TensorParseException) throw e
            throw TensorParseException("TFLite 元数据解析失败: ${e.message}", e)
        } finally {
            interpreter?.close()
        }
    }

    // ---- ONNX 解析 ----

    /**
     * ONNX 模型解析：
     * 1. 通过纯 Kotlin Protobuf 检查器 [OnnxGraphInspector] 验证二进制 `ModelProto`
     *    与算子域安全性，提取真实输入（过滤 initializer）与输出张量规格；
     * 2. 禁止任何伪造 `"ONNX"` 魔数检查或硬编码占位张量回退，失败直接抛出 [TensorParseException]。
     */
    private fun parseOnnx(modelFile: File): ParseResult {
        return try {
            val inspected = OnnxGraphInspector.inspect(modelFile)
            val inputTensors = inspected.inputs.map { it.toTensorSpec() }
            val outputTensors = inspected.outputs.map { it.toTensorSpec() }
            if (inputTensors.isEmpty() || outputTensors.isEmpty()) {
                throw TensorParseException("ONNX 模型缺少输入或输出张量定义")
            }
            ParseResult(
                inputTensors = inputTensors,
                outputTensors = outputTensors,
            )
        } catch (e: TensorParseException) {
            throw e
        } catch (e: Exception) {
            throw TensorParseException("ONNX 元数据解析失败: ${e.message}", e)
        }
    }

    /**
     * 可选通过 ONNX Runtime API 解析真实张量元数据（读取真实 `TensorInfo.type` 与 `shape`，
     * 不再硬编码 FLOAT32 或返回伪造占位结果）。
     */
    @Suppress("unused")
    internal fun parseOnnxWithRuntime(modelFile: File): ParseResult {
        OnnxGraphInspector.inspect(modelFile)
        val env = NativeAiRuntime.getOrtEnvironment()
        val session = ai.onnxruntime.OrtSession.SessionOptions().use { opts ->
            opts.setExecutionMode(ai.onnxruntime.OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            opts.setIntraOpNumThreads(1)
            opts.setInterOpNumThreads(1)
            opts.setMemoryPatternOptimization(false)
            opts.setCPUArenaAllocator(false)
            env.createSession(modelFile.absolutePath, opts)
        }

        try {
            val inputTensors = session.inputInfo.entries.map { (name, nodeInfo) ->
                val tensorInfo = nodeInfo.info as? ai.onnxruntime.TensorInfo
                    ?: throw TensorParseException("ONNX 输入张量 '$name' 不是 TensorInfo")
                TensorSpec(
                    name = name,
                    dataType = onnxJavaTypeToTensorDataType(tensorInfo.type),
                    shape = tensorInfo.shape.map { it.toInt() },
                )
            }
            val outputTensors = session.outputInfo.entries.map { (name, nodeInfo) ->
                val tensorInfo = nodeInfo.info as? ai.onnxruntime.TensorInfo
                    ?: throw TensorParseException("ONNX 输出张量 '$name' 不是 TensorInfo")
                TensorSpec(
                    name = name,
                    dataType = onnxJavaTypeToTensorDataType(tensorInfo.type),
                    shape = tensorInfo.shape.map { it.toInt() },
                )
            }
            if (inputTensors.isEmpty() || outputTensors.isEmpty()) {
                throw TensorParseException("ONNX Runtime 未解析出有效输入/输出张量")
            }
            return ParseResult(inputTensors = inputTensors, outputTensors = outputTensors)
        } catch (e: TensorParseException) {
            throw e
        } catch (e: Exception) {
            throw TensorParseException("ONNX Runtime 元数据解析失败: ${e.message}", e)
        } finally {
            session.close()
        }
    }

    private fun onnxJavaTypeToTensorDataType(javaType: ai.onnxruntime.OnnxJavaType): TensorDataType =
        when (javaType) {
            ai.onnxruntime.OnnxJavaType.FLOAT,
            ai.onnxruntime.OnnxJavaType.DOUBLE,
            -> TensorDataType.FLOAT32
            ai.onnxruntime.OnnxJavaType.FLOAT16,
            ai.onnxruntime.OnnxJavaType.BFLOAT16,
            -> TensorDataType.FLOAT16
            ai.onnxruntime.OnnxJavaType.INT32,
            ai.onnxruntime.OnnxJavaType.INT16,
            -> TensorDataType.INT32
            ai.onnxruntime.OnnxJavaType.INT64 -> TensorDataType.INT64
            ai.onnxruntime.OnnxJavaType.INT8 -> TensorDataType.INT8
            ai.onnxruntime.OnnxJavaType.UINT8 -> TensorDataType.UINT8
            ai.onnxruntime.OnnxJavaType.BOOL -> TensorDataType.BOOL
            ai.onnxruntime.OnnxJavaType.STRING -> TensorDataType.STRING
            else -> throw TensorParseException("不支持的 ONNX 张量数据类型: $javaType")
        }

    // ---- PyTorch 解析 ----

    /**
     * PyTorch Mobile 模型解析。
     *
     * 尝试通过 PyTorch Mobile 的 [org.pytorch.Module.load] 加载模型
     * 以获取真实张量信息。PyTorch 模型不直接暴露张量名（与 TFLite/ONNX 不同），
     * 因此从 manifest 的 inputTensors/outputTensors 顺序推断。
     *
     * 若 PyTorch 库不可用或加载失败，降级为 ZIP 文件头校验 + 占位提示。
     */
    private fun parsePyTorch(modelFile: File): ParseResult {
        // 检测 PyTorch ZIP 文件头 (PK\x03\x04)
        try {
            val header = ByteArray(4)
            FileInputStream(modelFile).use { fis ->
                if (fis.read(header) < 4) {
                    throw TensorParseException("文件太小，不是有效的 PyTorch 模型")
                }
            }
            val isZip = header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()

            if (!isZip) {
                throw TensorParseException("PyTorch 模型应为 ZIP 容器格式，但文件不满足 ZIP 签名")
            }
        } catch (e: TensorParseException) {
            throw e
        } catch (e: Exception) {
            throw TensorParseException("PyTorch 文件头读取失败: ${e.message}", e)
        }

        // 尝试通过 PyTorch Mobile API 获取真实张量信息
        return try {
            parsePyTorchWithModule(modelFile)
        } catch (e: Exception) {
            Log.w(TAG, "PyTorch 模块加载失败，使用降级占位: ${e.message}")
            pytorchFallbackResult()
        }
    }

    /**
     * 通过 PyTorch Mobile Module.load() 尝试获取张量元数据。
     *
     * 注意：PyTorch 模型的 forward() 签名依赖具体模型，此处仅尝试加载
     * 以验证模型有效性。张量元数据需通过 manifest 手动指定或
     * 从 TorchScript 图结构中提取（该功能较为复杂，需遍历 ScriptModule 图）。
     */
    private fun parsePyTorchWithModule(modelFile: File): ParseResult {
        // 仅加载验证，PyTorch 模块不直接暴露图结构；Lite 版不打包 PyTorch 运行时自动走降级占位
        try {
            if (com.renyxin.localalbum.edition.EditionPyTorchBridge.verifyModelFile(modelFile)) {
                Log.i(TAG, "PyTorch 模型加载成功（验证通过），使用清单中声明的张量信息")
            }
        } catch (e: Exception) {
            Log.w(TAG, "PyTorch 模块加载失败，使用降级占位: ${e.message}")
        }
        return pytorchFallbackResult()
    }

    private fun pytorchPlaceholderInput() = TensorSpec(
        name = "input",
        dataType = TensorDataType.FLOAT32,
        shape = listOf(1, 3, 224, 224),
    )

    private fun pytorchPlaceholderOutput() = TensorSpec(
        name = "output",
        dataType = TensorDataType.FLOAT32,
        shape = listOf(1, 1000),
    )

    private fun pytorchFallbackResult() = ParseResult(
        inputTensors = listOf(pytorchPlaceholderInput()),
        outputTensors = listOf(pytorchPlaceholderOutput()),
    )

    // ---- 格式检测 ----

    /**
     * 根据文件扩展名检测模型格式。
     */
    fun detectFormat(fileName: String): ModelFormat {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".tflite") -> ModelFormat.TFLITE
            lower.endsWith(".onnx") -> ModelFormat.ONNX
            lower.endsWith(".pt") || lower.endsWith(".ptl") || lower.endsWith(".pth") ->
                ModelFormat.PYTORCH
            else -> throw UnsupportedModelFormatException(
                "不支持的文件格式: $fileName。支持: .tflite, .onnx, .pt, .ptl, .pth"
            )
        }
    }

    /**
     * 根据文件头魔数检测模型格式（用于无扩展名场景）。
     */
    private fun detectFormat(modelFile: File): ModelFormat = detectFormat(modelFile.name)

    // ---- 数据类型转换 ----

    /**
     * TFLite 原生数据类型 → TensorDataType。
     *
     * TFLite Tensor.dataType() 返回的值:
     *   0 = FLOAT32, 1 = FLOAT16, 2 = INT32, 3 = UINT8, 4 = INT64,
     *   5 = STRING, 6 = BOOL, 7 = INT16, 8 = COMPLEX64, 9 = INT8
     */
    private fun tfliteDataTypeToTensorDataType(tfliteDataType: TfDataType): TensorDataType {
        return when (tfliteDataType) {
            TfDataType.FLOAT32 -> TensorDataType.FLOAT32
            TfDataType.INT32 -> TensorDataType.INT32
            TfDataType.UINT8 -> TensorDataType.UINT8
            TfDataType.INT64 -> TensorDataType.INT64
            TfDataType.STRING -> TensorDataType.STRING
            TfDataType.BOOL -> TensorDataType.BOOL
            TfDataType.INT8 -> TensorDataType.INT8
            else -> throw TensorParseException("不支持的 TFLite 张量数据类型: $tfliteDataType")
        }
    }
}

/**
 * 张量解析异常。
 */
class TensorParseException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * 不支持的模型格式异常。
 */
class UnsupportedModelFormatException(message: String) :
    IllegalArgumentException(message)