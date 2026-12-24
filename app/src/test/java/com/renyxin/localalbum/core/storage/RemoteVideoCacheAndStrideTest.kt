package com.renyxin.localalbum.core.storage

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class RemoteVideoCacheAndStrideTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun seekableStorageDataSource_offlineOpenThrowsTypedException() {
        val registry = StorageBackendRegistry()
        val ds = SeekableStorageDataSource(registry)
        val extPath = "ext://lib-off/video.mp4"
        val spec = DataSpec.Builder()
            .setUri(SeekableStorageDataSource.toMedia3Uri(extPath))
            .setKey(extPath)
            .build()
        var thrown: Throwable? = null
        try {
            ds.open(spec)
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is RemoteMediaOfflineUncachedException)
        assertEquals("lib-off", (thrown as RemoteMediaOfflineUncachedException).libraryId)
    }

    @Test
    fun seekableStorageDataSource_sequentialReadTriggersStridePrefetch() = runBlocking {
        val blockSize = SeekableStorageDataSource.BLOCK_SIZE
        val totalLen = blockSize.toLong() * 5L
        val readCalls = AtomicInteger(0)
        val backend = object : StorageBackend {
            override val libraryId = "lib-v"
            override val channel = StorageChannel.SMB
            override val isWritable = false
            override suspend fun exists(relPath: String) = true
            override suspend fun stat(relPath: String) = StorageFileStat(relPath, false, totalLen, 1L)
            override suspend fun listFiles(relDir: String) = emptyList<StorageEntry>()
            override suspend fun openInputStream(relPath: String): InputStream = error("unused")
            override suspend fun openRandomAccess(relPath: String) = object : SeekableMediaReader {
                override val length = totalLen
                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    readCalls.incrementAndGet()
                    val n = minOf(length.toLong(), (totalLen - offset).coerceAtLeast(0L)).toInt()
                    for (i in 0 until n) buffer[destOffset + i] = ((offset + i) % 127).toByte()
                    return n
                }
                override fun close() = Unit
            }
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = error("unused")
            override suspend fun appendLine(relPath: String, line: String) = error("unused")
            override suspend fun deleteFile(relPath: String) = false
            override suspend fun probeWritable() = false
        }
        val registry = StorageBackendRegistry().apply { register(backend) }
        val ds = SeekableStorageDataSource(registry)
        val extPath = "ext://lib-v/clip.mp4"
        ds.open(
            DataSpec.Builder()
                .setUri(SeekableStorageDataSource.toMedia3Uri(extPath))
                .setKey(extPath)
                .build(),
        )
        try {
            val buf = ByteArray(blockSize)
            // Read block 0 then block 1 sequentially -> stride prefetcher warms blocks 2 & 3 asynchronously.
            ds.read(buf, 0, blockSize)
            ds.read(buf, 0, blockSize)
            withTimeout(2_000L) {
                while (ds.cachedBlockCount < 3) delay(20L)
            }
            assertTrue("Expected stride prefetch blocks cached", ds.cachedBlockCount >= 3)
        } finally {
            ds.close()
        }
    }

    @Test
    fun remoteVideoCache_cachesRange_evictsByLibrary_andShrinksLive() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cacheDir = tempFolder.newFolder("video_cache")
        val payload = ByteArray(512 * 1024) { 42 }
        val backend = object : StorageBackend {
            override val libraryId = "lib-vc"
            override val channel = StorageChannel.SMB
            override val isWritable = false
            override suspend fun exists(relPath: String) = true
            override suspend fun stat(relPath: String) = StorageFileStat(relPath, false, payload.size.toLong(), 1L)
            override suspend fun listFiles(relDir: String) = emptyList<StorageEntry>()
            override suspend fun openInputStream(relPath: String): InputStream = error("unused")
            override suspend fun openRandomAccess(relPath: String) = object : SeekableMediaReader {
                override val length = payload.size.toLong()
                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    if (offset >= payload.size) return -1
                    val n = minOf(length, payload.size - offset.toInt())
                    System.arraycopy(payload, offset.toInt(), buffer, destOffset, n)
                    return n
                }
                override fun close() = Unit
            }
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = error("unused")
            override suspend fun appendLine(relPath: String, line: String) = error("unused")
            override suspend fun deleteFile(relPath: String) = false
            override suspend fun probeWritable() = false
        }
        val registry = StorageBackendRegistry().apply { register(backend) }
        val videoCache = RemoteVideoCache(context, cacheDir, initialMaxBytes = 10L * 1024L * 1024L)
        try {
            val extPath = "ext://lib-vc/movie.mp4"
            videoCache.prefetchHeader(extPath, payload.size.toLong(), registry)
            assertEquals(payload.size.toLong(), videoCache.getCachedBytes(extPath, payload.size.toLong()))
            assertTrue(videoCache.usedBytes() >= payload.size.toLong())

            videoCache.updateBudget(0L)
            assertEquals(0L, videoCache.usedBytes())

            videoCache.updateBudget(10L * 1024L * 1024L)
            videoCache.prefetchHeader(extPath, payload.size.toLong(), registry)
            assertTrue(videoCache.usedBytes() > 0L)
            videoCache.evictLibrary("other-lib")
            assertTrue(videoCache.usedBytes() > 0L)
            videoCache.evictLibrary("lib-vc")
            assertEquals(0L, videoCache.usedBytes())
        } finally {
            videoCache.release()
        }
    }

    @Test
    fun evictorUpdateMaxBytes_concurrentWithAddSpan_doesNotDeadlock(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cacheDir = tempFolder.newFolder("video_deadlock_test")
        val payload = ByteArray(128 * 1024) { 7 }
        val backend = object : StorageBackend {
            override val libraryId = "lib-dl"
            override val channel = StorageChannel.SMB
            override val isWritable = false
            override suspend fun exists(relPath: String) = true
            override suspend fun stat(relPath: String) = StorageFileStat(relPath, false, payload.size.toLong(), 1L)
            override suspend fun listFiles(relDir: String) = emptyList<StorageEntry>()
            override suspend fun openInputStream(relPath: String): InputStream = error("unused")
            override suspend fun openRandomAccess(relPath: String) = object : SeekableMediaReader {
                override val length = payload.size.toLong()
                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    if (offset >= payload.size) return -1
                    val n = minOf(length, payload.size - offset.toInt())
                    System.arraycopy(payload, offset.toInt(), buffer, destOffset, n)
                    return n
                }
                override fun close() = Unit
            }
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = error("unused")
            override suspend fun appendLine(relPath: String, line: String) = error("unused")
            override suspend fun deleteFile(relPath: String) = false
            override suspend fun probeWritable() = false
        }
        val registry = StorageBackendRegistry().apply { register(backend) }
        val videoCache = RemoteVideoCache(context, cacheDir, initialMaxBytes = 4L * 1024L * 1024L)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            withTimeout(5_000L) {
                val f1 = pool.submit {
                    runBlocking {
                        for (i in 0 until 40) {
                            videoCache.prefetchHeader("ext://lib-dl/v$i.mp4", payload.size.toLong(), registry)
                        }
                    }
                }
                val f2 = pool.submit {
                    for (i in 0 until 60) {
                        videoCache.updateBudget(if (i % 2 == 0) 0L else 2L * 1024L * 1024L)
                        Thread.yield()
                    }
                }
                f1.get()
                f2.get()
            }
        } finally {
            pool.shutdownNow()
            videoCache.release()
        }
    }

    @Test
    fun seekableStorageDataSource_propagatesPrefetchPriority_andClampsStridePrefetchToDataSpecLength() = runBlocking {
        val blockSize = SeekableStorageDataSource.BLOCK_SIZE
        val totalLen = blockSize.toLong() * 6L
        var capturedPriority: SmbIoPriority? = null
        val backend = object : StorageBackend {
            override val libraryId = "lib-prio"
            override val channel = StorageChannel.SMB
            override val isWritable = false
            override suspend fun exists(relPath: String) = true
            override suspend fun stat(relPath: String) = StorageFileStat(relPath, false, totalLen, 1L)
            override suspend fun listFiles(relDir: String) = emptyList<StorageEntry>()
            override suspend fun openInputStream(relPath: String): InputStream = error("unused")
            override suspend fun openRandomAccess(relPath: String): SeekableMediaReader {
                capturedPriority = kotlin.coroutines.coroutineContext[SmbPriorityContext]?.priority
                return object : SeekableMediaReader {
                    override val length = totalLen
                    override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                        val n = minOf(length.toLong(), (totalLen - offset).coerceAtLeast(0L)).toInt()
                        for (i in 0 until n) buffer[destOffset + i] = ((offset + i) % 127).toByte()
                        return n
                    }
                    override fun close() = Unit
                }
            }
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = error("unused")
            override suspend fun appendLine(relPath: String, line: String) = error("unused")
            override suspend fun deleteFile(relPath: String) = false
            override suspend fun probeWritable() = false
        }
        val registry = StorageBackendRegistry().apply { register(backend) }
        val ds = SeekableStorageDataSource(registry, priority = SmbIoPriority.PREFETCH)
        val extPath = "ext://lib-prio/movie.mp4"
        ds.open(
            DataSpec.Builder()
                .setUri(SeekableStorageDataSource.toMedia3Uri(extPath))
                .setKey(extPath)
                .setPosition(0L)
                .setLength(blockSize.toLong() * 2L)
                .build(),
        )
        try {
            assertEquals(SmbIoPriority.PREFETCH, capturedPriority)
            val buf = ByteArray(blockSize)
            ds.read(buf, 0, blockSize)
            ds.read(buf, 0, blockSize)
            delay(150L)
            assertEquals("Stride prefetch must NOT read beyond dataSpec.length", 2, ds.cachedBlockCount)
        } finally {
            ds.close()
        }
    }
}
