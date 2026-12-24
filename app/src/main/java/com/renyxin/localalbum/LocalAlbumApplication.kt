package com.renyxin.localalbum

import android.app.Activity
import android.app.Application
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.DecodeResult
import coil.decode.Decoder
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.fetch.SourceResult
import coil.memory.MemoryCache
import coil.request.Options
import coil.size.Dimension
import com.renyxin.localalbum.data.source.MediaSource
import java.io.File

class LocalAlbumApplication : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer

    // P1-2: 追踪 Activity 数量，当所有 Activity 销毁时释放资源
    // onTerminate() 在真机上不会回调，改用 ActivityLifecycleCallbacks
    private var activityCount = 0

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    // 为网格缩略图分配 25% 进程堆内存缓存，显著减少回滑重解码
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "coil_image_cache"))
                    .maxSizeBytes(256L * 1024L * 1024L)
                    .build()
            }
            // 本地网格缩略图默认优先 RGB_565（像素内存减半）；查看器大图与分块渲染自动保留原精度
            .allowRgb565(true)
            .respectCacheHeaders(false)
            .components {
                add(com.renyxin.localalbum.core.storage.PortableMediaKeyer())
                add(
                    com.renyxin.localalbum.core.storage.PortableMediaCoilFetcher.Factory(
                        context = this@LocalAlbumApplication,
                        backendRegistryProvider = { container.storageBackendRegistry },
                        enableDiskCache = true,
                        mediaKeyLookup = { path -> container.database.mediaDao().getMediaKeyByFilePath(path) },
                        remoteCacheManagerProvider = { container.remoteCacheManager },
                        thumbPackStoreProvider = { container.thumbPackStore },
                    ),
                )
                add(VideoFrameDecoder.Factory())
                add(ImageDecoderFallbackDecoderFactory())
            }
            .build()
    }

    /**
     * Coil 2.7.0 默认仅用 BitmapFactoryDecoder；针对 AVIF / 10-bit HEIC / DNG / 16-bit PNG 等
     * BitmapFactory 连边界都读不出的静态图格式，透明回退到平台 ImageDecoder，避免原图回退变纯灰。
     */
    private class ImageDecoderFallbackDecoderFactory : Decoder.Factory {
        override fun create(
            result: SourceResult,
            options: Options,
            imageLoader: ImageLoader,
        ): Decoder? {
            if (result.mimeType?.startsWith("video/") == true) return null
            val file = result.source.fileOrNull()?.toFile() ?: return null
            if (!file.isFile) return null
            if (file.extension.lowercase() in MediaSource.VIDEO_EXTS) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) return null
            return Decoder {
                val targetW = (options.size.width as? Dimension.Pixels)?.px
                val targetH = (options.size.height as? Dimension.Pixels)?.px
                var sampled = false
                val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val srcW = info.size.width
                    val srcH = info.size.height
                    if (srcW > 0 && srcH > 0 && (targetW != null || targetH != null)) {
                        val maxW = targetW ?: srcW
                        val maxH = targetH ?: srcH
                        var sample = 1
                        while (srcW / (sample * 2) >= maxW && srcH / (sample * 2) >= maxH) {
                            sample *= 2
                        }
                        if (sample > 1) {
                            sampled = true
                            decoder.setTargetSampleSize(sample)
                        }
                    }
                }
                DecodeResult(
                    drawable = BitmapDrawable(options.context.resources, bitmap),
                    isSampled = sampled,
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 及早绑定 PowerManager 温控采样，确保任意入口触发分析都具备真实温控保护。
        com.renyxin.localalbum.core.concurrent.ThermalGuard.bindContext(this)
        // Native AI runtimes are deliberately absent from cold start. ONNX loads the emutls shim
        // immediately before its first session, while interactive face swap acquires the shared
        // resource lane before loading shim -> OpenCV and its model sessions.
        container = AppContainer(this)
        // Phase 1: 核心扫描与后台增强使用独立通知渠道（轻量系统注册）。
        com.renyxin.localalbum.data.worker.ScanServiceController.ensureChannels(this)
        // 注册 MediaStore ContentObserver，监听图片/视频变更并触发防抖增量扫描
        container.registerContentObserver()
        // 在主线程注册 ProcessLifecycleOwner / Wi-Fi / USB 外置库挂载监听（零阻塞、零原生 AI 初始化）
        container.startVolumeMountMonitoring()
        // 将 WorkManager 清理/调度、恢复扫描队列、插件加载与一次性 FTS 升级回填移至后台 IO 协程，
        // 避免阻塞首帧冷启动。
        container.runPostCreateStartup()

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {
                if (activityCount == 0) {
                    // App 从后台回到前台，重新注册 Observer
                    container.registerContentObserver()
                    // Phase 2: 补偿后台期间遗漏的 MediaStore 变更（30s 节流）
                    container.maybeRescanOnForeground()
                }
                activityCount++
            }
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {
                activityCount--
                if (activityCount == 0) {
                    // 修复：所有 Activity 已停止时仅注销 ContentObserver，不再 shutdown 整个容器。
                    // 原实现调用 container.shutdown() 会取消 appScope 并 dispose AlbumRepository，
                    // 导致返回前台后 rescan 在已取消的 scope 上静默失败、加载链路永久断裂。
                    // 容器资源生命周期应与进程绑定，由系统回收。
                    container.unregisterContentObserver()
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            runCatching { coil.Coil.imageLoader(this).memoryCache?.clear() }
        } else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            runCatching { coil.Coil.imageLoader(this).memoryCache?.trimMemory(level) }
        }
        if (::container.isInitialized) {
            container.onTrimMemory(level)
        }
    }
}
