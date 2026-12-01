package com.renyxin.localalbum.core.concurrent

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File

/**
 * ONNX 图优化产物磁盘缓存。
 *
 * 首次加载某个模型并执行 `ALL_OPT` 时，通过 `setOptimizedModelFilePath` 将优化后的计算图
 * 持久化到 `codeCacheDir/ort_opt/`；后续进程重启或模型重载时直接加载缓存图（`NO_OPT`），
 * 省去几百 MB 大模型反复执行图优化的 CPU 与耗电开销。缓存文件损坏或版本变化时自动清理回退。
 */
object OnnxOptimizationCache {
    private const val TAG = "OnnxOptCache"
    private const val CACHE_DIR_NAME = "ort_opt"
    /** 优化缓存格式版本；升级 ONNX Runtime 或修改优化策略时递增以自动失效旧缓存。 */
    private const val CACHE_SCHEMA_VERSION = 1

    fun optimizedCacheFile(
        context: Context,
        cacheKey: String,
        sourceFile: File,
    ): File {
        val dir = File(context.codeCacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val safeKey = cacheKey.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val fingerprint = "${sourceFile.length()}_${sourceFile.lastModified()}"
        return File(dir, "v${CACHE_SCHEMA_VERSION}_${safeKey}_${fingerprint}.onnx")
    }

    /**
     * 使用图优化缓存创建 [OrtSession]。
     *
     * - 缓存命中：以 `OptLevel.NO_OPT` 直接加载已优化图，失败则删除坏缓存回退源模型；
     * - 缓存未命中：以 `OptLevel.ALL_OPT` 加载源模型并将优化图落盘供下次复用。
     *
     * @param optionsBuilder 构造除 optLevel / optimizedModelFilePath 外的其他 SessionOptions
     */
    fun createCachedSession(
        context: Context,
        env: OrtEnvironment,
        cacheKey: String,
        sourcePath: String,
        optionsBuilder: (optLevel: OrtSession.SessionOptions.OptLevel, optimizedOutPath: String?) -> OrtSession.SessionOptions,
    ): OrtSession {
        val sourceFile = File(sourcePath)
        val cachedFile = runCatching { optimizedCacheFile(context, cacheKey, sourceFile) }.getOrNull()

        if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0L) {
            try {
                val session = optionsBuilder(OrtSession.SessionOptions.OptLevel.NO_OPT, null).use { opts ->
                    env.createSession(cachedFile.absolutePath, opts)
                }
                Log.d(TAG, "命中 ONNX 优化图缓存: $cacheKey (${cachedFile.length() / 1024}KB)")
                return session
            } catch (error: Throwable) {
                Log.w(TAG, "ONNX 优化图缓存加载失败，清理并回退原模型: $cacheKey", error)
                runCatching { cachedFile.delete() }
            }
        }

        // 清理同前缀的过期缓存，避免模型更新后残留孤儿文件
        cachedFile?.let { pruneStaleSiblings(it, cacheKey) }

        val outPath = cachedFile?.absolutePath
        return try {
            optionsBuilder(OrtSession.SessionOptions.OptLevel.ALL_OPT, outPath).use { opts ->
                env.createSession(sourcePath, opts)
            }
        } catch (error: Throwable) {
            if (outPath != null) {
                runCatching { File(outPath).delete() }
                // 少数设备/算子在导出优化图时可能抛错，回退为不落盘的普通 ALL_OPT
                Log.w(TAG, "写入 ONNX 优化图缓存失败，回退普通加载: $cacheKey", error)
                optionsBuilder(OrtSession.SessionOptions.OptLevel.ALL_OPT, null).use { fallbackOpts ->
                    env.createSession(sourcePath, fallbackOpts)
                }
            } else {
                throw error
            }
        }
    }

    private fun pruneStaleSiblings(currentFile: File, cacheKey: String) {
        val safeKey = cacheKey.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val parent = currentFile.parentFile ?: return
        parent.listFiles { file ->
            file.isFile &&
                file.name != currentFile.name &&
                file.name.contains("_${safeKey}_")
        }?.forEach { stale -> runCatching { stale.delete() } }
    }
}
