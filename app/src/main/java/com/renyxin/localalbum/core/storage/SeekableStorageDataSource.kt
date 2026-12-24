package com.renyxin.localalbum.core.storage

import android.media.MediaDataSource
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val SEEKABLE_BLOCK_SIZE: Int = 524_288 // 512 KiB
private const val SEEKABLE_MAX_CACHED_BLOCKS: Int = 8 // 4 MiB total LRU
private const val SEEKABLE_STRIDE_PREFETCH_BLOCKS: Int = 2

/**
 * Media3 [DataSource] reading `ext://<libraryId>/<relPath>` via [StorageBackend.openRandomAccess]
 * with a `256 KiB` block buffer and `4 × 256 KiB = 1 MiB` per-stream LRU read-ahead cache.
 *
 * Supports arbitrary random seek (`DataSpec.position`), [C.LENGTH_UNSET] stream lengths,
 * percent-encoded `#`/`?`/`%` URIs via [toMedia3Uri] + [DataSpec.key], and guaranteed
 * `try/finally` reader cleanup on [close] even on seek cancellation.
 */
@UnstableApi
open class SeekableStorageDataSource(
    private val backendRegistry: StorageBackendRegistry,
    isNetwork: Boolean = true,
    private val priority: SmbIoPriority = SmbIoPriority.INTERACTIVE,
) : BaseDataSource(isNetwork) {

    @Volatile
    private var reader: SeekableMediaReader? = null
    private var currentUri: Uri? = null
    private var position: Long = 0L
    private var bytesRemaining: Long = 0L
    private var totalLength: Long = C.LENGTH_UNSET.toLong()
    private var requestEndExclusive: Long = Long.MAX_VALUE
    @Volatile
    private var opened: Boolean = false

    private val readerLock = ReentrantLock()
    private val cacheLock = Any()
    @Volatile
    private var prefetchScope: CoroutineScope? = null
    @Volatile
    private var prefetchJob: Job? = null
    @Volatile
    private var lastRequestedBlockIndex: Long = -2L

    private val blockCache = object : LinkedHashMap<Long, ByteArray>(
        MAX_CACHED_BLOCKS + 1,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
            size > MAX_CACHED_BLOCKS
    }

    internal val cachedBlockCount: Int
        get() = synchronized(cacheLock) { blockCache.size }

    override fun open(dataSpec: DataSpec): Long {
        if (opened || reader != null) {
            close()
        }
        val extPath = fromDataSpec(dataSpec)
            ?: throw IOException("Not an external media DataSpec: ${dataSpec.uri}")
        val (backend, relPath) = backendRegistry.getForExternalPath(extPath)
            ?: run {
                val parts = MediaLocator.parseExternalPath(extPath)
                if (parts != null) {
                    throw RemoteMediaOfflineUncachedException(extPath, parts.libraryId, "video")
                }
                throw IOException("StorageBackend unavailable for $extPath")
            }

        currentUri = dataSpec.uri
        transferInitializing(dataSpec)

        val openedReader = try {
            runBlocking(SmbPriorityContext(priority)) { backend.openRandomAccess(relPath) }
        } catch (error: Throwable) {
            throw (error as? IOException) ?: IOException("Failed to open random access: $extPath", error)
        }

        return try {
            val totalLen = openedReader.length
            val startPos = dataSpec.position
            if (startPos < 0L) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            if (totalLen >= 0L && startPos > totalLen) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }

            reader = openedReader
            totalLength = totalLen
            position = startPos
            bytesRemaining = when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                totalLen >= 0L -> (totalLen - startPos).coerceAtLeast(0L)
                else -> C.LENGTH_UNSET.toLong()
            }
            requestEndExclusive = when {
                dataSpec.length != C.LENGTH_UNSET.toLong() && totalLen >= 0L ->
                    minOf(totalLen, startPos + dataSpec.length)
                dataSpec.length != C.LENGTH_UNSET.toLong() -> startPos + dataSpec.length
                totalLen >= 0L -> totalLen
                else -> Long.MAX_VALUE
            }
            prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + SmbPriorityContext(priority))
            opened = true
            transferStarted(dataSpec)
            bytesRemaining
        } catch (error: Throwable) {
            runCatching { openedReader.close() }
            reader = null
            currentUri = null
            opened = false
            lastRequestedBlockIndex = -2L
            synchronized(cacheLock) { blockCache.clear() }
            throw error
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val activeReader = reader ?: return C.RESULT_END_OF_INPUT

        val maxToRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }
        if (maxToRead <= 0) return C.RESULT_END_OF_INPUT

        val blockIndex = position / BLOCK_SIZE
        val blockOffset = (position % BLOCK_SIZE).toInt()
        val block = try {
            getOrReadBlock(activeReader, blockIndex).also {
                val isSequential = blockIndex == lastRequestedBlockIndex + 1L
                lastRequestedBlockIndex = blockIndex
                if (isSequential) {
                    scheduleStridePrefetch(activeReader, blockIndex + 1L)
                }
            }
        } catch (io: IOException) {
            throw io
        } catch (rt: RuntimeException) {
            throw IOException("Storage read failed at position=$position", rt)
        }
        if (blockOffset >= block.size) {
            return C.RESULT_END_OF_INPUT
        }

        val toCopy = minOf(maxToRead, block.size - blockOffset)
        System.arraycopy(block, blockOffset, buffer, offset, toCopy)
        position += toCopy
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= toCopy
        }
        bytesTransferred(toCopy)
        return toCopy
    }

    private fun getOrReadBlock(activeReader: SeekableMediaReader, blockIndex: Long): ByteArray {
        synchronized(cacheLock) { blockCache[blockIndex]?.let { return it } }
        return readerLock.withLock {
            synchronized(cacheLock) { blockCache[blockIndex]?.let { return it } }
            val blockStart = blockIndex * BLOCK_SIZE
            val targetLen = if (totalLength >= 0L) {
                minOf(BLOCK_SIZE.toLong(), (totalLength - blockStart).coerceAtLeast(0L)).toInt()
            } else {
                BLOCK_SIZE
            }
            if (targetLen <= 0) {
                return@withLock ByteArray(0)
            }
            val buf = ByteArray(targetLen)
            var filled = 0
            while (filled < targetLen) {
                val n = activeReader.readAt(blockStart + filled, buf, filled, targetLen - filled)
                if (n <= 0) break
                filled += n
            }
            val result = if (filled == buf.size) buf else buf.copyOf(filled)
            if (result.isNotEmpty()) {
                synchronized(cacheLock) { blockCache[blockIndex] = result }
            }
            result
        }
    }

    private fun scheduleStridePrefetch(activeReader: SeekableMediaReader, startBlock: Long) {
        if (prefetchJob?.isActive == true) return
        val scope = prefetchScope ?: return
        val maxBlockExclusive = if (requestEndExclusive < Long.MAX_VALUE) {
            ((requestEndExclusive + BLOCK_SIZE - 1L) / BLOCK_SIZE)
        } else {
            Long.MAX_VALUE
        }
        if (startBlock >= maxBlockExclusive) return
        prefetchJob = scope.launch {
            for (offset in 0 until SEEKABLE_STRIDE_PREFETCH_BLOCKS) {
                val targetBlock = startBlock + offset
                if (targetBlock >= maxBlockExclusive) break
                if (reader !== activeReader || !opened) break
                val alreadyCached = synchronized(cacheLock) { blockCache.containsKey(targetBlock) }
                if (alreadyCached) continue
                runCatching { getOrReadBlock(activeReader, targetBlock) }.onFailure { return@launch }
            }
        }
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        val wasOpened = opened
        opened = false
        val jobToCancel = prefetchJob
        prefetchJob = null
        jobToCancel?.cancel()
        val scopeToCancel = prefetchScope
        prefetchScope = null
        scopeToCancel?.cancel()
        val activeReader = reader
        reader = null
        lastRequestedBlockIndex = -2L
        requestEndExclusive = Long.MAX_VALUE
        synchronized(cacheLock) { blockCache.clear() }
        currentUri = null
        if (activeReader != null) {
            val acquired = runCatching { readerLock.tryLock(CLOSE_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                .getOrDefault(false)
            if (acquired) {
                try {
                    runCatching { activeReader.close() }
                } finally {
                    readerLock.unlock()
                }
            } else {
                // Background prefetch SMB read is currently holding readerLock; close asynchronously
                // so ExoPlayer seek/teardown never stalls up to the full SMB read timeout.
                asyncCloseScope.launch {
                    readerLock.withLock {
                        runCatching { activeReader.close() }
                    }
                }
            }
        }
        if (wasOpened) {
            transferEnded()
        }
    }

    class Factory(
        private val backendRegistry: StorageBackendRegistry,
        private val fallbackFactory: DataSource.Factory? = null,
        private val priority: SmbIoPriority = SmbIoPriority.INTERACTIVE,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            RoutingStorageDataSource(backendRegistry, fallbackFactory, priority)
    }

    private class RoutingStorageDataSource(
        private val backendRegistry: StorageBackendRegistry,
        private val fallbackFactory: DataSource.Factory?,
        private val priority: SmbIoPriority,
    ) : DataSource {
        private val transferListeners = ArrayList<TransferListener>()
        private var delegate: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            transferListeners += transferListener
            delegate?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            delegate?.let { runCatching { it.close() } }
            val extPath = fromDataSpec(dataSpec)
            val chosen: DataSource = if (extPath != null) {
                val backend = backendRegistry.getForExternalPath(extPath)?.first
                when (backend?.channel) {
                    StorageChannel.SMB -> SmbSeekableDataSource(backendRegistry, priority = priority)
                    StorageChannel.SAF -> SafSeekableDataSource(backendRegistry, priority = priority)
                    else -> SeekableStorageDataSource(backendRegistry, isNetwork = false, priority = priority)
                }
            } else {
                fallbackFactory?.createDataSource()
                    ?: throw IOException("No fallback DataSource for URI: ${dataSpec.uri}")
            }
            transferListeners.forEach { chosen.addTransferListener(it) }
            delegate = chosen
            return chosen.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

        override fun getUri(): Uri? = delegate?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            delegate?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                delegate?.close()
            } finally {
                delegate = null
            }
        }
    }

    companion object {
        const val BLOCK_SIZE: Int = SEEKABLE_BLOCK_SIZE
        const val MAX_CACHED_BLOCKS: Int = SEEKABLE_MAX_CACHED_BLOCKS
        private const val CLOSE_LOCK_TIMEOUT_MS: Long = 50L
        private val asyncCloseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun toMedia3Uri(extPath: String): Uri {
            val parts = MediaLocator.parseExternalPath(extPath)
                ?: throw IllegalArgumentException("Invalid external path: $extPath")
            val builder = Uri.Builder()
                .scheme("ext")
                .authority(parts.libraryId)
            for (segment in parts.relativePath.split('/')) {
                builder.appendPath(segment)
            }
            return builder.build()
        }

        fun fromDataSpec(dataSpec: DataSpec): String? {
            val key = dataSpec.key?.takeIf { MediaLocator.isExternalPath(it) }
            if (key != null && MediaLocator.parseExternalPath(key) != null) {
                return key
            }
            val uri = dataSpec.uri
            if (uri.scheme != "ext") return null
            val libraryId = uri.authority ?: return null
            val segments = uri.pathSegments.takeIf { it.isNotEmpty() }
                ?: uri.path?.removePrefix("/")?.split('/')?.filter { it.isNotEmpty() }
                ?: return null
            if (segments.isEmpty()) return null
            val relPath = segments.joinToString("/")
            return runCatching { MediaLocator.toExternalPath(libraryId, relPath) }.getOrNull()
        }
    }
}

@UnstableApi
class SmbSeekableDataSource(
    backendRegistry: StorageBackendRegistry,
    priority: SmbIoPriority = SmbIoPriority.INTERACTIVE,
) : SeekableStorageDataSource(backendRegistry, isNetwork = true, priority = priority)

@UnstableApi
class SafSeekableDataSource(
    backendRegistry: StorageBackendRegistry,
    priority: SmbIoPriority = SmbIoPriority.INTERACTIVE,
) : SeekableStorageDataSource(backendRegistry, isNetwork = false, priority = priority)

/**
 * [android.media.MediaDataSource] backed by [SeekableMediaReader] with the same
 * `256 KiB × 4` block LRU cache, enabling `MediaMetadataRetriever` frame/poster
 * extraction over SMB/SAF without downloading the full video file.
 */
class StorageMediaDataSource(
    private val reader: SeekableMediaReader,
) : MediaDataSource() {

    private val lock = Any()
    private val blockCache = object : LinkedHashMap<Long, ByteArray>(
        SEEKABLE_MAX_CACHED_BLOCKS + 1,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
            size > SEEKABLE_MAX_CACHED_BLOCKS
    }

    override fun getSize(): Long = reader.length

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0L) return -1
        if (size == 0) return 0
        val total = reader.length
        if (total >= 0L && position >= total) return -1

        synchronized(lock) {
            val blockSize = SEEKABLE_BLOCK_SIZE
            val blockIndex = position / blockSize
            val blockOffset = (position % blockSize).toInt()
            val block = getOrReadBlock(blockIndex, total, blockSize)
            if (blockOffset >= block.size) return -1
            val toCopy = minOf(size, block.size - blockOffset)
            System.arraycopy(block, blockOffset, buffer, offset, toCopy)
            return toCopy
        }
    }

    private fun getOrReadBlock(blockIndex: Long, total: Long, blockSize: Int): ByteArray {
        blockCache[blockIndex]?.let { return it }
        val blockStart = blockIndex * blockSize
        val targetLen = if (total >= 0L) {
            minOf(blockSize.toLong(), (total - blockStart).coerceAtLeast(0L)).toInt()
        } else {
            blockSize
        }
        if (targetLen <= 0) return ByteArray(0)
        val buf = ByteArray(targetLen)
        var filled = 0
        while (filled < targetLen) {
            val n = reader.readAt(blockStart + filled, buf, filled, targetLen - filled)
            if (n <= 0) break
            filled += n
        }
        val result = if (filled == buf.size) buf else buf.copyOf(filled)
        if (result.isNotEmpty()) {
            blockCache[blockIndex] = result
        }
        return result
    }

    override fun close() {
        synchronized(lock) {
            try {
                reader.close()
            } finally {
                blockCache.clear()
            }
        }
    }
}
