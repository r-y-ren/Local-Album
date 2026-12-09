package com.renyxin.localalbum.e2e.harness

import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SeekableMediaReader
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.core.storage.StorageEntry
import com.renyxin.localalbum.core.storage.StorageFileStat
import kotlinx.coroutines.delay
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Collections

/**
 * Reusable thread-safe in-memory [StorageBackend] supporting [StorageChannel.LOCAL],
 * [StorageChannel.SAF], and [StorageChannel.SMB] for unit and Robolectric E2E suites.
 */
class FakeStorageBackend(
    override val libraryId: String,
    override val channel: StorageChannel = StorageChannel.SMB,
    writable: Boolean = true,
    var existsDelayMs: Long = 0L,
    var clockMs: () -> Long = { System.currentTimeMillis() },
) : StorageBackend {

    private val lock = Any()
    private val fileBytes = LinkedHashMap<String, ByteArray>()
    private val fileModifiedAtMs = LinkedHashMap<String, Long>()
    private val directories = LinkedHashSet<String>()

    @Volatile
    var writableState: Boolean = writable

    override val isWritable: Boolean
        get() = writableState

    @Volatile
    var existsFailureHook: ((String) -> Throwable?)? = null

    @Volatile
    var statFailureHook: ((String) -> Throwable?)? = null

    @Volatile
    var listFailureHook: ((String) -> Throwable?)? = null

    @Volatile
    var readFailureHook: ((String) -> Throwable?)? = null

    @Volatile
    var writeFailureHook: ((String) -> Throwable?)? = null

    @Volatile
    var deleteFailureHook: ((String) -> Throwable?)? = null

    @Volatile
    var probeWritableFailureHook: (() -> Throwable?)? = null

    val files: Map<String, ByteArray>
        get() = synchronized(lock) { Collections.unmodifiableMap(LinkedHashMap(fileBytes)) }

    fun putText(relPath: String, text: String, modifiedAtMs: Long = clockMs()) {
        putBytes(relPath, text.toByteArray(StandardCharsets.UTF_8), modifiedAtMs)
    }

    fun putBytes(relPath: String, data: ByteArray, modifiedAtMs: Long = clockMs()) {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        synchronized(lock) {
            recordParentDirectoriesLocked(norm)
            fileBytes[norm] = data.copyOf()
            fileModifiedAtMs[norm] = modifiedAtMs
        }
    }

    fun getBytes(relPath: String): ByteArray? {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        return synchronized(lock) { fileBytes[norm]?.copyOf() }
    }

    fun getText(relPath: String): String? =
        getBytes(relPath)?.toString(StandardCharsets.UTF_8)

    fun delete(relPath: String): Boolean {
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
        if (norm.isEmpty()) return false
        return synchronized(lock) {
            val removedFile = fileBytes.remove(norm) != null
            fileModifiedAtMs.remove(norm)
            val removedDir = directories.remove(norm)
            val prefix = "$norm/"
            val childFiles = fileBytes.keys.filter { it.startsWith(prefix) }
            childFiles.forEach {
                fileBytes.remove(it)
                fileModifiedAtMs.remove(it)
            }
            val childDirs = directories.filter { it.startsWith(prefix) }
            directories.removeAll(childDirs.toSet())
            removedFile || removedDir || childFiles.isNotEmpty() || childDirs.isNotEmpty()
        }
    }

    fun mkdirs(relDir: String) {
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relDir)
        if (norm.isEmpty()) return
        synchronized(lock) {
            var current = ""
            for (seg in norm.split('/')) {
                current = if (current.isEmpty()) seg else "$current/$seg"
                directories += current
            }
        }
    }

    fun clearFailureHooks() {
        existsFailureHook = null
        statFailureHook = null
        listFailureHook = null
        readFailureHook = null
        writeFailureHook = null
        deleteFailureHook = null
        probeWritableFailureHook = null
    }

    override suspend fun exists(relPath: String): Boolean {
        if (existsDelayMs > 0L) delay(existsDelayMs)
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
        existsFailureHook?.invoke(norm)?.let { throw it }
        if (norm.isEmpty()) return true
        return synchronized(lock) {
            norm in fileBytes ||
                norm in directories ||
                fileBytes.keys.any { it.startsWith("$norm/") } ||
                directories.any { it.startsWith("$norm/") }
        }
    }

    override suspend fun stat(relPath: String): StorageFileStat? {
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
        statFailureHook?.invoke(norm)?.let { throw it }
        if (norm.isEmpty()) {
            return StorageFileStat(
                relPath = "",
                isDirectory = true,
                byteSize = 0L,
                modifiedAtMs = clockMs(),
            )
        }
        return synchronized(lock) {
            val data = fileBytes[norm]
            if (data != null) {
                StorageFileStat(
                    relPath = norm,
                    isDirectory = false,
                    byteSize = data.size.toLong(),
                    modifiedAtMs = fileModifiedAtMs[norm] ?: 1_000L,
                )
            } else if (
                norm in directories ||
                fileBytes.keys.any { it.startsWith("$norm/") } ||
                directories.any { it.startsWith("$norm/") }
            ) {
                StorageFileStat(
                    relPath = norm,
                    isDirectory = true,
                    byteSize = 0L,
                    modifiedAtMs = clockMs(),
                )
            } else {
                null
            }
        }
    }

    suspend fun list(relDir: String = ""): List<StorageEntry> = listFiles(relDir)

    override suspend fun listFiles(relDir: String): List<StorageEntry> {
        val normDir = StorageBackendRegistry.normalizeOptionalRelPath(relDir)
        listFailureHook?.invoke(normDir)?.let { throw it }
        val prefix = if (normDir.isEmpty()) "" else "$normDir/"
        return synchronized(lock) {
            val seenDirs = LinkedHashSet<String>()
            val out = ArrayList<StorageEntry>()
            for ((path, data) in fileBytes) {
                if (!path.startsWith(prefix)) continue
                val rest = path.removePrefix(prefix)
                val slash = rest.indexOf('/')
                if (slash >= 0) {
                    val dirName = rest.substring(0, slash)
                    if (seenDirs.add(dirName)) {
                        val dirRel = if (normDir.isEmpty()) dirName else "$normDir/$dirName"
                        out += StorageEntry(
                            name = dirName,
                            relPath = dirRel,
                            isDirectory = true,
                            byteSize = 0L,
                            modifiedAtMs = 1_000L,
                        )
                    }
                } else {
                    out += StorageEntry(
                        name = rest,
                        relPath = path,
                        isDirectory = false,
                        byteSize = data.size.toLong(),
                        modifiedAtMs = fileModifiedAtMs[path] ?: 1_000L,
                    )
                }
            }
            for (dir in directories) {
                if (!dir.startsWith(prefix)) continue
                val rest = dir.removePrefix(prefix)
                if (rest.isEmpty()) continue
                val dirName = rest.substringBefore('/')
                if (seenDirs.add(dirName)) {
                    val dirRel = if (normDir.isEmpty()) dirName else "$normDir/$dirName"
                    out += StorageEntry(
                        name = dirName,
                        relPath = dirRel,
                        isDirectory = true,
                        byteSize = 0L,
                        modifiedAtMs = 1_000L,
                    )
                }
            }
            out.sortedBy { it.name }
        }
    }

    override suspend fun openInputStream(relPath: String): InputStream {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        readFailureHook?.invoke(norm)?.let { throw it }
        val data = synchronized(lock) { fileBytes[norm]?.copyOf() }
            ?: throw FileNotFoundException(norm)
        return ByteArrayInputStream(data)
    }

    suspend fun openSeekableReader(relPath: String): SeekableMediaReader = openRandomAccess(relPath)

    override suspend fun openRandomAccess(relPath: String): SeekableMediaReader {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        readFailureHook?.invoke(norm)?.let { throw it }
        val data = synchronized(lock) { fileBytes[norm]?.copyOf() }
            ?: throw FileNotFoundException(norm)
        return object : SeekableMediaReader {
            override val length: Long = data.size.toLong()

            override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                readFailureHook?.invoke(norm)?.let { err ->
                    throw (err as? IOException) ?: IOException("Injected seekable read failure", err)
                }
                if (offset < 0L) throw IOException("Negative offset: $offset")
                if (offset >= data.size) return -1
                val avail = minOf(length, data.size - offset.toInt())
                System.arraycopy(data, offset.toInt(), buffer, destOffset, avail)
                return avail
            }

            override fun close() = Unit
        }
    }

    override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        writeFailureHook?.invoke(norm)?.let { throw it }
        if (!isWritable) throw SecurityException("Read-only FakeStorageBackend ($libraryId)")
        val baos = ByteArrayOutputStream()
        writer(baos)
        putBytes(norm, baos.toByteArray())
    }

    override suspend fun writeStreamAtomic(relPath: String, inputProvider: suspend () -> InputStream) {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        writeFailureHook?.invoke(norm)?.let { throw it }
        if (!isWritable) throw SecurityException("Read-only FakeStorageBackend ($libraryId)")
        val baos = ByteArrayOutputStream()
        inputProvider().use { input ->
            input.copyTo(baos)
        }
        putBytes(norm, baos.toByteArray())
    }

    suspend fun writeAppend(relPath: String, line: String) = appendLine(relPath, line)

    override suspend fun appendLine(relPath: String, line: String) {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        writeFailureHook?.invoke(norm)?.let { throw it }
        if (!isWritable) throw SecurityException("Read-only FakeStorageBackend ($libraryId)")
        synchronized(lock) {
            recordParentDirectoriesLocked(norm)
            val prev = fileBytes[norm]?.toString(StandardCharsets.UTF_8).orEmpty()
            val cleanLine = line.trimEnd('\r', '\n')
            fileBytes[norm] = (prev + cleanLine + "\n").toByteArray(StandardCharsets.UTF_8)
            fileModifiedAtMs[norm] = clockMs()
        }
    }

    override suspend fun deleteFile(relPath: String): Boolean {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        deleteFailureHook?.invoke(norm)?.let { throw it }
        if (!isWritable) throw SecurityException("Read-only FakeStorageBackend ($libraryId)")
        return synchronized(lock) {
            fileModifiedAtMs.remove(norm)
            fileBytes.remove(norm) != null
        }
    }

    override suspend fun probeWritable(): Boolean {
        probeWritableFailureHook?.invoke()?.let { throw it }
        return isWritable
    }

    private fun recordParentDirectoriesLocked(normFilePath: String) {
        var idx = normFilePath.indexOf('/')
        while (idx > 0) {
            directories += normFilePath.substring(0, idx)
            idx = normFilePath.indexOf('/', idx + 1)
        }
    }
}
