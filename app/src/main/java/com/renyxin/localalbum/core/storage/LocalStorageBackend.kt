package com.renyxin.localalbum.core.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class LocalStorageBackend(
    libraryId: String,
    val rootDir: File,
    initialWritable: Boolean = true,
    private val onReadOnlyChanged: (suspend (Boolean) -> Unit)? = null,
) : StorageBackend {
    override val libraryId: String = MediaLocator.validateLibraryId(libraryId)
    override val channel: StorageChannel = StorageChannel.LOCAL

    @Volatile
    private var writableFlag: Boolean = initialWritable

    override val isWritable: Boolean
        get() = writableFlag

    private val canonicalRoot: File by lazy { rootDir.canonicalFile }
    private val appendLocks = ConcurrentHashMap<String, Mutex>()

    override suspend fun exists(relPath: String): Boolean = withContext(Dispatchers.IO) {
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
        resolveTarget(norm).exists()
    }

    override suspend fun stat(relPath: String): StorageFileStat? = withContext(Dispatchers.IO) {
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
        val file = resolveTarget(norm)
        if (!file.exists()) return@withContext null
        val isDir = file.isDirectory
        StorageFileStat(
            relPath = norm,
            isDirectory = isDir,
            byteSize = if (isDir) 0L else file.length(),
            modifiedAtMs = file.lastModified(),
        )
    }

    override suspend fun listFiles(relDir: String): List<StorageEntry> = withContext(Dispatchers.IO) {
        val normDir = StorageBackendRegistry.normalizeOptionalRelPath(relDir)
        val dir = resolveTarget(normDir)
        if (!dir.exists() || !dir.isDirectory) return@withContext emptyList()
        val children = dir.listFiles() ?: return@withContext emptyList()
        children
            .sortedBy { it.name }
            .map { child ->
                val isDir = child.isDirectory
                val childRel = if (normDir.isEmpty()) child.name else "$normDir/${child.name}"
                StorageEntry(
                    name = child.name,
                    relPath = childRel,
                    isDirectory = isDir,
                    byteSize = if (isDir) 0L else child.length(),
                    modifiedAtMs = child.lastModified(),
                )
            }
    }

    override suspend fun openInputStream(relPath: String): InputStream = withContext(Dispatchers.IO) {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val file = resolveTarget(norm)
        if (!file.exists() || !file.isFile) {
            throw FileNotFoundException("Local media file not found: $norm")
        }
        FileInputStream(file)
    }

    override suspend fun openRandomAccess(relPath: String): SeekableMediaReader =
        withContext(Dispatchers.IO) {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val file = resolveTarget(norm)
            if (!file.exists() || !file.isFile) {
                throw FileNotFoundException("Local media file not found: $norm")
            }
            LocalSeekableMediaReader(RandomAccessFile(file, "r"))
        }

    override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) {
        if (!isWritable) {
            throw SecurityException("Local storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        withContext(Dispatchers.IO) {
            val target = resolveTarget(norm)
            val parent = target.parentFile
                ?: throw IOException("Missing parent directory for $norm")
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("Failed to create parent directories for $norm")
            }
            val tmpFile = File(parent, ".tmp_${UUID.randomUUID()}_${target.name}")
            var moved = false
            try {
                FileOutputStream(tmpFile).use { fos ->
                    writer(fos)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                moveReplacing(tmpFile, target)
                moved = true
            } finally {
                if (!moved) {
                    tmpFile.delete()
                }
            }
        }
    }

    override suspend fun appendLine(relPath: String, line: String) {
        if (!isWritable) {
            throw SecurityException("Local storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val mutex = appendLocks.computeIfAbsent(norm) { Mutex() }
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val target = resolveTarget(norm)
                val parent = target.parentFile
                    ?: throw IOException("Missing parent directory for $norm")
                if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                    throw IOException("Failed to create parent directories for $norm")
                }
                FileOutputStream(target, true).use { fos ->
                    fos.write((line + "\n").toByteArray(Charsets.UTF_8))
                    fos.flush()
                }
            }
        }
    }

    override suspend fun deleteFile(relPath: String): Boolean {
        if (!isWritable) {
            throw SecurityException("Local storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        return withContext(Dispatchers.IO) {
            val target = resolveTarget(norm)
            if (!target.exists()) {
                false
            } else if (target.isDirectory) {
                throw IOException("Refusing to delete directory via deleteFile: $norm")
            } else {
                target.delete()
            }
        }
    }

    override suspend fun probeWritable(): Boolean {
        val writable = withContext(Dispatchers.IO) {
            if (!rootDir.exists() || !rootDir.isDirectory || !rootDir.canWrite()) {
                return@withContext false
            }
            runCatching {
                val probe = File(rootDir, ".localalbum_probe_${UUID.randomUUID()}.tmp")
                probe.writeBytes(byteArrayOf(1))
                probe.delete()
                true
            }.getOrDefault(false)
        }
        writableFlag = writable
        onReadOnlyChanged?.invoke(!writable)
        return writable
    }

    private fun resolveTarget(normRelPath: String): File {
        val target = if (normRelPath.isEmpty()) rootDir else File(rootDir, normRelPath)
        val canonicalTarget = target.canonicalFile
        val rootPath = canonicalRoot.path
        val targetPath = canonicalTarget.path
        if (targetPath != rootPath && !targetPath.startsWith(rootPath + File.separator)) {
            throw SecurityException("Path escapes library root: $normRelPath")
        }
        return target
    }

    private fun moveReplacing(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: IOException) {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: IOException) {
                if (target.exists() && !target.delete()) {
                    throw IOException("Failed to replace existing file ${target.name}")
                }
                if (!source.renameTo(target)) {
                    throw IOException("Failed to move ${source.name} to ${target.name}")
                }
            }
        }
    }

    private class LocalSeekableMediaReader(
        private val raf: RandomAccessFile,
    ) : SeekableMediaReader {
        private val lock = Any()

        override val length: Long = raf.length()

        override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
            require(offset >= 0L) { "offset must be >= 0: $offset" }
            require(destOffset >= 0 && length >= 0 && destOffset + length <= buffer.size) {
                "Invalid buffer slice destOffset=$destOffset length=$length size=${buffer.size}"
            }
            if (length == 0) return 0
            synchronized(lock) {
                if (offset >= this.length) return -1
                raf.seek(offset)
                return raf.read(buffer, destOffset, length)
            }
        }

        override fun close() {
            synchronized(lock) {
                raf.close()
            }
        }
    }
}
