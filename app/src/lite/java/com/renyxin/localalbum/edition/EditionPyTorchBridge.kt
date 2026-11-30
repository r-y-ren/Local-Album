package com.renyxin.localalbum.edition

import com.renyxin.localalbum.core.plugin.PluginManifest
import java.io.File
import java.nio.ByteBuffer

/** Lite 版未打包 `pytorch_android_lite`（节省约 20~40MB 原生库体积），提供编译期安全占位。 */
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
        throw UnsupportedOperationException("Lite 版未内置 PyTorch Mobile 运行时，请使用 Full 版加载 ${modelFile.name}")
    }

    fun verifyModelFile(modelFile: File): Boolean = false
}
