package com.renyxin.localalbum.edition

import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import org.pytorch.IValue
import org.pytorch.Module
import org.pytorch.Tensor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Full 版 PyTorch Mobile 运行时桥接（Lite 版不打包 `pytorch_android_lite` 以大幅缩减体积）。 */
object EditionPyTorchBridge {
    interface LoadedModule {
        fun forward(
            inputs: Map<String, ByteBuffer>,
            inputTensors: List<PluginManifest.TensorSpec>,
            outputTensors: List<PluginManifest.TensorSpec>,
        ): Map<String, ByteBuffer>

        fun destroy()
    }

    fun load(modelFile: File): LoadedModule {
        NativeAiRuntime.ensureNativePrerequisite()
        val module = Module.load(modelFile.absolutePath)
        return object : LoadedModule {
            override fun forward(
                inputs: Map<String, ByteBuffer>,
                inputTensors: List<PluginManifest.TensorSpec>,
                outputTensors: List<PluginManifest.TensorSpec>,
            ): Map<String, ByteBuffer> {
                val inputIValues = Array<IValue>(inputTensors.size) { i ->
                    val spec = inputTensors[i]
                    val buffer = inputs[spec.name] ?: allocateBuffer(spec)
                    buffer.rewind()
                    IValue.from(bufferToTensor(buffer, spec))
                }
                val output = when (inputIValues.size) {
                    1 -> module.forward(inputIValues[0])
                    else -> module.forward(*inputIValues)
                }
                val result = mutableMapOf<String, ByteBuffer>()
                val outputTensor = output.toTensor()
                val outputBuffer = tensorToBuffer(outputTensor, outputTensors.firstOrNull())
                if (outputTensors.isNotEmpty()) {
                    result[outputTensors[0].name] = outputBuffer
                }
                return result
            }

            override fun destroy() {
                runCatching { module.destroy() }
            }
        }
    }

    fun verifyModelFile(modelFile: File): Boolean {
        NativeAiRuntime.ensureNativePrerequisite()
        val loaded = Module.load(modelFile.absolutePath)
        runCatching { loaded.destroy() }
        return true
    }

    private fun bufferToTensor(buffer: ByteBuffer, spec: PluginManifest.TensorSpec): Tensor {
        buffer.rewind()
        val shape = spec.shape.map { it.toLong() }.toLongArray()
        return when (spec.dataType) {
            PluginManifest.TensorDataType.FLOAT32,
            PluginManifest.TensorDataType.FLOAT16 -> {
                val floatArray = FloatArray(spec.elementCount)
                buffer.asFloatBuffer().get(floatArray)
                Tensor.fromBlob(floatArray, shape)
            }
            PluginManifest.TensorDataType.INT32,
            PluginManifest.TensorDataType.INT64 -> {
                val longArray = LongArray(spec.elementCount)
                buffer.asLongBuffer().get(longArray)
                Tensor.fromBlob(longArray, shape)
            }
            else -> throw IllegalArgumentException("PyTorch 不支持数据类型: ${spec.dataType}")
        }
    }

    private fun tensorToBuffer(tensor: Tensor, spec: PluginManifest.TensorSpec?): ByteBuffer {
        val dataType = spec?.dataType ?: PluginManifest.TensorDataType.FLOAT32
        val elementCount = spec?.elementCount ?: tensor.dataAsFloatArray.size
        return when (dataType) {
            PluginManifest.TensorDataType.FLOAT32,
            PluginManifest.TensorDataType.FLOAT16 -> {
                val floatArray = tensor.dataAsFloatArray
                val buffer = ByteBuffer.allocateDirect(elementCount * 4)
                    .order(ByteOrder.nativeOrder())
                buffer.asFloatBuffer().put(floatArray, 0, minOf(elementCount, floatArray.size))
                buffer
            }
            PluginManifest.TensorDataType.INT32,
            PluginManifest.TensorDataType.INT64 -> {
                val longArray = tensor.dataAsLongArray
                val buffer = ByteBuffer.allocateDirect(elementCount * 8)
                    .order(ByteOrder.nativeOrder())
                buffer.asLongBuffer().put(longArray, 0, minOf(elementCount, longArray.size))
                buffer
            }
            else -> ByteBuffer.allocateDirect(0)
        }
    }

    private fun allocateBuffer(spec: PluginManifest.TensorSpec): ByteBuffer {
        val bytesPerElement = when (spec.dataType) {
            PluginManifest.TensorDataType.FLOAT32 -> 4
            PluginManifest.TensorDataType.FLOAT16 -> 2
            PluginManifest.TensorDataType.INT32 -> 4
            PluginManifest.TensorDataType.INT64 -> 8
            else -> 1
        }
        return ByteBuffer.allocateDirect(spec.elementCount * bytesPerElement)
            .order(ByteOrder.nativeOrder())
    }
}
