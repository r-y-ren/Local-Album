package com.renyxin.localalbum.core.storage

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.SimpleCache
import java.io.File
import java.util.TreeSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Thread-safe LRU [CacheEvictor] whose byte ceiling can be updated live when the user changes
 * total cache cap, ratios, or when `StatFs` free-space protection tightens.
 */
@UnstableApi
class DynamicBudgetLruEvictor(
    initialMaxBytes: Long = DEFAULT_INITIAL_MAX_BYTES,
) : CacheEvictor {

    @Volatile
    private var maxBytes: Long = initialMaxBytes.coerceAtLeast(0L)
    private var currentSize: Long = 0L

    private val leastRecentlyUsed = TreeSet<CacheSpan> { lhs, rhs ->
        val dt = lhs.lastTouchTimestamp.compareTo(rhs.lastTouchTimestamp)
        if (dt != 0) dt else lhs.compareTo(rhs)
    }

    private val lock = Any()

    fun currentMaxBytes(): Long = maxBytes

    fun updateMaxBytes(cache: Cache, newMaxBytes: Long) {
        val target = newMaxBytes.coerceAtLeast(0L)
        maxBytes = target
        // Lock ordering invariant: NEVER hold `evictor.lock` while calling `cache.removeSpan(...)`,
        // because SimpleCache holds its own monitor before calling `onSpanAdded`/`onSpanRemoved`.
        val maxIterations = synchronized(lock) { leastRecentlyUsed.size } + 16
        var iterations = 0
        while (iterations++ < maxIterations) {
            val oldest = synchronized(lock) {
                if (currentSize <= maxBytes || leastRecentlyUsed.isEmpty()) null else leastRecentlyUsed.first()
            } ?: break
            try {
                cache.removeSpan(oldest)
            } catch (_: Throwable) {
                // Guard against concurrent deletion errors; drop local tracking below.
            }
            synchronized(lock) {
                if (leastRecentlyUsed.remove(oldest)) {
                    currentSize = (currentSize - oldest.length).coerceAtLeast(0L)
                }
            }
        }
    }

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() = Unit

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) {
            synchronized(lock) {
                evictCacheLocked(cache, requiredSpace = length)
            }
        }
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        synchronized(lock) {
            leastRecentlyUsed.add(span)
            currentSize += span.length
            evictCacheLocked(cache, requiredSpace = 0L)
        }
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        synchronized(lock) {
            if (leastRecentlyUsed.remove(span)) {
                currentSize = (currentSize - span.length).coerceAtLeast(0L)
            }
        }
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        synchronized(lock) {
            onSpanRemoved(cache, oldSpan)
            onSpanAdded(cache, newSpan)
        }
    }

    private fun evictCacheLocked(cache: Cache, requiredSpace: Long) {
        val limit = maxBytes
        while (currentSize + requiredSpace > limit && leastRecentlyUsed.isNotEmpty()) {
            val oldest = leastRecentlyUsed.first() ?: break
            try {
                cache.removeSpan(oldest)
            } catch (_: Throwable) {
                // Guard against concurrent deletion errors; drop local tracking to avoid spin loop.
                leastRecentlyUsed.remove(oldest)
                currentSize = (currentSize - oldest.length).coerceAtLeast(0L)
            }
        }
    }

    companion object {
        const val DEFAULT_INITIAL_MAX_BYTES: Long = 3L * 1024L * 1024L * 1024L
    }
}

/**
 * Way 3 persistent video block cache powered by Media3 [SimpleCache] under
 * `filesDir/remote_cache/video/` with `2 MiB` fragments, live-resizable LRU budget,
 * and header/trailing-`moov` prefetching.
 */
@UnstableApi
class RemoteVideoCache(
    context: Context,
    val videoCacheDir: File,
    initialMaxBytes: Long = DynamicBudgetLruEvictor.DEFAULT_INITIAL_MAX_BYTES,
) : VideoCacheBridge {

    private val databaseProvider = StandaloneDatabaseProvider(context.applicationContext)
    internal val evictor = DynamicBudgetLruEvictor(initialMaxBytes)
    private val simpleCache: SimpleCache by lazy {
        videoCacheDir.mkdirs()
        SimpleCache(videoCacheDir, evictor, databaseProvider)
    }

    fun createCacheDataSourceFactory(
        backendRegistry: StorageBackendRegistry,
        upstreamPriority: SmbIoPriority = SmbIoPriority.INTERACTIVE,
    ): DataSource.Factory =
        CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(
                SeekableStorageDataSource.Factory(backendRegistry, priority = upstreamPriority),
            )
            .setCacheReadDataSourceFactory(FileDataSource.Factory())
            .setCacheWriteDataSinkFactory(
                CacheDataSink.Factory()
                    .setCache(simpleCache)
                    .setFragmentSize(FRAGMENT_SIZE_BYTES),
            )
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    override fun usedBytes(): Long = runCatching { simpleCache.cacheSpace }.getOrDefault(0L)

    override fun updateBudget(maxBytes: Long) {
        runCatching { evictor.updateMaxBytes(simpleCache, maxBytes) }
    }

    override fun evictLibrary(libraryId: String) {
        val prefix = "${MediaLocator.EXT_SCHEME}$libraryId/"
        runCatching {
            simpleCache.keys
                .filter { it.startsWith(prefix) }
                .forEach { key -> runCatching { simpleCache.removeResource(key) } }
        }
    }

    override fun evictAll() {
        runCatching {
            simpleCache.keys.toList().forEach { key ->
                runCatching { simpleCache.removeResource(key) }
            }
        }
    }

    override fun removeResources(extPaths: Collection<String>) {
        if (extPaths.isEmpty()) return
        runCatching {
            extPaths.forEach { path -> runCatching { simpleCache.removeResource(path) } }
        }
    }

    fun getCachedBytes(extPath: String, expectedLength: Long = C.LENGTH_UNSET.toLong()): Long =
        runCatching {
            val length = if (expectedLength > 0L) expectedLength else Long.MAX_VALUE
            simpleCache.getCachedBytes(extPath, 0L, length).coerceAtLeast(0L)
        }.getOrDefault(0L)

    /**
     * Prefetches the leading `2 MiB` and (for files larger than `3 MiB`) trailing `512 KiB`
     * for MP4/MOV trailing-`moov` atoms under [SmbIoPriority.PREFETCH].
     */
    suspend fun prefetchHeader(
        extPath: String,
        fileSize: Long,
        backendRegistry: StorageBackendRegistry,
    ) = withContext(Dispatchers.IO + SmbPriorityContext(SmbIoPriority.PREFETCH)) {
        if (backendRegistry.getForExternalPath(extPath) == null) return@withContext
        val uri = runCatching { SeekableStorageDataSource.toMedia3Uri(extPath) }.getOrNull()
            ?: return@withContext
        val dataSource = (createCacheDataSourceFactory(backendRegistry, upstreamPriority = SmbIoPriority.PREFETCH) as CacheDataSource.Factory)
            .createDataSource()
        val headLen = if (fileSize > 0L) minOf(PREFETCH_HEAD_BYTES, fileSize) else PREFETCH_HEAD_BYTES
        runCatching {
            val headSpec = DataSpec.Builder()
                .setUri(uri)
                .setKey(extPath)
                .setPosition(0L)
                .setLength(headLen)
                .build()
            CacheWriter(dataSource, headSpec, ByteArray(PREFETCH_BUFFER_BYTES), null).cache()
        }
        if (fileSize > PREFETCH_TAIL_THRESHOLD_BYTES) {
            runCatching {
                val tailPos = (fileSize - PREFETCH_TAIL_BYTES).coerceAtLeast(0L)
                val tailSpec = DataSpec.Builder()
                    .setUri(uri)
                    .setKey(extPath)
                    .setPosition(tailPos)
                    .setLength(fileSize - tailPos)
                    .build()
                CacheWriter(dataSource, tailSpec, ByteArray(PREFETCH_BUFFER_BYTES), null).cache()
            }
        }
    }

    fun release() {
        runCatching { simpleCache.release() }
    }

    companion object {
        const val FRAGMENT_SIZE_BYTES: Long = 2L * 1024L * 1024L // 2 MiB
        const val PREFETCH_HEAD_BYTES: Long = 2L * 1024L * 1024L // 2 MiB
        const val PREFETCH_TAIL_BYTES: Long = 512L * 1024L // 512 KiB
        const val PREFETCH_TAIL_THRESHOLD_BYTES: Long = 3L * 1024L * 1024L // 3 MiB
        private const val PREFETCH_BUFFER_BYTES: Int = 64 * 1024
    }
}
