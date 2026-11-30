package com.renyxin.localalbum.core.plugin.runtime

import android.content.Context
import android.util.Log
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.edition.EditionPyTorchBridge
import java.io.File
import java.nio.ByteBuffer

/**
 * PyTorch Mobile 模型运行时（Phase 2.3）。
 *
 * 经 [EditionPyTorchBridge] 封装底层 PyTorch Mobile 模块：
 * - Full 版内置 `pytorch-android-lite`，支持加载与推理 `.ptl` 扩展插件模型；
 * - Lite 版不打包 PyTorch 原生 `.so`（节省 ~20~40MB APK 体积），调用时明确返回不支持提示。
 */
class PyTorchModelRuntime : ModelRuntime {

    companion object {
        private const val TAG = "PyTorchModelRuntime"
    }

    private var module: EditionPyTorchBridge.LoadedModule? = null
    private var inputTensors: List<PluginManifest.TensorSpec> = emptyList()
    private var outputTensors: List<PluginManifest.TensorSpec> = emptyList()
    private var ready = false

    override suspend fun initialize(context: Context, modelFile: File, manifest: PluginManifest) {
        inputTensors = manifest.inputTensors
        outputTensors = manifest.outputTensors

        module = EditionPyTorchBridge.load(modelFile)
        ready = true
        Log.i(TAG, "PyTorch 模型加载完成: ${modelFile.name}")
    }

    override fun isReady(): Boolean = ready && module != null

    override suspend fun invoke(inputs: Map<String, ByteBuffer>): Map<String, ByteBuffer> {
        val mod = module ?: throw IllegalStateException("PyTorch 运行时未初始化")
        return mod.forward(inputs, inputTensors, outputTensors)
    }

    override fun getInputTensors(): List<PluginManifest.TensorSpec> = inputTensors

    override fun getOutputTensors(): List<PluginManifest.TensorSpec> = outputTensors

    override fun close() {
        module?.destroy()
        module = null
        ready = false
    }
}
