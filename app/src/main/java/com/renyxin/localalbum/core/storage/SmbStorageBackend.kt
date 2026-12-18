package com.renyxin.localalbum.core.storage

import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class SmbStorageBackend(
    val volume: LibraryVolumeEntity,
    private val pool: SmbConnectionPool,
    private val onReadOnlyChanged: (suspend (Boolean) -> Unit)? = null,
    private val onTransportFailure: (suspend (String, Throwable) -> Unit)? = null,
    transientPassword: CharArray? = null,
) : StorageBackend {

    override val libraryId: String = MediaLocator.validateLibraryId(volume.libraryId)
    override val channel: StorageChannel = StorageChannel.SMB

    @Volatile
    private var writableFlag: Boolean = !volume.isReadOnlyFor(LibraryVolumeEntity.TRANSPORT_SMB)

    @Volatile
    private var transientSecret: CharArray? = transientPassword?.copyOf()

    override val isWritable: Boolean
        get() = writableFlag

    internal fun clearTransientPassword() {
        val current = transientSecret
        transientSecret = null
        if (current != null) {
            java.util.Arrays.fill(current, '\u0000')
        }
    }

    private val shareSubdir: String = normalizeSubdir(volume.smbSubdir)
    private val appendLocks = ConcurrentHashMap<String, Mutex>()

    val endpoint: SmbShareKey = SmbShareKey(
        host = volume.smbHost?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("SMB volume '$libraryId' missing smbHost"),
        port = volume.smbPort.takeIf { it > 0 } ?: 445,
        share = volume.smbShare?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("SMB volume '$libraryId' missing smbShare"),
        username = volume.smbUsername,
        credentialKey = volume.smbCredentialKey,
    ).normalized()

    override suspend fun exists(relPath: String): Boolean = runSmb { session ->
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
        val shareRel = toShareRelPosix(norm)
        if (norm.isEmpty()) {
            session.folderExists(shareRel)
        } else {
            session.fileExists(shareRel) || session.folderExists(shareRel)
        }
    }

    override suspend fun stat(relPath: String): StorageFileStat? = runSmb { session ->
        val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
        val shareRel = toShareRelPosix(norm)
        session.stat(shareRel, norm)
    }

    override suspend fun listFiles(relDir: String): List<StorageEntry> = runSmb { session ->
        val normDir = StorageBackendRegistry.normalizeOptionalRelPath(relDir)
        val shareDir = toShareRelPosix(normDir)
        session.list(shareDir, normDir)
    }

    override suspend fun openInputStream(relPath: String): InputStream {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val shareRel = toShareRelPosix(norm)
        for (allowIdleReuse in booleanArrayOf(true, false)) {
            val lease = try {
                withContext(Dispatchers.IO) {
                    pool.acquireLease(endpoint, transientSecret, allowIdleReuse = allowIdleReuse)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                notifyFailureIfTransport(t)
                throw t
            }
            try {
                val delegate = withContext(Dispatchers.IO) {
                    lease.session.openInputStream(shareRel)
                }
                return LeaseBoundInputStream(delegate, lease)
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    lease.release(invalidate = false)
                    throw t
                }
                val broken = SmbConnectionPool.isTransportOrSessionError(t)
                lease.release(invalidate = broken)
                if (allowIdleReuse && lease.reusedFromIdle && broken) {
                    continue
                }
                if (broken) notifyFailureIfTransport(t)
                throw t
            }
        }
        error("Unreachable")
    }

    override suspend fun openRandomAccess(relPath: String): SeekableMediaReader {
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val shareRel = toShareRelPosix(norm)
        for (allowIdleReuse in booleanArrayOf(true, false)) {
            val lease = try {
                withContext(Dispatchers.IO) {
                    pool.acquireLease(endpoint, transientSecret, allowIdleReuse = allowIdleReuse)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                notifyFailureIfTransport(t)
                throw t
            }
            try {
                val delegate = withContext(Dispatchers.IO) {
                    lease.session.openRandomAccess(shareRel)
                }
                return LeaseBoundSeekableReader(delegate, lease)
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    lease.release(invalidate = false)
                    throw t
                }
                val broken = SmbConnectionPool.isTransportOrSessionError(t)
                lease.release(invalidate = broken)
                if (allowIdleReuse && lease.reusedFromIdle && broken) {
                    continue
                }
                if (broken) notifyFailureIfTransport(t)
                throw t
            }
        }
        error("Unreachable")
    }

    override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) {
        if (!isWritable) {
            throw SecurityException("SMB storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val shareRel = toShareRelPosix(norm)
        val parentShareDir = shareRel.substringBeforeLast('/', "")
        val fileName = shareRel.substringAfterLast('/')
        val tmpShareRel = if (parentShareDir.isEmpty()) {
            ".tmp_${UUID.randomUUID()}_$fileName"
        } else {
            "$parentShareDir/.tmp_${UUID.randomUUID()}_$fileName"
        }
        val buffer = ByteArrayOutputStream()
        writer(buffer)
        val payload = buffer.toByteArray()

        runSmb { session ->
            if (parentShareDir.isNotEmpty()) {
                session.mkdirs(parentShareDir)
            }
            var committed = false
            try {
                session.writeFile(tmpShareRel) { out ->
                    out.write(payload)
                }
                session.renameReplacing(tmpShareRel, shareRel)
                committed = true
            } finally {
                if (!committed) {
                    runCatching { session.deleteFile(tmpShareRel) }
                }
            }
        }
    }

    override suspend fun writeStreamAtomic(relPath: String, inputProvider: suspend () -> InputStream) {
        if (!isWritable) {
            throw SecurityException("SMB storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val shareRel = toShareRelPosix(norm)
        val parentShareDir = shareRel.substringBeforeLast('/', "")
        val fileName = shareRel.substringAfterLast('/')
        val tmpShareRel = if (parentShareDir.isEmpty()) {
            ".tmp_${UUID.randomUUID()}_$fileName"
        } else {
            "$parentShareDir/.tmp_${UUID.randomUUID()}_$fileName"
        }
        val lease = try {
            withContext(Dispatchers.IO) {
                pool.acquireLease(endpoint, transientSecret)
            }
        } catch (t: Throwable) {
            notifyFailureIfTransport(t)
            throw t
        }
        var broken = false
        try {
            inputProvider().use { input ->
                withContext(Dispatchers.IO) {
                    val session = lease.session
                    if (parentShareDir.isNotEmpty()) {
                        session.mkdirs(parentShareDir)
                    }
                    var committed = false
                    try {
                        session.writeFile(tmpShareRel) { out ->
                            input.copyTo(out)
                        }
                        session.renameReplacing(tmpShareRel, shareRel)
                        committed = true
                    } finally {
                        if (!committed) {
                            runCatching { session.deleteFile(tmpShareRel) }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (SmbConnectionPool.isTransportOrSessionError(t)) {
                broken = true
                notifyFailureIfTransport(t)
            }
            throw t
        } finally {
            lease.release(invalidate = broken)
        }
    }

    override suspend fun appendLine(relPath: String, line: String) {
        if (!isWritable) {
            throw SecurityException("SMB storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val shareRel = toShareRelPosix(norm)
        val parentShareDir = shareRel.substringBeforeLast('/', "")
        val mutex = appendLocks.computeIfAbsent(norm) { Mutex() }
        mutex.withLock {
            runSmb { session ->
                if (parentShareDir.isNotEmpty()) {
                    session.mkdirs(parentShareDir)
                }
                session.appendLine(shareRel, line)
            }
        }
    }

    override suspend fun deleteFile(relPath: String): Boolean {
        if (!isWritable) {
            throw SecurityException("SMB storage backend for $libraryId is read-only")
        }
        val norm = MediaLocator.normalizeRelativePath(relPath)
        val shareRel = toShareRelPosix(norm)
        return runSmb { session ->
            session.deleteFile(shareRel)
        }
    }

    override suspend fun probeWritable(): Boolean {
        val probeRel = toShareRelPosix(".localalbum_probe_${UUID.randomUUID()}.tmp")
        val writable = runSmb { session ->
            if (shareSubdir.isNotEmpty()) {
                runCatching { session.mkdirs(shareSubdir) }
            }
            session.probeWritable(probeRel)
        }
        writableFlag = writable
        onReadOnlyChanged?.invoke(!writable)
        return writable
    }

    private suspend fun <T> runSmb(block: (SmbShareSession) -> T): T {
        return try {
            withContext(Dispatchers.IO) {
                pool.withSession(endpoint, transientSecret) { session ->
                    block(session)
                }
            }
        } catch (t: Throwable) {
            notifyFailureIfTransport(t)
            throw t
        }
    }

    private suspend fun notifyFailureIfTransport(t: Throwable) {
        if (SmbConnectionPool.isTransportOrSessionError(t)) {
            onTransportFailure?.invoke(libraryId, t)
        }
    }

    private fun toShareRelPosix(normRelPath: String): String = when {
        shareSubdir.isEmpty() -> normRelPath
        normRelPath.isEmpty() -> shareSubdir
        else -> "$shareSubdir/$normRelPath"
    }

    private fun normalizeSubdir(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val trimmed = raw.trim().trim('/', '\\')
        if (trimmed.isBlank()) return ""
        return MediaLocator.normalizeRelativePath(trimmed)
    }

    private class LeaseBoundInputStream(
        private val delegate: InputStream,
        private val lease: SmbConnectionPool.LeasedSession,
    ) : InputStream() {
        @Volatile
        private var closed = false

        @Volatile
        private var sawTransportError = false

        private inline fun <T> guardedIo(block: () -> T): T {
            return try {
                block()
            } catch (t: Throwable) {
                if (SmbConnectionPool.isTransportOrSessionError(t)) {
                    sawTransportError = true
                }
                throw t
            }
        }

        override fun read(): Int = guardedIo { delegate.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = guardedIo { delegate.read(b, off, len) }

        override fun skip(n: Long): Long = guardedIo { delegate.skip(n) }

        override fun available(): Int = delegate.available()

        override fun close() {
            if (closed) return
            closed = true
            if (sawTransportError || !lease.session.isConnected) {
                lease.release(invalidate = true)
                runCatching { delegate.close() }
                return
            }
            try {
                guardedIo { delegate.close() }
            } finally {
                lease.release(invalidate = sawTransportError || !lease.session.isConnected)
            }
        }
    }

    private class LeaseBoundSeekableReader(
        private val delegate: SeekableMediaReader,
        private val lease: SmbConnectionPool.LeasedSession,
    ) : SeekableMediaReader {
        @Volatile
        private var closed = false

        @Volatile
        private var sawTransportError = false

        override val length: Long
            get() = delegate.length

        override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
            check(!closed) { "SeekableMediaReader is closed" }
            return try {
                delegate.readAt(offset, buffer, destOffset, length)
            } catch (t: Throwable) {
                if (SmbConnectionPool.isTransportOrSessionError(t)) {
                    sawTransportError = true
                }
                throw t
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            if (sawTransportError || !lease.session.isConnected) {
                lease.release(invalidate = true)
                runCatching { delegate.close() }
                return
            }
            try {
                delegate.close()
            } catch (t: Throwable) {
                if (SmbConnectionPool.isTransportOrSessionError(t)) {
                    sawTransportError = true
                }
                throw t
            } finally {
                lease.release(invalidate = sawTransportError || !lease.session.isConnected)
            }
        }
    }
}
