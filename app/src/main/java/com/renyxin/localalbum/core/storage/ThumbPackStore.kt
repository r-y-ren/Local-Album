package com.renyxin.localalbum.core.storage

import android.os.SystemClock
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Bridge allowing [RemoteCacheManager] to coordinate Way 1 budget & eviction with [ThumbPackStore]. */
interface ThumbPackBridge {
    fun usedBytes(): Long
    fun entryCount(): Int
    fun trimToBudget(maxBytes: Long): Long
    fun evictLibrary(libraryId: String)
    fun evictAll()
    fun hasLocalThumb(libraryId: String, kind: String, key: String): Boolean
    fun readLocalThumbBytes(libraryId: String, kind: String, key: String): ByteArray?
    suspend fun readRemoteThumbBytes(backend: StorageBackend, libraryId: String, kind: String, key: String): ByteArray?
}

data class ThumbPackSpec(
    val packId: String,
    val kind: String,
    val packRelPath: String,
    val packSha256: String,
    val packBytes: Long,
    val idxRelPath: String,
    val idxSha256: String,
    val idxBytes: Long,
    val entryCount: Int,
    val newestCapturedAtMs: Long = 0L,
)

data class ThumbPackManifest(
    val formatVersion: Int = 1,
    val libraryId: String,
    val packVersion: String,
    val createdAtMs: Long,
    val packs: List<ThumbPackSpec>,
) {
    fun toJson(): String {
        val root = JSONObject()
        root.put("formatVersion", formatVersion)
        root.put("libraryId", libraryId)
        root.put("packVersion", packVersion)
        root.put("createdAtMs", createdAtMs)
        val arr = JSONArray()
        for (p in packs) {
            val obj = JSONObject()
            obj.put("packId", p.packId)
            obj.put("kind", p.kind)
            obj.put("packRelPath", p.packRelPath)
            obj.put("packSha256", p.packSha256)
            obj.put("packBytes", p.packBytes)
            obj.put("idxRelPath", p.idxRelPath)
            obj.put("idxSha256", p.idxSha256)
            obj.put("idxBytes", p.idxBytes)
            obj.put("entryCount", p.entryCount)
            obj.put("newestCapturedAtMs", p.newestCapturedAtMs)
            arr.put(obj)
        }
        root.put("packs", arr)
        return root.toString()
    }

    companion object {
        fun fromJson(raw: String): ThumbPackManifest? = runCatching {
            val root = JSONObject(raw)
            val libId = root.getString("libraryId")
            val packVersion = root.getString("packVersion")
            val formatVersion = root.optInt("formatVersion", 1)
            val createdAtMs = root.optLong("createdAtMs", 0L)
            val arr = root.optJSONArray("packs") ?: JSONArray()
            val list = ArrayList<ThumbPackSpec>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val kind = obj.getString("kind")
                if (kind != "faces" && kind != "grid") continue
                val packId = obj.getString("packId")
                if (packId.isBlank() || '/' in packId || '\\' in packId || ".." in packId) continue
                list += ThumbPackSpec(
                    packId = packId,
                    kind = kind,
                    packRelPath = obj.getString("packRelPath"),
                    packSha256 = obj.getString("packSha256").lowercase(Locale.ROOT),
                    packBytes = obj.getLong("packBytes"),
                    idxRelPath = obj.getString("idxRelPath"),
                    idxSha256 = obj.getString("idxSha256").lowercase(Locale.ROOT),
                    idxBytes = obj.getLong("idxBytes"),
                    entryCount = obj.getInt("entryCount"),
                    newestCapturedAtMs = obj.optLong("newestCapturedAtMs", 0L),
                )
            }
            ThumbPackManifest(
                formatVersion = formatVersion,
                libraryId = libId,
                packVersion = packVersion,
                createdAtMs = createdAtMs,
                packs = list,
            )
        }.getOrNull()
    }
}

data class ThumbPackSyncProgress(
    val completedPacks: Int,
    val totalPacks: Int,
    val readyEntries: Int,
    val bytesPerSec: Long,
)

data class ThumbPackSyncResult(
    val hasRemotePacks: Boolean,
    val totalPacks: Int = 0,
    val localPacks: Int = 0,
    val readyEntries: Int = 0,
    val downloadedPacks: Int = 0,
    val stoppedByBudget: Boolean = false,
    val packVersion: String? = null,
)

/**
 * Zero-unpack LSM thumbnail packfile store under `filesDir/remote_cache/packs/<libraryId>/`.
 *
 * - Stores immutable `.tpack` segments (`LATP0001` header + concatenated WebP blobs) verbatim
 *   on phone flash (15 files instead of 90,000 tiny files).
 * - Keeps parsed `.tidx` offset maps (`<kind>|<key> -> (packId, offset, length)`) in RAM with
 *   newest-first LSM precedence (`putIfAbsent`).
 * - Serves Coil via lock-free positional `FileChannel.read(buf, offset)` (`pread`, < 0.1 ms, offline).
 * - When old `.tpack` segments are evicted for Way 1 budget, retains `.tidx` so remote fallback
 *   can fetch any single thumbnail in one SMB `readAt(offset, length)` range read.
 */
class ThumbPackStore(
    val rootDir: File,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val waitForInitialize: Boolean = false,
) : ThumbPackBridge {

    private data class PackEntryLoc(
        val packId: String,
        val packRelPath: String,
        val offset: Long,
        val length: Int,
    )

    private data class LocalPackMeta(
        val spec: ThumbPackSpec,
        @Volatile var isLocal: Boolean,
        @Volatile var lastAccessMs: Long,
    )

    private class LibraryPackState(
        @Volatile var manifest: ThumbPackManifest? = null,
    ) {
        val entries = ConcurrentHashMap<String, PackEntryLoc>()
        val packsById = ConcurrentHashMap<String, LocalPackMeta>()
    }

    private val libraryStates = ConcurrentHashMap<String, LibraryPackState>()
    private val totalUsedBytes = AtomicLong(0L)
    private val totalEntryCount = AtomicInteger(0)
    private val initCompleted = CompletableDeferred<Unit>()
    private val revisionCounter = AtomicInteger(0)
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    suspend fun awaitInitialized() {
        if (waitForInitialize && !initCompleted.isCompleted) {
            initCompleted.await()
        }
    }

    private fun bumpRevision() {
        _revision.value = revisionCounter.incrementAndGet()
    }

    private val channelLock = Any()
    private val openChannels = object : LinkedHashMap<String, FileChannel>(MAX_OPEN_CHANNELS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FileChannel>?): Boolean {
            if (size > MAX_OPEN_CHANNELS && eldest != null) {
                runCatching { eldest.value.close() }
                return true
            }
            return false
        }
    }

    override fun usedBytes(): Long = totalUsedBytes.get().coerceAtLeast(0L)

    override fun entryCount(): Int = totalEntryCount.get().coerceAtLeast(0)

    fun initialize() {
        try {
            rootDir.mkdirs()
            libraryStates.clear()
            totalUsedBytes.set(0L)
            totalEntryCount.set(0)
            closeAllChannels()

            val libDirs = rootDir.listFiles { f -> f.isDirectory } ?: return
            var bytesSum = 0L
            var entriesSum = 0
            for (libDir in libDirs) {
                val libId = libDir.name
                val manifestFile = File(libDir, "manifest.json")
                // Always clean up stale .tmp_* files on startup.
                libDir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith(".tmp_")) {
                        runCatching { f.delete() }
                    }
                }
                if (!manifestFile.isFile) continue
                val manifest = runCatching {
                    ThumbPackManifest.fromJson(manifestFile.readText(StandardCharsets.UTF_8))
                }.getOrNull() ?: continue

                val state = LibraryPackState(manifest = manifest)
                val keepFileNames = HashSet<String>(manifest.packs.size * 2 + 1)
                keepFileNames += "manifest.json"
                val now = clockMs()
                for (spec in manifest.packs) {
                    val idxFile = File(libDir, "${spec.packId}.tidx")
                    val packFile = File(libDir, "${spec.packId}.tpack")
                    keepFileNames += idxFile.name
                    keepFileNames += packFile.name
                    val packLocal = packFile.isFile && packFile.length() == spec.packBytes
                    state.packsById[spec.packId] = LocalPackMeta(
                        spec = spec,
                        isLocal = packLocal,
                        lastAccessMs = if (packFile.isFile) packFile.lastModified().takeIf { it > 0L } ?: now else now,
                    )
                    if (packLocal) {
                        bytesSum += spec.packBytes
                        entriesSum += spec.entryCount
                    }
                    if (idxFile.isFile && idxFile.length() == spec.idxBytes) {
                        runCatching {
                            loadIdxIntoState(state, spec, idxFile.readBytes())
                        }
                    }
                }
                // Sweep orphaned files no longer referenced by manifest.
                libDir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name !in keepFileNames) {
                        runCatching { f.delete() }
                    }
                }
                libraryStates[libId] = state
            }
            totalUsedBytes.set(bytesSum)
            totalEntryCount.set(entriesSum)
            if (libraryStates.isNotEmpty()) {
                bumpRevision()
            }
        } finally {
            if (!initCompleted.isCompleted) {
                initCompleted.complete(Unit)
            }
        }
    }

    override fun hasLocalThumb(libraryId: String, kind: String, key: String): Boolean {
        val state = libraryStates[libraryId] ?: return false
        val normKey = key.trim().lowercase(Locale.ROOT)
        val loc = state.entries[entryMapKey(kind, normKey)] ?: return false
        val meta = state.packsById[loc.packId] ?: return false
        return meta.isLocal
    }

    override fun readLocalThumbBytes(libraryId: String, kind: String, key: String): ByteArray? {
        val state = libraryStates[libraryId] ?: return null
        val normKey = key.trim().lowercase(Locale.ROOT)
        val loc = state.entries[entryMapKey(kind, normKey)] ?: return null
        val meta = state.packsById[loc.packId] ?: return null
        if (!meta.isLocal) return null
        if (loc.offset < PACK_HEADER_BYTES || loc.length <= 0 || loc.length > MAX_SINGLE_THUMB_BYTES) {
            return null
        }
        val packFile = File(File(rootDir, libraryId), "${loc.packId}.tpack")
        val channel = getOrOpenChannel(packFile) ?: run {
            if (!packFile.isFile || packFile.length() != meta.spec.packBytes) {
                markPackMissingLocal(meta)
            }
            return null
        }
        return try {
            val out = ByteArray(loc.length)
            val buf = ByteBuffer.wrap(out)
            var pos = loc.offset
            while (buf.hasRemaining()) {
                val read = channel.read(buf, pos)
                if (read <= 0) break
                pos += read
            }
            if (buf.hasRemaining()) {
                null
            } else {
                meta.lastAccessMs = clockMs()
                out
            }
        } catch (_: Throwable) {
            evictChannel(packFile)
            null
        }
    }

    override suspend fun readRemoteThumbBytes(
        backend: StorageBackend,
        libraryId: String,
        kind: String,
        key: String,
    ): ByteArray? {
        val state = libraryStates[libraryId] ?: return null
        val normKey = key.trim().lowercase(Locale.ROOT)
        val loc = state.entries[entryMapKey(kind, normKey)] ?: return null
        if (loc.offset < PACK_HEADER_BYTES || loc.length <= 0 || loc.length > MAX_SINGLE_THUMB_BYTES) {
            return null
        }
        return try {
            backend.openRandomAccess(loc.packRelPath).use { reader ->
                val out = ByteArray(loc.length)
                var copied = 0
                while (copied < loc.length) {
                    val read = reader.readAt(loc.offset + copied, out, copied, loc.length - copied)
                    if (read <= 0) break
                    copied += read
                }
                if (copied == loc.length) out else null
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (SmbConnectionPool.isTransportOrSessionError(t)) {
                throw t
            }
            null
        }
    }

    suspend fun syncLibraryPacks(
        libraryId: String,
        backend: StorageBackend,
        maxWay1Bytes: Long,
        onProgress: ((ThumbPackSyncProgress) -> Unit)? = null,
    ): ThumbPackSyncResult = withContext(Dispatchers.IO) {
        val exists = try {
            backend.exists(MANIFEST_REL)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            false
        }
        if (!exists) {
            return@withContext ThumbPackSyncResult(hasRemotePacks = false)
        }
        val remoteRaw = try {
            backend.openInputStream(MANIFEST_REL).use { it.readBytes() }
        } catch (c: CancellationException) {
            throw c
        } catch (_: FileNotFoundException) {
            return@withContext ThumbPackSyncResult(hasRemotePacks = false)
        } catch (_: Throwable) {
            return@withContext ThumbPackSyncResult(hasRemotePacks = false)
        }
        val remoteManifest = ThumbPackManifest.fromJson(String(remoteRaw, StandardCharsets.UTF_8))
            ?: return@withContext ThumbPackSyncResult(hasRemotePacks = false)

        val libDir = File(rootDir, libraryId).apply { mkdirs() }
        val prevState = libraryStates[libraryId]
        // Fast-path skip when manifest packVersion is unchanged and every pack + index is already intact locally.
        if (
            prevState != null &&
            prevState.manifest?.packVersion == remoteManifest.packVersion &&
            prevState.manifest?.packs?.size == remoteManifest.packs.size &&
            remoteManifest.packs.all { spec ->
                val meta = prevState.packsById[spec.packId]
                val packFile = File(libDir, "${spec.packId}.tpack")
                val idxFile = File(libDir, "${spec.packId}.tidx")
                meta != null &&
                    meta.isLocal &&
                    meta.spec.packSha256 == spec.packSha256 &&
                    meta.spec.idxSha256 == spec.idxSha256 &&
                    packFile.isFile &&
                    packFile.length() == spec.packBytes &&
                    idxFile.isFile &&
                    idxFile.length() == spec.idxBytes
            }
        ) {
            val totalPacks = remoteManifest.packs.size
            val readyEntries = remoteManifest.packs.sumOf { it.entryCount }
            onProgress?.invoke(
                ThumbPackSyncProgress(
                    completedPacks = totalPacks,
                    totalPacks = totalPacks,
                    readyEntries = readyEntries,
                    bytesPerSec = 0L,
                ),
            )
            return@withContext ThumbPackSyncResult(
                hasRemotePacks = true,
                totalPacks = totalPacks,
                localPacks = totalPacks,
                readyEntries = readyEntries,
                downloadedPacks = 0,
                stoppedByBudget = false,
                packVersion = remoteManifest.packVersion,
            )
        }

        val newState = LibraryPackState(manifest = remoteManifest)
        val keepFiles = HashSet<String>(remoteManifest.packs.size * 2 + 1)
        keepFiles += "manifest.json"

        // 1. Sync & parse all lightweight `.tidx` indices first (enables O(1) remote readAt even for evicted packs).
        val now = clockMs()
        for (spec in remoteManifest.packs) {
            coroutineContext.ensureActive()
            val idxFile = File(libDir, "${spec.packId}.tidx")
            val packFile = File(libDir, "${spec.packId}.tpack")
            keepFiles += idxFile.name
            keepFiles += packFile.name

            val idxBytes: ByteArray? = if (idxFile.isFile && idxFile.length() == spec.idxBytes) {
                runCatching { idxFile.readBytes() }.getOrNull()?.takeIf { sha256Hex(it) == spec.idxSha256 }
            } else {
                null
            }
            val verifiedIdx = idxBytes ?: downloadAndVerifySmall(
                backend = backend,
                relPath = spec.idxRelPath,
                expectedBytes = spec.idxBytes,
                expectedSha256 = spec.idxSha256,
                targetFile = idxFile,
            )
            if (verifiedIdx != null) {
                loadIdxIntoState(newState, spec, verifiedIdx)
            }
            val packLocal = packFile.isFile && packFile.length() == spec.packBytes &&
                prevState?.packsById?.get(spec.packId)?.spec?.packSha256 == spec.packSha256 &&
                prevState.packsById[spec.packId]?.isLocal == true
            newState.packsById[spec.packId] = LocalPackMeta(
                spec = spec,
                isLocal = packLocal,
                lastAccessMs = prevState?.packsById?.get(spec.packId)?.lastAccessMs ?: now,
            )
        }
        libraryStates[libraryId] = newState
        recomputeGlobalCounters()
        bumpRevision()

        // 2. Download missing/changed `.tpack` segments in manifest order (`faces` first, then newest `grid`).
        val budgetCeiling = (maxWay1Bytes * PACK_BUDGET_FRACTION).toLong().coerceAtLeast(0L)
        var otherLibBytes = 0L
        for ((id, st) in libraryStates) {
            if (id != libraryId) {
                for (meta in st.packsById.values) {
                    if (meta.isLocal) otherLibBytes += meta.spec.packBytes
                }
            }
        }
        var currentLibLocalBytes = newState.packsById.values.filter { it.isLocal }.sumOf { it.spec.packBytes }
        var readyEntries = newState.packsById.values.filter { it.isLocal }.sumOf { it.spec.entryCount }
        var localPacks = newState.packsById.values.count { it.isLocal }
        var downloadedPacks = 0
        var stoppedByBudget = false

        val totalPacks = remoteManifest.packs.size
        onProgress?.invoke(
            ThumbPackSyncProgress(
                completedPacks = localPacks,
                totalPacks = totalPacks,
                readyEntries = readyEntries,
                bytesPerSec = 0L,
            ),
        )

        for (spec in remoteManifest.packs) {
            coroutineContext.ensureActive()
            val meta = newState.packsById[spec.packId] ?: continue
            if (meta.isLocal) continue

            val packFile = File(libDir, "${spec.packId}.tpack")
            // Also verify already-present file on disk even if prevState didn't track it (e.g. manifest update).
            if (packFile.isFile && packFile.length() == spec.packBytes && hasPackMagic(packFile)) {
                val diskSha = runCatching { sha256File(packFile) }.getOrNull()
                if (diskSha == spec.packSha256) {
                    meta.isLocal = true
                    meta.lastAccessMs = clockMs()
                    currentLibLocalBytes += spec.packBytes
                    localPacks++
                    readyEntries += spec.entryCount
                    recomputeGlobalCounters()
                    bumpRevision()
                    onProgress?.invoke(
                        ThumbPackSyncProgress(
                            completedPacks = localPacks,
                            totalPacks = totalPacks,
                            readyEntries = readyEntries,
                            bytesPerSec = 0L,
                        ),
                    )
                    continue
                }
            }

            val projectedTotal = otherLibBytes + currentLibLocalBytes + spec.packBytes
            val allowFirstPack = (otherLibBytes + currentLibLocalBytes) == 0L && spec.packBytes <= maxWay1Bytes
            if (!allowFirstPack && projectedTotal > budgetCeiling) {
                stoppedByBudget = true
                continue
            }

            val startNs = safeElapsedNanos()
            val tmpFile = File(libDir, ".tmp_${spec.packId}.tpack")
            var verified = false
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var actualBytes = 0L
                val buf = ByteArray(STREAM_BUFFER_BYTES)
                var lastEmitNs = startNs
                backend.openInputStream(spec.packRelPath).use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buf)
                            if (read <= 0) break
                            if (actualBytes == 0L && read >= PACK_MAGIC.size) {
                                for (mIdx in PACK_MAGIC.indices) {
                                    if (buf[mIdx] != PACK_MAGIC[mIdx]) {
                                        throw IllegalStateException("Bad .tpack magic for ${spec.packId}")
                                    }
                                }
                            }
                            digest.update(buf, 0, read)
                            output.write(buf, 0, read)
                            actualBytes += read
                            val nowNs = safeElapsedNanos()
                            if (onProgress != null && (nowNs - lastEmitNs) >= PROGRESS_EMIT_NS) {
                                lastEmitNs = nowNs
                                val elapsedSec = ((nowNs - startNs).coerceAtLeast(1L)) / 1_000_000_000.0
                                val speed = (actualBytes / elapsedSec).toLong()
                                onProgress(
                                    ThumbPackSyncProgress(
                                        completedPacks = localPacks,
                                        totalPacks = totalPacks,
                                        readyEntries = readyEntries,
                                        bytesPerSec = speed,
                                    ),
                                )
                            }
                        }
                        output.flush()
                    }
                }
                val actualSha = digest.digest().toHexLower()
                verified = actualBytes == spec.packBytes && actualSha == spec.packSha256 && hasPackMagic(tmpFile)
                if (verified) {
                    evictChannel(packFile)
                    if (moveReplacing(tmpFile, packFile)) {
                        val elapsedSec = ((safeElapsedNanos() - startNs).coerceAtLeast(1L)) / 1_000_000_000.0
                        val speed = (actualBytes / elapsedSec).toLong()
                        meta.isLocal = true
                        meta.lastAccessMs = clockMs()
                        currentLibLocalBytes += spec.packBytes
                        localPacks++
                        downloadedPacks++
                        readyEntries += spec.entryCount
                        recomputeGlobalCounters()
                        bumpRevision()
                        onProgress?.invoke(
                            ThumbPackSyncProgress(
                                completedPacks = localPacks,
                                totalPacks = totalPacks,
                                readyEntries = readyEntries,
                                bytesPerSec = speed,
                            ),
                        )
                    } else {
                        tmpFile.delete()
                    }
                } else {
                    tmpFile.delete()
                }
            } catch (c: CancellationException) {
                tmpFile.delete()
                throw c
            } catch (_: Throwable) {
                tmpFile.delete()
            }
        }

        // 3. Persist manifest atomically and prune superseded files.
        val tmpManifest = File(libDir, ".tmp_manifest.json")
        val finalManifest = File(libDir, "manifest.json")
        runCatching {
            tmpManifest.writeText(remoteManifest.toJson(), StandardCharsets.UTF_8)
            moveReplacing(tmpManifest, finalManifest)
        }.onFailure { tmpManifest.delete() }

        libDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name !in keepFiles) {
                evictChannel(f)
                runCatching { f.delete() }
            }
        }
        recomputeGlobalCounters()

        ThumbPackSyncResult(
            hasRemotePacks = true,
            totalPacks = totalPacks,
            localPacks = localPacks,
            readyEntries = readyEntries,
            downloadedPacks = downloadedPacks,
            stoppedByBudget = stoppedByBudget,
            packVersion = remoteManifest.packVersion,
        )
    }

    override fun trimToBudget(maxBytes: Long): Long {
        val target = maxBytes.coerceAtLeast(0L)
        var used = totalUsedBytes.get()
        if (used <= target) return used

        data class EvictCandidate(val libId: String, val meta: LocalPackMeta)
        val candidates = ArrayList<EvictCandidate>()
        for ((libId, state) in libraryStates) {
            for (meta in state.packsById.values) {
                if (meta.isLocal) {
                    candidates += EvictCandidate(libId, meta)
                }
            }
        }
        // Evict oldest grid packs first, keeping faces packs last (and preserving .tidx for remote readAt).
        candidates.sortWith(
            compareBy<EvictCandidate> { if (it.meta.spec.kind == "faces") 1 else 0 }
                .thenBy { it.meta.lastAccessMs }
                .thenBy { it.meta.spec.newestCapturedAtMs },
        )
        for (c in candidates) {
            if (used <= target) break
            val file = File(File(rootDir, c.libId), "${c.meta.spec.packId}.tpack")
            evictChannel(file)
            runCatching { file.delete() }
            c.meta.isLocal = false
            used = (used - c.meta.spec.packBytes).coerceAtLeast(0L)
        }
        recomputeGlobalCounters()
        return totalUsedBytes.get()
    }

    override fun evictLibrary(libraryId: String) {
        libraryStates.remove(libraryId)
        val libDir = File(rootDir, libraryId)
        if (libDir.isDirectory) {
            libDir.listFiles()?.forEach { f ->
                evictChannel(f)
                runCatching { f.delete() }
            }
            runCatching { libDir.delete() }
        }
        recomputeGlobalCounters()
    }

    override fun evictAll() {
        closeAllChannels()
        libraryStates.clear()
        rootDir.listFiles()?.forEach { f ->
            runCatching { f.deleteRecursively() }
        }
        totalUsedBytes.set(0L)
        totalEntryCount.set(0)
    }

    private fun markPackMissingLocal(meta: LocalPackMeta) {
        if (meta.isLocal) {
            meta.isLocal = false
            recomputeGlobalCounters()
        }
    }

    private fun recomputeGlobalCounters() {
        var bytesSum = 0L
        var entriesSum = 0
        for (state in libraryStates.values) {
            for (meta in state.packsById.values) {
                if (meta.isLocal) {
                    bytesSum += meta.spec.packBytes
                    entriesSum += meta.spec.entryCount
                }
            }
        }
        totalUsedBytes.set(bytesSum)
        totalEntryCount.set(entriesSum)
    }

    private fun loadIdxIntoState(state: LibraryPackState, spec: ThumbPackSpec, idxBytes: ByteArray) {
        val text = String(idxBytes, StandardCharsets.UTF_8)
        val lines = text.split('\n')
        if (lines.isEmpty() || lines[0].trim() != IDX_HEADER) return
        for (i in 1 until lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty()) continue
            val tab1 = line.indexOf('\t')
            if (tab1 <= 0) continue
            val tab2 = line.indexOf('\t', tab1 + 1)
            if (tab2 <= tab1 + 1) continue
            val key = line.substring(0, tab1).lowercase(Locale.ROOT)
            val offset = line.substring(tab1 + 1, tab2).toLongOrNull() ?: continue
            val length = line.substring(tab2 + 1).toIntOrNull() ?: continue
            if (offset < PACK_HEADER_BYTES || length <= 0 || length > MAX_SINGLE_THUMB_BYTES) continue
            // Manifest order is newest-first -> putIfAbsent keeps LSM shadowing semantics!
            state.entries.putIfAbsent(
                entryMapKey(spec.kind, key),
                PackEntryLoc(
                    packId = spec.packId,
                    packRelPath = spec.packRelPath,
                    offset = offset,
                    length = length,
                ),
            )
        }
    }

    private suspend fun downloadAndVerifySmall(
        backend: StorageBackend,
        relPath: String,
        expectedBytes: Long,
        expectedSha256: String,
        targetFile: File,
    ): ByteArray? {
        val tmpFile = File(targetFile.parentFile, ".tmp_${targetFile.name}")
        return try {
            val bytes = backend.openInputStream(relPath).use { it.readBytes() }
            if (bytes.size.toLong() != expectedBytes || sha256Hex(bytes) != expectedSha256) {
                return null
            }
            tmpFile.writeBytes(bytes)
            moveReplacing(tmpFile, targetFile)
            bytes
        } catch (c: CancellationException) {
            tmpFile.delete()
            throw c
        } catch (_: Throwable) {
            tmpFile.delete()
            null
        }
    }

    private fun getOrOpenChannel(file: File): FileChannel? {
        val key = file.absolutePath
        synchronized(channelLock) {
            openChannels[key]?.let { existing ->
                if (existing.isOpen) return existing
                openChannels.remove(key)
            }
            if (!file.isFile) return null
            val opened = runCatching {
                FileChannel.open(file.toPath(), StandardOpenOption.READ)
            }.getOrNull() ?: return null
            openChannels[key] = opened
            return opened
        }
    }

    private fun evictChannel(file: File) {
        val key = file.absolutePath
        synchronized(channelLock) {
            openChannels.remove(key)?.let { ch ->
                runCatching { ch.close() }
            }
        }
    }

    private fun closeAllChannels() {
        synchronized(channelLock) {
            openChannels.values.forEach { ch -> runCatching { ch.close() } }
            openChannels.clear()
        }
    }

    private fun hasPackMagic(file: File): Boolean = runCatching {
        if (file.length() < PACK_HEADER_BYTES) return@runCatching false
        file.inputStream().use { input ->
            val hdr = ByteArray(PACK_MAGIC.size)
            var read = 0
            while (read < hdr.size) {
                val n = input.read(hdr, read, hdr.size - read)
                if (n <= 0) break
                read += n
            }
            read == hdr.size && hdr.contentEquals(PACK_MAGIC)
        }
    }.getOrDefault(false)

    private fun moveReplacing(src: File, dst: File): Boolean = runCatching {
        Files.move(
            src.toPath(),
            dst.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }.recoverCatching {
        Files.move(
            src.toPath(),
            dst.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
    }.isSuccess

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().toHexLower()
    }

    private fun ByteArray.toHexLower(): String = buildString(size * 2) {
        for (b in this@toHexLower) {
            val v = b.toInt() and 0xFF
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 0x0F])
        }
    }

    private fun safeElapsedNanos(): Long =
        runCatching { SystemClock.elapsedRealtimeNanos() }.getOrElse { System.nanoTime() }

    private fun entryMapKey(kind: String, normKey: String): String = "$kind|$normKey"

    companion object {
        const val SUBDIR_PACKS = "packs"
        const val MANIFEST_REL = ".localalbum/thumbs/packs/manifest.json"
        const val IDX_HEADER = "# LATI 1"
        val PACK_MAGIC: ByteArray = "LATP0001".toByteArray(StandardCharsets.US_ASCII)
        const val PACK_HEADER_BYTES: Long = 8L
        private const val MAX_SINGLE_THUMB_BYTES: Int = 4 * 1024 * 1024
        private const val MAX_OPEN_CHANNELS: Int = 24
        private const val STREAM_BUFFER_BYTES: Int = 256 * 1024
        private const val PACK_BUDGET_FRACTION: Double = 0.92
        private const val PROGRESS_EMIT_NS: Long = 200_000_000L

        /** Extracts hex faceKey from `.localalbum/thumbs/faces/ab/cd/<faceKey>.webp`. */
        fun extractHexKeyFromRelPath(relPath: String): String? {
            val name = relPath.substringAfterLast('/')
            if (!name.endsWith(".webp", ignoreCase = true)) return null
            val stem = name.dropLast(5).lowercase(Locale.ROOT)
            if (stem.length < 4) return null
            return if (stem.all { it in '0'..'9' || it in 'a'..'f' }) stem else null
        }
    }
}
