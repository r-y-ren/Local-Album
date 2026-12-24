package com.renyxin.localalbum.core.storage

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class StorageChannel {
    LOCAL,
    SAF,
    SMB,
}

data class StorageFileStat(
    val relPath: String,
    val isDirectory: Boolean,
    val byteSize: Long,
    val modifiedAtMs: Long,
)

data class StorageEntry(
    val name: String,
    val relPath: String,
    val isDirectory: Boolean,
    val byteSize: Long,
    val modifiedAtMs: Long,
)

/**
 * Blocking random-access media reader consumed by Media3 [androidx.media3.datasource.BaseDataSource]
 * and [android.media.MediaDataSource].
 */
interface SeekableMediaReader : Closeable {
    val length: Long

    fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int
}

interface StorageBackend {
    val libraryId: String
    val channel: StorageChannel
    val isWritable: Boolean

    suspend fun exists(relPath: String): Boolean

    suspend fun stat(relPath: String): StorageFileStat?

    suspend fun listFiles(relDir: String): List<StorageEntry>

    suspend fun openInputStream(relPath: String): InputStream

    suspend fun openRandomAccess(relPath: String): SeekableMediaReader

    suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit)

    suspend fun writeStreamAtomic(relPath: String, inputProvider: suspend () -> InputStream) {
        writeAtomic(relPath) { out ->
            inputProvider().use { input ->
                input.copyTo(out)
            }
        }
    }

    suspend fun appendLine(relPath: String, line: String)

    suspend fun deleteFile(relPath: String): Boolean

    suspend fun probeWritable(): Boolean
}

/**
 * Thread-safe registry mapping `(libraryId, channel)` to active [StorageBackend] instances.
 * When multiple channels are online for the same library, [StorageChannel.LOCAL] and
 * [StorageChannel.SAF] are preferred over [StorageChannel.SMB].
 */
class StorageBackendRegistry {
    private val backendsByLibrary =
        ConcurrentHashMap<String, MutableMap<StorageChannel, StorageBackend>>()
    private val onlineVersionCounter = AtomicInteger(0)
    private val _onlineVersion = MutableStateFlow(0)
    val onlineVersion: StateFlow<Int> = _onlineVersion.asStateFlow()

    fun register(backend: StorageBackend) {
        val validLib = MediaLocator.validateLibraryId(backend.libraryId)
        val perLib = backendsByLibrary.computeIfAbsent(validLib) { mutableMapOf() }
        synchronized(perLib) {
            perLib[backend.channel] = backend
        }
        _onlineVersion.value = onlineVersionCounter.incrementAndGet()
    }

    fun unregister(libraryId: String, channel: StorageChannel? = null) {
        if (channel == null) {
            val removed = backendsByLibrary.remove(libraryId)
            if (removed != null) {
                _onlineVersion.value = onlineVersionCounter.incrementAndGet()
            }
            return
        }
        val perLib = backendsByLibrary[libraryId] ?: return
        var removed = false
        synchronized(perLib) {
            removed = perLib.remove(channel) != null
            if (perLib.isEmpty()) {
                backendsByLibrary.remove(libraryId, perLib)
            }
        }
        if (removed) {
            _onlineVersion.value = onlineVersionCounter.incrementAndGet()
        }
    }

    fun getBackend(libraryId: String, channel: StorageChannel? = null): StorageBackend? {
        val perLib = backendsByLibrary[libraryId] ?: return null
        return synchronized(perLib) {
            if (channel != null) {
                perLib[channel]
            } else {
                CHANNEL_PRIORITY.firstNotNullOfOrNull { ch -> perLib[ch] }
            }
        }
    }

    fun getForExternalPath(extPath: String): Pair<StorageBackend, String>? {
        val parts = MediaLocator.parseExternalPath(extPath) ?: return null
        val backend = getBackend(parts.libraryId) ?: return null
        return backend to parts.relativePath
    }

    fun activeChannel(libraryId: String): StorageChannel? = getBackend(libraryId)?.channel

    fun listBackends(libraryId: String): List<StorageBackend> {
        val perLib = backendsByLibrary[libraryId] ?: return emptyList()
        return synchronized(perLib) {
            CHANNEL_PRIORITY.mapNotNull { ch -> perLib[ch] }
        }
    }

    fun registeredLibraryIds(): Set<String> = backendsByLibrary.keys.toSet()

    companion object {
        private val CHANNEL_PRIORITY = listOf(
            StorageChannel.LOCAL,
            StorageChannel.SAF,
            StorageChannel.SMB,
        )

        internal fun normalizeOptionalRelPath(relPath: String): String =
            if (relPath.isEmpty()) "" else MediaLocator.normalizeRelativePath(relPath)
    }
}
