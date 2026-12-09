package com.renyxin.localalbum.core.storage

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class SafStorageBackend(
    private val context: Context,
    libraryId: String,
    val treeUri: Uri,
    initialWritable: Boolean = true,
    private val onReadOnlyChanged: (suspend (Boolean) -> Unit)? = null,
) : StorageBackend {
    override val libraryId: String = MediaLocator.validateLibraryId(libraryId)
    override val channel: StorageChannel = StorageChannel.SAF

    @Volatile
    private var writableFlag: Boolean = initialWritable

    override val isWritable: Boolean
        get() = writableFlag

    private val appendLocks = ConcurrentHashMap<String, Mutex>()

    override suspend fun exists(relPath: String): Boolean = withContext(Dispatchers.IO) {
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
        findDocument(norm)?.exists() == true
    }

    override suspend fun stat(relPath: String): StorageFileStat? = withContext(Dispatchers.IO) {
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
        val doc = findDocument(norm) ?: return@withContext null
        if (!doc.exists()) return@withContext null
        val isDir = doc.isDirectory
        StorageFileStat(
            relPath = norm,
            isDirectory = isDir,
            byteSize = if (isDir) 0L else doc.length(),
            modifiedAtMs = doc.lastModified(),
        )
    }

    override suspend fun listFiles(relDir: String): List<StorageEntry> = withContext(Dispatchers.IO) {
        val normDir = StorageBackendRegistry.normalizeOptionalRelPath(relDir)
        val dir = findDocument(normDir) ?: return@withContext emptyList()
        if (!dir.isDirectory) return@withContext emptyList()
        dir.listFiles()
            .mapNotNull { child ->
                val name = child.name ?: return@mapNotNull null
                val isDir = child.isDirectory
                val childRel = if (normDir.isEmpty()) name else "$normDir/$name"
                StorageEntry(
                    name = name,
                    relPath = childRel,
                    isDirectory = isDir,
                    byteSize = if (isDir) 0L else child.length(),
                    modifiedAtMs = child.lastModified(),
                )
            }
            .sortedBy { it.name }
    }

    override suspend fun openInputStream(relPath: String): InputStream = withContext(Dispatchers.IO) {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val doc = findDocument(norm)
            ?.takeIf { it.exists() && !it.isDirectory }
            ?: throw FileNotFoundException("SAF media file not found: $norm")
        context.contentResolver.openInputStream(doc.uri)
            ?: throw IOException("Unable to open SAF input stream: $norm")
    }

    override suspend fun openRandomAccess(relPath: String): SeekableMediaReader =
        withContext(Dispatchers.IO) {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val doc = findDocument(norm)
                ?.takeIf { it.exists() && !it.isDirectory }
                ?: throw FileNotFoundException("SAF media file not found: $norm")
            val pfd = context.contentResolver.openFileDescriptor(doc.uri, "r")
                ?: throw IOException("Unable to open SAF file descriptor: $norm")
            val lengthHint = doc.length()
            SafSeekableMediaReader(pfd, lengthHint)
        }

    override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) {
        if (!isWritable) {
            throw SecurityException("SAF storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val segments = norm.split('/')
        val fileName = segments.last()
        val parentSegments = segments.dropLast(1)

        withContext(Dispatchers.IO) {
            val parent = ensureDirectory(parentSegments)
            val tmpName = ".tmp_${UUID.randomUUID()}_$fileName"
            val tmpDoc = parent.createFile("application/octet-stream", tmpName)
                ?: throw IOException("Failed to create SAF staging file $tmpName")
            var committed = false
            try {
                val out = openWriteStream(tmpDoc.uri, append = false)
                out.use { stream ->
                    writer(stream)
                    stream.flush()
                }
                val existingDoc = parent.findFile(fileName)
                if (existingDoc != null && existingDoc.isDirectory) {
                    throw IOException("Refusing to overwrite SAF directory with file: $fileName")
                }
                val backupName = ".bak_${UUID.randomUUID()}_$fileName"
                val backupUri: Uri? = if (existingDoc != null) {
                    renameSafDocument(existingDoc, backupName)
                        ?: throw IOException("Failed to back up existing SAF file $fileName before atomic replace")
                } else {
                    null
                }

                val renamedUri = renameSafDocument(tmpDoc, fileName)
                val confirmedInPlace = renamedUri != null &&
                    parent.findFile(fileName)?.let { it.exists() && !it.isDirectory } == true
                if (!confirmedInPlace) {
                    if (renamedUri != null) {
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, renamedUri) }
                    }
                    if (backupUri != null) {
                        val restored = runCatching {
                            DocumentsContract.renameDocument(context.contentResolver, backupUri, fileName)
                        }.getOrNull() ?: parent.findFile(backupName)?.takeIf { it.renameTo(fileName) }?.uri
                        if (restored == null) {
                            android.util.Log.e("SafStorageBackend", "Failed to restore SAF backup $backupName to $fileName")
                        }
                    }
                    throw IOException("Failed to rename SAF staging file to $fileName")
                }
                committed = true
                if (backupUri != null) {
                    val deletedBackup = runCatching {
                        DocumentsContract.deleteDocument(context.contentResolver, backupUri)
                    }.getOrDefault(false)
                    if (!deletedBackup) {
                        runCatching { parent.findFile(backupName)?.delete() }
                    }
                }
            } finally {
                if (!committed) {
                    runCatching { tmpDoc.delete() }
                }
            }
        }
    }

    private fun renameSafDocument(doc: DocumentFile, targetName: String): Uri? {
        val renamedUri = runCatching {
            DocumentsContract.renameDocument(context.contentResolver, doc.uri, targetName)
        }.getOrNull()
        if (renamedUri != null) return renamedUri
        return if (doc.renameTo(targetName)) doc.uri else null
    }

    override suspend fun appendLine(relPath: String, line: String) {
        if (!isWritable) {
            throw SecurityException("SAF storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val segments = norm.split('/')
        val fileName = segments.last()
        val parentSegments = segments.dropLast(1)
        val mutex = appendLocks.computeIfAbsent(norm) { Mutex() }

        mutex.withLock {
            withContext(Dispatchers.IO) {
                val parent = ensureDirectory(parentSegments)
                val target = parent.findFile(fileName)
                    ?: parent.createFile("application/x-ndjson", fileName)
                    ?: throw IOException("Failed to create SAF append file $norm")
                openWriteStream(target.uri, append = true).use { stream ->
                    stream.write((line + "\n").toByteArray(Charsets.UTF_8))
                    stream.flush()
                }
            }
        }
    }

    override suspend fun deleteFile(relPath: String): Boolean {
        if (!isWritable) {
            throw SecurityException("SAF storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        return withContext(Dispatchers.IO) {
            val doc = findDocument(norm) ?: return@withContext false
            if (!doc.exists()) {
                false
            } else if (doc.isDirectory) {
                throw IOException("Refusing to delete directory via deleteFile: $norm")
            } else {
                doc.delete()
            }
        }
    }

    override suspend fun probeWritable(): Boolean {
        val writable = withContext(Dispatchers.IO) {
            val root = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext false
            if (!root.exists() || !root.isDirectory) return@withContext false
            val persisted = context.contentResolver.persistedUriPermissions
            val matchedPerm = persisted.firstOrNull { it.uri == treeUri }
            if (matchedPerm != null && !matchedPerm.isWritePermission) {
                return@withContext false
            }
            root.canWrite()
        }
        writableFlag = writable
        onReadOnlyChanged?.invoke(!writable)
        return writable
    }

    private fun rootDocument(): DocumentFile? = DocumentFile.fromTreeUri(context, treeUri)

    private fun findDocument(normRelPath: String): DocumentFile? {
        var current = rootDocument() ?: return null
        if (normRelPath.isEmpty()) return current
        for (segment in normRelPath.split('/')) {
            current = current.findFile(segment) ?: return null
        }
        return current
    }

    private fun ensureDirectory(segments: List<String>): DocumentFile {
        var current = rootDocument()
            ?: throw IOException("SAF tree root unavailable: $treeUri")
        for (segment in segments) {
            val existing = current.findFile(segment)
            current = when {
                existing == null -> current.createDirectory(segment)
                    ?: throw IOException("Failed to create SAF directory '$segment'")
                existing.isDirectory -> existing
                else -> throw IOException("Expected SAF directory but found file: $segment")
            }
        }
        return current
    }

    private fun openWriteStream(uri: Uri, append: Boolean): OutputStream {
        val modes = if (append) listOf("wa", "w") else listOf("wt", "w")
        for (mode in modes) {
            val stream = runCatching { context.contentResolver.openOutputStream(uri, mode) }.getOrNull()
            if (stream != null) return stream
        }
        throw IOException("Unable to open SAF output stream for $uri")
    }

    private class SafSeekableMediaReader(
        private val pfd: ParcelFileDescriptor,
        lengthHint: Long,
    ) : SeekableMediaReader {
        private val lock = Any()
        private val inputStream = FileInputStream(pfd.fileDescriptor)
        private val channel: FileChannel = inputStream.channel

        override val length: Long = when {
            lengthHint > 0L -> lengthHint
            pfd.statSize >= 0L -> pfd.statSize
            else -> runCatching { channel.size() }.getOrDefault(-1L)
        }

        override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
            require(offset >= 0L) { "offset must be >= 0: $offset" }
            require(destOffset >= 0 && length >= 0 && destOffset + length <= buffer.size) {
                "Invalid buffer slice destOffset=$destOffset length=$length size=${buffer.size}"
            }
            if (length == 0) return 0
            synchronized(lock) {
                val total = this.length
                if (total >= 0L && offset >= total) return -1
                val byteBuffer = ByteBuffer.wrap(buffer, destOffset, length)
                return channel.read(byteBuffer, offset)
            }
        }

        override fun close() {
            synchronized(lock) {
                runCatching { channel.close() }
                runCatching { inputStream.close() }
                pfd.close()
            }
        }
    }
}
