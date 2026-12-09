package com.renyxin.localalbum.core.portable

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbCredentialStore
import com.renyxin.localalbum.core.storage.SmbShareKey
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Smart path probe & dual-channel claiming for `.localalbum/` portable libraries and
 * unindexed external directories (`"待电脑识别"`).
 */
class PortableLibraryProbe(
    private val database: AppDatabase,
    private val storageBackendRegistry: StorageBackendRegistry,
    private val smbCredentialStore: SmbCredentialStore? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ancestorLibraryDetector: (suspend (ProbeCandidate) -> String?)? = null,
) {

    data class LibraryMetadata(
        val libraryId: String,
        val alias: String,
        val formatVersion: Int = 1,
        val createdAtMs: Long = 0L,
    )

    data class ScanLeaseInfo(
        val ownerDeviceId: String,
        val ownerName: String,
        val mode: String = "",
        val progress: Float = 0f,
        val heartbeatAtMs: Long = 0L,
        val leaseExpiresAtMs: Long = 0L,
        val currentStage: String = "",
        val processedCount: Int = 0,
        val totalCount: Int = 0,
    ) {
        fun isActive(nowMs: Long): Boolean = leaseExpiresAtMs > 0L && nowMs <= leaseExpiresAtMs
    }

    data class ManifestSummary(
        val snapshotVersion: String,
        val mediaCount: Int = 0,
        val spaces: List<String> = emptyList(),
    )

    sealed interface ProbeCandidate {
        data class Local(
            val rootPath: String,
            val alias: String? = null,
        ) : ProbeCandidate

        data class Saf(
            val treeUri: String,
            val displayName: String? = null,
        ) : ProbeCandidate

        data class Smb(
            val host: String,
            val port: Int = 445,
            val share: String,
            val subdir: String = "",
            val username: String? = null,
            val password: String? = null,
            val alias: String? = null,
        ) : ProbeCandidate
    }

    sealed interface ProbeResult {
        data class ExistingLibrary(
            val metadata: LibraryMetadata,
            val lease: ScanLeaseInfo?,
            val hasActiveLease: Boolean,
            val manifestSummary: ManifestSummary?,
            val existingVolume: LibraryVolumeEntity?,
            val isWritable: Boolean,
        ) : ProbeResult

        data class UnindexedDirectory(
            val candidate: ProbeCandidate,
            val writable: Boolean,
            val statusLabel: String = UNINDEXED_STATUS_LABEL,
        ) : ProbeResult

        data class NestedRootRejected(
            val reason: String,
            val conflictingRoot: String? = null,
        ) : ProbeResult

        data class Timeout(val timeoutMs: Long) : ProbeResult

        data class Unreachable(val message: String) : ProbeResult
    }

    suspend fun probe(
        backend: StorageBackend,
        candidate: ProbeCandidate,
        timeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
    ): ProbeResult = withContext(Dispatchers.IO) {
        val effectiveTimeout = timeoutMs.coerceAtLeast(100L)
        try {
            val result = withTimeoutOrNull(effectiveTimeout) {
                probeInternal(backend, candidate)
            }
            result ?: ProbeResult.Timeout(effectiveTimeout)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            ProbeResult.Unreachable(t.message ?: t::class.java.simpleName)
        }
    }

    private suspend fun probeInternal(
        backend: StorageBackend,
        candidate: ProbeCandidate,
    ): ProbeResult {
        // 1. Reject nested roots against already-registered LibraryVolumeEntity roots.
        val registeredVolumes = database.libraryVolumeDao().getAll()
        findRegisteredNestedConflict(candidate, registeredVolumes)?.let { conflict ->
            return ProbeResult.NestedRootRejected(
                reason = "所选目录与已登记的便携库存在父子嵌套关系，禁止嵌套挂载",
                conflictingRoot = conflict,
            )
        }

        // 2. Walk ancestor directories for `.localalbum/library.json`.
        findAncestorLibraryRoot(candidate)?.let { ancestorRoot ->
            return ProbeResult.NestedRootRejected(
                reason = "上级目录已包含便携库（.localalbum/library.json），禁止在子目录重复建库",
                conflictingRoot = ancestorRoot,
            )
        }

        // 3. Probe `.localalbum/library.json` on the candidate itself.
        val hasLibraryJson = runCatching { backend.exists(LIBRARY_JSON_REL) }.getOrElse { err ->
            return ProbeResult.Unreachable(err.message ?: "无法访问目标目录")
        }

        if (!hasLibraryJson) {
            // Check immediate subdirectories (bounded) so we don't wrap an existing child `.localalbum/`.
            val childConflict = findImmediateChildLibrary(backend)
            if (childConflict != null) {
                return ProbeResult.NestedRootRejected(
                    reason = "子目录中已存在便携库（$childConflict），禁止嵌套父目录",
                    conflictingRoot = childConflict,
                )
            }
            return ProbeResult.UnindexedDirectory(
                candidate = candidate,
                writable = backend.isWritable,
                statusLabel = UNINDEXED_STATUS_LABEL,
            )
        }

        val metadata = when (val metaRead = readLibraryMetadataWithReason(backend)) {
            is MetadataReadOutcome.Success -> metaRead.metadata
            is MetadataReadOutcome.PermissionDenied -> return ProbeResult.Unreachable(
                "无权限读取 .localalbum/library.json（Android 11+ 请改用 USB (SAF) 选择目录，或在系统设置授予“所有文件访问权限”）",
            )
            is MetadataReadOutcome.Invalid -> return ProbeResult.Unreachable(
                "无法解析 .localalbum/library.json",
            )
        }
        val now = clockMs()
        val lease = readScanLease(backend)
        val hasActiveLease = lease?.isActive(now) == true
        val manifestSummary = readManifestSummary(backend)
        val existingVolume = database.libraryVolumeDao().getById(metadata.libraryId)

        return ProbeResult.ExistingLibrary(
            metadata = metadata,
            lease = lease,
            hasActiveLease = hasActiveLease,
            manifestSummary = manifestSummary,
            existingVolume = existingVolume,
            isWritable = backend.isWritable,
        )
    }

    suspend fun claimOrMergeVolume(
        backend: StorageBackend,
        candidate: ProbeCandidate,
        metadata: LibraryMetadata? = null,
        initializeIfMissing: Boolean = false,
        aliasOverride: String? = null,
        smbCredentialKey: String? = null,
    ): LibraryVolumeEntity = withContext(Dispatchers.IO) {
        val registeredVolumes = database.libraryVolumeDao().getAll()
        findRegisteredNestedConflict(candidate, registeredVolumes)?.let { conflict ->
            throw IllegalArgumentException("Nested root rejected against $conflict")
        }
        findAncestorLibraryRoot(candidate)?.let { ancestorRoot ->
            throw IllegalArgumentException("Nested root rejected under $ancestorRoot")
        }

        val resolvedMetadata = metadata
            ?: readLibraryMetadataIfExists(backend)
            ?: if (initializeIfMissing) {
                if (!backend.isWritable) {
                    throw SecurityException("目标目录只读，无法初始化 .localalbum/library.json")
                }
                val newId = UUID.randomUUID().toString().replace("-", "").take(16)
                val defaultAlias = aliasOverride?.trim()?.takeIf { it.isNotEmpty() }
                    ?: defaultAliasForCandidate(candidate)
                val created = LibraryMetadata(
                    libraryId = newId,
                    alias = defaultAlias,
                    formatVersion = 1,
                    createdAtMs = clockMs(),
                )
                val payload = JSONObject().apply {
                    put("libraryId", created.libraryId)
                    put("alias", created.alias)
                    put("formatVersion", created.formatVersion)
                    put("createdAtMs", created.createdAtMs)
                }
                backend.writeAtomic(LIBRARY_JSON_REL) { out ->
                    out.write(payload.toString(2).toByteArray(StandardCharsets.UTF_8))
                }
                created
            } else {
                val deterministicId = "unidx-" + sha256Hex(candidateIdentityKey(candidate)).take(16)
                LibraryMetadata(
                    libraryId = deterministicId,
                    alias = aliasOverride?.trim()?.takeIf { it.isNotEmpty() }
                        ?: defaultAliasForCandidate(candidate),
                    formatVersion = 1,
                    createdAtMs = clockMs(),
                )
            }

        val existing = database.libraryVolumeDao().getById(resolvedMetadata.libraryId)
        val desiredAlias = aliasOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolvedMetadata.alias.takeIf { it.isNotBlank() }
            ?: existing?.alias
            ?: defaultAliasForCandidate(candidate)

        val merged = mergeChannelIntoVolume(
            existing = existing,
            libraryId = resolvedMetadata.libraryId,
            alias = desiredAlias,
            candidate = candidate,
            isWritable = backend.isWritable,
            smbCredentialKey = smbCredentialKey,
            mountedAtMs = clockMs(),
        )
        database.libraryVolumeDao().upsert(merged)
        if (backend.libraryId == merged.libraryId) {
            storageBackendRegistry.register(backend)
        }
        val hasSnapshotManifest = runCatching {
            backend.exists(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL)
        }.getOrDefault(false)
        if (!hasSnapshotManifest) {
            PortableExternalDiscovery.discoverAndInsertUnindexed(
                libraryId = merged.libraryId,
                backend = backend,
                database = database,
                nowMs = clockMs(),
            )
        }
        merged
    }

    suspend fun readActiveLeaseStatus(
        volume: LibraryVolumeEntity,
        backend: StorageBackend,
    ): PortableLeaseStatus? = withContext(Dispatchers.IO) {
        val lease = readScanLease(backend) ?: return@withContext null
        val now = clockMs()
        if (!lease.isActive(now)) return@withContext null
        PortableLeaseStatus(
            libraryId = volume.libraryId,
            alias = volume.alias,
            ownerName = lease.ownerName.ifBlank { lease.ownerDeviceId.ifBlank { "电脑扫描器" } },
            currentStage = lease.currentStage,
            processedCount = lease.processedCount,
            totalCount = lease.totalCount,
            progress = lease.progress,
            leaseExpiresAtMs = lease.leaseExpiresAtMs,
            isWritable = backend.isWritable,
            lastSnapshotVersion = volume.lastSnapshotVersion,
        )
    }

    private suspend fun readLibraryMetadataIfExists(backend: StorageBackend): LibraryMetadata? {
        if (!runCatching { backend.exists(LIBRARY_JSON_REL) }.getOrDefault(false)) return null
        return readLibraryMetadata(backend)
    }

    private sealed interface MetadataReadOutcome {
        data class Success(val metadata: LibraryMetadata) : MetadataReadOutcome
        data object PermissionDenied : MetadataReadOutcome
        data object Invalid : MetadataReadOutcome
    }

    private suspend fun readLibraryMetadata(backend: StorageBackend): LibraryMetadata? =
        (readLibraryMetadataWithReason(backend) as? MetadataReadOutcome.Success)?.metadata

    private suspend fun readLibraryMetadataWithReason(backend: StorageBackend): MetadataReadOutcome =
        try {
            val text = backend.openInputStream(LIBRARY_JSON_REL)
                .bufferedReader(StandardCharsets.UTF_8)
                .use { it.readText() }
            val obj = JSONObject(text)
            val libId = MediaLocator.validateLibraryId(obj.optString("libraryId", "").trim())
            val alias = obj.optString("alias", "").trim().ifBlank { libId }
            val formatVersion = obj.optInt("formatVersion", 1)
            val createdAtMs = obj.optLong("createdAtMs", 0L)
            MetadataReadOutcome.Success(
                LibraryMetadata(
                    libraryId = libId,
                    alias = alias,
                    formatVersion = formatVersion,
                    createdAtMs = createdAtMs,
                ),
            )
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (isPermissionDeniedThrowable(t)) {
                MetadataReadOutcome.PermissionDenied
            } else {
                MetadataReadOutcome.Invalid
            }
        }

    private fun isPermissionDeniedThrowable(root: Throwable): Boolean {
        var cur: Throwable? = root
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is SecurityException ||
                cur.javaClass.name == "java.nio.file.AccessDeniedException"
            ) {
                return true
            }
            val msg = cur.message.orEmpty()
            if (msg.contains("EACCES", ignoreCase = true) ||
                msg.contains("Permission denied", ignoreCase = true) ||
                msg.contains("Operation not permitted", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    suspend fun readScanLease(backend: StorageBackend): ScanLeaseInfo? =
        runCatching {
            if (!backend.exists(SCAN_LEASE_JSON_REL)) return@runCatching null
            val text = backend.openInputStream(SCAN_LEASE_JSON_REL)
                .bufferedReader(StandardCharsets.UTF_8)
                .use { it.readText() }
            val obj = JSONObject(text)
            val heartbeat = when {
                obj.has("heartbeatAtMs") && !obj.isNull("heartbeatAtMs") -> obj.optLong("heartbeatAtMs", 0L)
                else -> obj.optLong("heartbeatAt", 0L)
            }
            val expires = when {
                obj.has("leaseExpiresAtMs") && !obj.isNull("leaseExpiresAtMs") -> obj.optLong("leaseExpiresAtMs", 0L)
                else -> obj.optLong("leaseExpiresAt", 0L)
            }
            ScanLeaseInfo(
                ownerDeviceId = obj.optString("ownerDeviceId", "").trim(),
                ownerName = obj.optString("ownerName", "").trim(),
                mode = obj.optString("mode", "").trim(),
                progress = obj.optDouble("progress", 0.0).toFloat().coerceIn(0f, 1f),
                heartbeatAtMs = heartbeat,
                leaseExpiresAtMs = expires,
                currentStage = obj.optString("currentStage", "").trim(),
                processedCount = obj.optInt("processedCount", 0),
                totalCount = obj.optInt("totalCount", 0),
            )
        }.getOrNull()

    private suspend fun readManifestSummary(backend: StorageBackend): ManifestSummary? =
        runCatching {
            if (!backend.exists(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL)) return@runCatching null
            val text = backend.openInputStream(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL)
                .bufferedReader(StandardCharsets.UTF_8)
                .use { it.readText() }
            val obj = JSONObject(text)
            val version = obj.optString("snapshotVersion", "").trim()
            if (version.isEmpty()) return@runCatching null
            val mediaCount = obj.optInt("mediaCount", 0)
            val spacesArr = obj.optJSONArray("spaces") ?: JSONArray()
            val spaces = ArrayList<String>(spacesArr.length())
            for (i in 0 until spacesArr.length()) {
                val s = spacesArr.optString(i, "").trim()
                if (s.isNotEmpty()) spaces += s
            }
            ManifestSummary(
                snapshotVersion = version,
                mediaCount = mediaCount,
                spaces = spaces,
            )
        }.getOrNull()

    private suspend fun findImmediateChildLibrary(backend: StorageBackend): String? {
        val entries = runCatching { backend.listFiles("") }.getOrDefault(emptyList())
        val dirs = entries.filter { it.isDirectory && it.name != ".localalbum" }.take(MAX_CHILD_DIR_CHECKS)
        for (dir in dirs) {
            val childRel = "${dir.relPath}/$LIBRARY_JSON_REL"
            if (runCatching { backend.exists(childRel) }.getOrDefault(false)) {
                return dir.relPath
            }
        }
        return null
    }

    private suspend fun findAncestorLibraryRoot(candidate: ProbeCandidate): String? {
        ancestorLibraryDetector?.invoke(candidate)?.let { return it }
        return when (candidate) {
            is ProbeCandidate.Local -> {
                var parent = runCatching { File(candidate.rootPath).canonicalFile.parentFile }.getOrNull()
                var depth = 0
                while (parent != null && depth < MAX_ANCESTOR_DEPTH) {
                    val marker = File(parent, LIBRARY_JSON_REL)
                    if (marker.isFile) return parent.absolutePath
                    parent = parent.parentFile
                    depth++
                }
                null
            }
            is ProbeCandidate.Saf,
            is ProbeCandidate.Smb -> null
        }
    }

    private fun findRegisteredNestedConflict(
        candidate: ProbeCandidate,
        existingVolumes: List<LibraryVolumeEntity>,
    ): String? {
        return when (candidate) {
            is ProbeCandidate.Local -> {
                val candNorm = normalizeLocalPath(candidate.rootPath)
                existingVolumes.firstNotNullOfOrNull { vol ->
                    val existingPath = vol.localRootPath?.trim()?.takeIf { it.isNotEmpty() } ?: return@firstNotNullOfOrNull null
                    val existNorm = normalizeLocalPath(existingPath)
                    if (isStrictPathNesting(candNorm, existNorm)) existingPath else null
                }
            }
            is ProbeCandidate.Saf -> {
                val candParts = parseSafTreeParts(candidate.treeUri) ?: return null
                existingVolumes.firstNotNullOfOrNull { vol ->
                    val existingUri = vol.safTreeUri?.trim()?.takeIf { it.isNotEmpty() } ?: return@firstNotNullOfOrNull null
                    val existParts = parseSafTreeParts(existingUri) ?: return@firstNotNullOfOrNull null
                    if (candParts.first == existParts.first && isStrictPathNesting(candParts.second, existParts.second)) {
                        existingUri
                    } else {
                        null
                    }
                }
            }
            is ProbeCandidate.Smb -> {
                val candHost = candidate.host.trim().lowercase(Locale.ROOT)
                val candPort = candidate.port.takeIf { it > 0 } ?: 445
                val candShare = candidate.share.trim().lowercase(Locale.ROOT)
                val candSub = normalizeSmbSubdir(candidate.subdir)
                existingVolumes.firstNotNullOfOrNull { vol ->
                    val exHost = vol.smbHost?.trim()?.lowercase(Locale.ROOT) ?: return@firstNotNullOfOrNull null
                    val exPort = vol.smbPort.takeIf { it > 0 } ?: 445
                    val exShare = vol.smbShare?.trim()?.lowercase(Locale.ROOT) ?: return@firstNotNullOfOrNull null
                    if (candHost == exHost && candPort == exPort && candShare == exShare) {
                        val exSub = normalizeSmbSubdir(vol.smbSubdir.orEmpty())
                        if (isStrictSubdirNesting(candSub, exSub)) {
                            "smb://$exHost:$exPort/$exShare/${exSub}".trimEnd('/')
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
            }
        }
    }

    private fun mergeChannelIntoVolume(
        existing: LibraryVolumeEntity?,
        libraryId: String,
        alias: String,
        candidate: ProbeCandidate,
        isWritable: Boolean,
        smbCredentialKey: String?,
        mountedAtMs: Long,
    ): LibraryVolumeEntity {
        val base = existing ?: LibraryVolumeEntity(
            libraryId = libraryId,
            alias = alias,
            transportKind = transportKindFor(candidate),
        )
        return when (candidate) {
            is ProbeCandidate.Local -> base.copy(
                alias = alias,
                transportKind = base.transportKind.ifBlank { LibraryVolumeEntity.TRANSPORT_LOCAL },
                localRootPath = normalizeLocalPath(candidate.rootPath),
                localReadOnly = !isWritable,
                isOnline = true,
                lastMountedAtMs = mountedAtMs,
            )
            is ProbeCandidate.Saf -> base.copy(
                alias = alias,
                transportKind = base.transportKind.ifBlank { LibraryVolumeEntity.TRANSPORT_SAF },
                safTreeUri = candidate.treeUri.trim(),
                safReadOnly = !isWritable,
                isOnline = true,
                lastMountedAtMs = mountedAtMs,
            )
            is ProbeCandidate.Smb -> base.copy(
                alias = alias,
                transportKind = base.transportKind.ifBlank { LibraryVolumeEntity.TRANSPORT_SMB },
                smbHost = candidate.host.trim(),
                smbPort = candidate.port.takeIf { it > 0 } ?: 445,
                smbShare = candidate.share.trim(),
                smbSubdir = normalizeSmbSubdir(candidate.subdir).ifEmpty { null },
                smbUsername = candidate.username?.trim()?.takeIf { it.isNotEmpty() },
                smbCredentialKey = smbCredentialKey ?: base.smbCredentialKey,
                smbReadOnly = !isWritable,
                isOnline = true,
                lastMountedAtMs = mountedAtMs,
            )
        }
    }

    companion object {
        const val DEFAULT_PROBE_TIMEOUT_MS = 2_000L
        const val LIBRARY_JSON_REL = ".localalbum/library.json"
        const val SCAN_LEASE_JSON_REL = ".localalbum/locks/scan.lease.json"
        const val UNINDEXED_STATUS_LABEL = "待电脑识别"
        private const val MAX_ANCESTOR_DEPTH = 32
        private const val MAX_CHILD_DIR_CHECKS = 32

        private fun transportKindFor(candidate: ProbeCandidate): String = when (candidate) {
            is ProbeCandidate.Local -> LibraryVolumeEntity.TRANSPORT_LOCAL
            is ProbeCandidate.Saf -> LibraryVolumeEntity.TRANSPORT_SAF
            is ProbeCandidate.Smb -> LibraryVolumeEntity.TRANSPORT_SMB
        }

        private fun defaultAliasForCandidate(candidate: ProbeCandidate): String = when (candidate) {
            is ProbeCandidate.Local -> File(candidate.rootPath).name.ifBlank { "本地外置目录" }
            is ProbeCandidate.Saf -> candidate.displayName?.takeIf { it.isNotBlank() } ?: "USB 外置盘"
            is ProbeCandidate.Smb -> buildString {
                append(candidate.share.trim().ifBlank { candidate.host.trim() })
                val sub = normalizeSmbSubdir(candidate.subdir)
                if (sub.isNotEmpty()) {
                    append('/')
                    append(sub.substringAfterLast('/'))
                }
            }.ifBlank { "NAS 共享" }
        }

        private fun candidateIdentityKey(candidate: ProbeCandidate): String = when (candidate) {
            is ProbeCandidate.Local -> "local:${normalizeLocalPath(candidate.rootPath)}"
            is ProbeCandidate.Saf -> "saf:${candidate.treeUri.trim()}"
            is ProbeCandidate.Smb -> "smb:${candidate.host.trim().lowercase(Locale.ROOT)}:${candidate.port}/${candidate.share.trim().lowercase(Locale.ROOT)}/${normalizeSmbSubdir(candidate.subdir)}"
        }

        private fun normalizeLocalPath(raw: String): String {
            val file = File(raw.trim())
            val resolved = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
            return if (resolved.length > 1) resolved.trimEnd('/', '\\') else resolved
        }

        private fun normalizeSmbSubdir(raw: String): String =
            raw.replace('\\', '/').trim().trim('/')

        private fun isStrictPathNesting(a: String, b: String): Boolean {
            if (a == b) return false
            val prefixA = if (a == "/" || a.endsWith(":")) a else "$a/"
            val prefixB = if (b == "/" || b.endsWith(":")) b else "$b/"
            return a.startsWith(prefixB) || b.startsWith(prefixA)
        }

        private fun isStrictDescendant(descendant: String, ancestor: String): Boolean {
            if (descendant == ancestor) return false
            val prefix = if (ancestor == "/" || ancestor.endsWith(":")) ancestor else "$ancestor/"
            return descendant.startsWith(prefix)
        }

        fun createDefaultAncestorLibraryDetector(
            context: Context,
            smbConnectionPool: SmbConnectionPool? = null,
        ): suspend (ProbeCandidate) -> String? {
            val appContext = context.applicationContext
            return { candidate ->
                when (candidate) {
                    is ProbeCandidate.Local -> null
                    is ProbeCandidate.Saf -> detectSafAncestorLibrary(appContext, candidate)
                    is ProbeCandidate.Smb -> detectSmbAncestorLibrary(smbConnectionPool, candidate)
                }
            }
        }

        private fun detectSafAncestorLibrary(
            context: Context,
            candidate: ProbeCandidate.Saf,
        ): String? {
            val candParts = parseSafTreeParts(candidate.treeUri) ?: return null
            val persisted = runCatching { context.contentResolver.persistedUriPermissions }.getOrDefault(emptyList())
            for (perm in persisted) {
                val permParts = parseSafTreeParts(perm.uri.toString()) ?: continue
                if (permParts.first != candParts.first) continue
                if (!isStrictDescendant(descendant = candParts.second, ancestor = permParts.second)) continue
                val prefix = if (permParts.second == "/" || permParts.second.endsWith(":")) {
                    permParts.second
                } else {
                    "${permParts.second}/"
                }
                val relFromPerm = candParts.second.removePrefix(prefix).trim('/')
                val relSegments = if (relFromPerm.isEmpty()) {
                    emptyList()
                } else {
                    relFromPerm.split('/').filter { it.isNotEmpty() }
                }
                if (relSegments.isEmpty()) continue
                var curDoc = runCatching { DocumentFile.fromTreeUri(context, perm.uri) }.getOrNull() ?: continue
                if (hasSafLibraryJson(curDoc)) {
                    return perm.uri.toString()
                }
                val maxSteps = minOf(relSegments.size - 1, MAX_ANCESTOR_DEPTH)
                for (idx in 0 until maxSteps) {
                    curDoc = curDoc.findFile(relSegments[idx]) ?: break
                    if (!curDoc.isDirectory) break
                    if (hasSafLibraryJson(curDoc)) {
                        return curDoc.uri.toString()
                    }
                }
            }

            if (candParts.first == "com.android.externalstorage.documents" &&
                candParts.second.startsWith("primary:")
            ) {
                val rel = candParts.second.removePrefix("primary:").trim('/')
                if (rel.isNotEmpty()) {
                    val extRoot = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
                    val extRootCanon = extRoot?.let { runCatching { it.canonicalPath }.getOrNull() }
                    if (extRoot != null && extRootCanon != null) {
                        var parent = File(extRoot, rel).parentFile
                        var depth = 0
                        while (parent != null && depth < MAX_ANCESTOR_DEPTH) {
                            val canon = runCatching { parent.canonicalPath }.getOrNull() ?: break
                            if (canon != extRootCanon && !canon.startsWith("$extRootCanon/")) break
                            if (File(parent, LIBRARY_JSON_REL).isFile) {
                                return parent.absolutePath
                            }
                            if (canon == extRootCanon) break
                            parent = parent.parentFile
                            depth++
                        }
                    }
                }
            }
            return null
        }

        private fun hasSafLibraryJson(dir: DocumentFile): Boolean {
            val metaDir = dir.findFile(".localalbum") ?: return false
            if (!metaDir.isDirectory) return false
            val libJson = metaDir.findFile("library.json") ?: return false
            return libJson.exists() && !libJson.isDirectory
        }

        private suspend fun detectSmbAncestorLibrary(
            smbConnectionPool: SmbConnectionPool?,
            candidate: ProbeCandidate.Smb,
        ): String? {
            if (smbConnectionPool == null) return null
            val candSub = normalizeSmbSubdir(candidate.subdir)
            if (candSub.isEmpty()) return null
            val segments = candSub.split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty()) return null
            val ancestors = ArrayList<String>(segments.size)
            for (len in segments.size - 1 downTo 1) {
                ancestors += segments.take(len).joinToString("/")
            }
            ancestors += ""

            val endpoint = SmbShareKey(
                host = candidate.host.trim(),
                port = candidate.port.takeIf { it > 0 } ?: 445,
                share = candidate.share.trim(),
                username = candidate.username?.trim()?.takeIf { it.isNotEmpty() },
                credentialKey = null,
            ).normalized()
            val secretChars = candidate.password?.takeIf { it.isNotEmpty() }?.toCharArray()
            return try {
                withTimeoutOrNull(1_000L) {
                    val lease = smbConnectionPool.acquireLease(endpoint, secretChars)
                    try {
                        var found: String? = null
                        for (ancestorSub in ancestors.take(MAX_ANCESTOR_DEPTH)) {
                            val rel = if (ancestorSub.isEmpty()) LIBRARY_JSON_REL else "$ancestorSub/$LIBRARY_JSON_REL"
                            if (lease.session.fileExists(rel)) {
                                found = "smb://${endpoint.host}:${endpoint.port}/${endpoint.share}/$ancestorSub".trimEnd('/')
                                break
                            }
                        }
                        found
                    } finally {
                        lease.release(invalidate = false)
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            } finally {
                if (secretChars != null) {
                    java.util.Arrays.fill(secretChars, '\u0000')
                    runCatching { smbConnectionPool.evictShare(endpoint) }
                }
            }
        }

        private fun isStrictSubdirNesting(a: String, b: String): Boolean {
            if (a == b) return false
            if (a.isEmpty() || b.isEmpty()) return true
            return a.startsWith("$b/") || b.startsWith("$a/")
        }

        private fun parseSafTreeParts(rawUri: String): Pair<String, String>? {
            val parsed = runCatching { Uri.parse(rawUri.trim()) }.getOrNull() ?: return null
            val authority = parsed.authority ?: return null
            val encodedPath = parsed.encodedPath ?: return null
            val treeMarker = "/tree/"
            val idx = encodedPath.indexOf(treeMarker)
            if (idx < 0) return null
            val docId = Uri.decode(encodedPath.substring(idx + treeMarker.length)).trimEnd('/')
            return authority to docId
        }

        private fun sha256Hex(raw: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(Locale.ROOT, it) }
    }
}

data class PortableLeaseStatus(
    val libraryId: String,
    val alias: String,
    val ownerName: String,
    val currentStage: String = "",
    val processedCount: Int = 0,
    val totalCount: Int = 0,
    val progress: Float = 0f,
    val leaseExpiresAtMs: Long = 0L,
    val isWritable: Boolean = false,
    val lastSnapshotVersion: String? = null,
)
