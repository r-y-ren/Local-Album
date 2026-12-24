package com.renyxin.localalbum.core.storage

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Bounded (`<= 256 MiB`) LRU cache under `cacheDir/ext_share/` for sharing,
 * FaceSwap, OCR, and analysis fallback on `ext://` media.
 *
 * Strictly avoids filesystem `mtime` reads/mutations — LRU order and byte accounting
 * are maintained in an explicit [Mutex]-guarded access-ordered [LinkedHashMap]
 * with a lightweight index file persisted alongside cached entries.
 */
class ExternalShareCache(
    private val cacheDir: File,
    private val backendRegistry: StorageBackendRegistry,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val remoteCacheManager: RemoteCacheManager? = null,
) {
    constructor(
        context: Context,
        backendRegistry: StorageBackendRegistry,
        maxBytes: Long = DEFAULT_MAX_BYTES,
        remoteCacheManager: RemoteCacheManager? = null,
    ) : this(File(context.cacheDir, CACHE_SUBDIR), backendRegistry, maxBytes, remoteCacheManager)

    private data class CacheEntry(
        val cacheKey: String,
        val cacheFileName: String,
        val libraryId: String,
        val byteSize: Long,
        val remoteSize: Long,
        val remoteModifiedAtMs: Long,
    )

    private val mutex = Mutex()
    private var initialized = false
    private var totalBytes: Long = 0L
    private val entries = LinkedHashMap<String, CacheEntry>(16, 0.75f, true)

    /** Zero-network local cache lookup used by offline share/OCR guards and Viewer checks. */
    fun getCachedIfPresent(extPath: String): File? {
        remoteCacheManager?.let { return it.getCachedOriginal(extPath, interactive = false) }
        val key = sha256Hex(extPath)
        val existing = synchronized(this) { if (initialized) entries[key] else null } ?: return null
        val file = File(cacheDir, existing.cacheFileName)
        return if (file.isFile && file.length() == existing.byteSize) file else null
    }

    suspend fun getOrFetch(extPath: String): File? = withContext(Dispatchers.IO) {
        remoteCacheManager?.let { return@withContext it.getOrFetchOriginal(extPath, interactive = true) }
        val parts = MediaLocator.parseExternalPath(extPath) ?: return@withContext null
        val backend = backendRegistry.getBackend(parts.libraryId) ?: return@withContext null
        val stat = runCatching { backend.stat(parts.relativePath) }.getOrNull()
        if (stat?.isDirectory == true) return@withContext null

        val key = sha256Hex(extPath)
        val ext = sanitizeExtension(parts.relativePath)
        val targetFileName = if (ext.isNotEmpty()) "$key.$ext" else key

        mutex.withLock {
            ensureInitializedLocked()
            val existing = entries[key]
            if (existing != null) {
                val file = File(cacheDir, existing.cacheFileName)
                val statValid = stat == null ||
                    (existing.remoteSize == stat.byteSize && existing.remoteModifiedAtMs == stat.modifiedAtMs)
                if (file.isFile && file.length() == existing.byteSize && statValid) {
                    return@withContext file
                }
                removeEntryLocked(key)
            }
        }

        // Stream outside the cache mutex so concurrent fetches or cache hits do not stall on slow SMB.
        cacheDir.mkdirs()
        val tempFile = File(cacheDir, ".tmp_${key}_${UUID.randomUUID()}")
        var writtenBytes = 0L
        val fetched = try {
            backend.openInputStream(parts.relativePath).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(STREAM_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        writtenBytes += read
                    }
                    output.flush()
                }
            }
            true
        } catch (c: kotlinx.coroutines.CancellationException) {
            tempFile.delete()
            throw c
        } catch (t: Throwable) {
            runCatching {
                android.util.Log.w("ExternalShareCache", "Failed to cache external media for sharing", t)
            }
            false
        }

        if (!fetched || !tempFile.isFile) {
            tempFile.delete()
            return@withContext null
        }

        return@withContext mutex.withLock {
            ensureInitializedLocked()
            val finalFile = File(cacheDir, targetFileName)
            val moved = runCatching {
                Files.move(
                    tempFile.toPath(),
                    finalFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            }.recoverCatching {
                Files.move(
                    tempFile.toPath(),
                    finalFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }.isSuccess

            if (!moved || !finalFile.isFile) {
                tempFile.delete()
                return@withLock null
            }

            entries[key]?.let { prev ->
                totalBytes = (totalBytes - prev.byteSize).coerceAtLeast(0L)
            }
            val actualSize = finalFile.length()
            entries[key] = CacheEntry(
                cacheKey = key,
                cacheFileName = targetFileName,
                libraryId = parts.libraryId,
                byteSize = actualSize,
                remoteSize = stat?.byteSize ?: actualSize,
                remoteModifiedAtMs = stat?.modifiedAtMs ?: -1L,
            )
            totalBytes += actualSize
            trimToBudgetLocked(preserveKey = key)
            persistIndexLocked()
            if (finalFile.isFile) finalFile else null
        }
    }

    suspend fun trimToBudget(): Unit = withContext(Dispatchers.IO) {
        remoteCacheManager?.let {
            it.applyBudgetAndTrim()
            return@withContext
        }
        mutex.withLock {
            ensureInitializedLocked()
            trimToBudgetLocked(preserveKey = null)
            persistIndexLocked()
        }
    }

    suspend fun evictByPrefix(libraryId: String): Unit = withContext(Dispatchers.IO) {
        remoteCacheManager?.let {
            it.evictLibrary(libraryId)
            return@withContext
        }
        mutex.withLock {
            ensureInitializedLocked()
            val toRemove = entries.values
                .filter { it.libraryId == libraryId }
                .map { it.cacheKey }
            toRemove.forEach { removeEntryLocked(it) }
            if (toRemove.isNotEmpty()) {
                persistIndexLocked()
            }
        }
    }

    suspend fun evictAll(): Unit = withContext(Dispatchers.IO) {
        remoteCacheManager?.let {
            it.evictWay(RemoteCacheWay.ORIGINALS)
            return@withContext
        }
        mutex.withLock {
            entries.clear()
            totalBytes = 0L
            initialized = true
            cacheDir.listFiles()?.forEach { file ->
                runCatching { file.delete() }
            }
        }
    }

    suspend fun currentTotalBytes(): Long = withContext(Dispatchers.IO) {
        remoteCacheManager?.let { return@withContext it.wayUsedBytes(RemoteCacheWay.ORIGINALS) }
        mutex.withLock {
            ensureInitializedLocked()
            totalBytes
        }
    }

    suspend fun cachedFileCount(): Int = withContext(Dispatchers.IO) {
        remoteCacheManager?.let { return@withContext it.wayEntryCount(RemoteCacheWay.ORIGINALS) }
        mutex.withLock {
            ensureInitializedLocked()
            entries.size
        }
    }

    private fun ensureInitializedLocked() {
        if (initialized) return
        initialized = true
        cacheDir.mkdirs()
        entries.clear()
        totalBytes = 0L

        val indexFile = File(cacheDir, INDEX_FILE_NAME)
        val trackedFileNames = HashSet<String>()
        if (indexFile.isFile) {
            runCatching {
                indexFile.readLines(StandardCharsets.UTF_8).forEach { line ->
                    val cols = line.split('\t')
                    if (cols.size != 6) return@forEach
                    val cacheKey = cols[0]
                    val fileName = cols[1]
                    val libraryId = cols[2]
                    val byteSize = cols[3].toLongOrNull() ?: return@forEach
                    val remoteSize = cols[4].toLongOrNull() ?: return@forEach
                    val remoteMtime = cols[5].toLongOrNull() ?: return@forEach
                    val target = File(cacheDir, fileName)
                    if (target.isFile && target.length() == byteSize && byteSize >= 0L) {
                        entries[cacheKey] = CacheEntry(
                            cacheKey = cacheKey,
                            cacheFileName = fileName,
                            libraryId = libraryId,
                            byteSize = byteSize,
                            remoteSize = remoteSize,
                            remoteModifiedAtMs = remoteMtime,
                        )
                        totalBytes += byteSize
                        trackedFileNames += fileName
                    }
                }
            }
        }

        // Sweep leftover temp files or untracked files so disk stays strictly bounded.
        cacheDir.listFiles()?.forEach { child ->
            if (child.name == INDEX_FILE_NAME) return@forEach
            if (child.name !in trackedFileNames) {
                runCatching { child.deleteRecursively() }
            }
        }
        trimToBudgetLocked(preserveKey = null)
        persistIndexLocked()
    }

    private fun removeEntryLocked(key: String) {
        val removed = entries.remove(key) ?: return
        totalBytes = (totalBytes - removed.byteSize).coerceAtLeast(0L)
        runCatching { File(cacheDir, removed.cacheFileName).delete() }
    }

    private fun trimToBudgetLocked(preserveKey: String?) {
        val limit = maxBytes.coerceAtLeast(0L)
        if (totalBytes <= limit) return
        val iterator = entries.entries.iterator()
        while (totalBytes > limit && iterator.hasNext()) {
            val candidate = iterator.next()
            if (preserveKey != null && candidate.key == preserveKey && entries.size == 1) {
                break
            }
            if (preserveKey != null && candidate.key == preserveKey) {
                continue
            }
            iterator.remove()
            totalBytes = (totalBytes - candidate.value.byteSize).coerceAtLeast(0L)
            runCatching { File(cacheDir, candidate.value.cacheFileName).delete() }
        }
    }

    private fun persistIndexLocked() {
        runCatching {
            cacheDir.mkdirs()
            val tmp = File(cacheDir, ".index_tmp_${UUID.randomUUID()}")
            val target = File(cacheDir, INDEX_FILE_NAME)
            tmp.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                entries.values.forEach { entry ->
                    writer.append(entry.cacheKey).append('\t')
                        .append(entry.cacheFileName).append('\t')
                        .append(entry.libraryId).append('\t')
                        .append(entry.byteSize.toString()).append('\t')
                        .append(entry.remoteSize.toString()).append('\t')
                        .append(entry.remoteModifiedAtMs.toString()).append('\n')
                }
            }
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.onFailure {
            runCatching {
                val target = File(cacheDir, INDEX_FILE_NAME)
                val tmp = File(cacheDir, ".index_tmp_fallback_${UUID.randomUUID()}")
                tmp.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                    entries.values.forEach { entry ->
                        writer.append(entry.cacheKey).append('\t')
                            .append(entry.cacheFileName).append('\t')
                            .append(entry.libraryId).append('\t')
                            .append(entry.byteSize.toString()).append('\t')
                            .append(entry.remoteSize.toString()).append('\t')
                            .append(entry.remoteModifiedAtMs.toString()).append('\n')
                    }
                }
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private fun sanitizeExtension(relPath: String): String {
        val fileName = relPath.substringAfterLast('/')
        val dot = fileName.lastIndexOf('.')
        if (dot < 0 || dot == fileName.lastIndex) return ""
        return fileName.substring(dot + 1)
            .lowercase(Locale.ROOT)
            .filter { it in 'a'..'z' || it in '0'..'9' }
            .take(10)
    }

    private fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.ROOT, it) }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 256L * 1024L * 1024L // 256 MiB
        const val CACHE_SUBDIR: String = "ext_share"
        private const val INDEX_FILE_NAME: String = ".lru_index"
        private const val STREAM_BUFFER_BYTES: Int = 128 * 1024
    }
}
