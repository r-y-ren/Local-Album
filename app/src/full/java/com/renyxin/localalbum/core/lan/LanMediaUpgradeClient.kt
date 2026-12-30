package com.renyxin.localalbum.core.lan

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.analysis.IncrementalFaceClusterAssigner
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.FtsTextCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.thumbnail.HeadFingerprint
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.dao.FaceClusterDao
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import com.renyxin.localalbum.data.db.entity.indexedMediaFtsOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * `full`-only LAN Full-Media Upgrade client communicating with PC companion `/api/lan/v1/...`
 * over plain `java.net.HttpURLConnection` (no third-party HTTP deps, no TLS/pairing).
 */
class LanMediaUpgradeClient(
    private val context: Context,
    private val database: AppDatabase,
    private val textCompanionRegistry: TextCompanionRegistry? = null,
    private val tempCacheDir: File = File(context.applicationContext.codeCacheDir, "lan_upgrade_cache"),
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    data class SlotDescriptor(
        val available: Boolean,
        val providerId: String?,
        val modelId: String?,
        val modelVersion: Int,
    )

    data class RemoteSpaceDescriptor(
        val spaceId: String,
        val textPackageAvailable: Boolean,
        val textPackageUrl: String?,
    )

    data class CapabilitiesResponse(
        val protocolVersion: String,
        val deviceName: String?,
        val activeSpaceId: String?,
        val textPackageAvailable: Boolean,
        val vlmAvailable: Boolean,
        val asrAvailable: Boolean,
        val slots: Map<String, SlotDescriptor>,
        val spaces: List<RemoteSpaceDescriptor>,
    )

    data class PendingLanCounts(
        val total: Int,
        val images: Int,
        val videos: Int,
    )

    data class UpgradeSummary(
        val totalAttempted: Int,
        val upgradedCount: Int,
        val failedCount: Int,
        val companionSpacesInstalled: List<String>,
        val failedCompanionSpaces: List<String>,
        val hasMorePending: Boolean,
        val lastError: String? = null,
        val skippedMissingCount: Int = 0,
        val lastCompanionError: String? = null,
    )

    class HttpStatusException(
        val statusCode: Int,
        val detail: String,
    ) : IOException("HTTP $statusCode: $detail")

    private data class OldFaceSnapshot(
        val face: FaceEntity,
        val clusterId: String,
        val clusterUuid: String,
        val personName: String?,
        val status: String,
        val tags: List<FaceClusterTagEntity>,
    ) {
        fun isAnnotated(): Boolean =
            !personName.isNullOrBlank() ||
                status != FaceClusterMetaEntity.STATUS_ACTIVE ||
                tags.isNotEmpty()
    }

    private data class VoteStats(
        val count: Int,
        val iouSum: Double,
    )

    private val faceClusterer = FaceClusterer()
    private val activeConnections = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    /** Immediately disconnects every in-flight HTTP connection so pause/cancel stops without waiting for socket timeout. */
    fun abortActiveRequests() {
        val snapshot = activeConnections.toList()
        activeConnections.clear()
        snapshot.forEach { conn ->
            runCatching { conn.disconnect() }
        }
    }

    private suspend fun <T> executeCancellable(
        conn: HttpURLConnection,
        shouldStop: () -> Boolean,
        block: (HttpURLConnection) -> T,
    ): T {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        if (shouldStop()) {
            runCatching { conn.disconnect() }
            throw CancellationException("LAN upgrade paused")
        }
        activeConnections.add(conn)
        val completionHandle = ctx[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { conn.disconnect() }
            }
        }
        return try {
            block(conn)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (io: IOException) {
            if (shouldStop() || !ctx.isActive) {
                throw CancellationException("LAN upgrade interrupted").apply { initCause(io) }
            }
            throw io
        } finally {
            completionHandle?.dispose()
            activeConnections.remove(conn)
            runCatching { conn.disconnect() }
        }
    }

    suspend fun fetchCapabilities(serverBaseUrl: String): CapabilitiesResponse = withContext(Dispatchers.IO) {
        val normalizedBase = normalizeBaseUrl(serverBaseUrl)
        val raw = httpGetString("$normalizedBase/api/lan/v1/capabilities")
        val json = JSONObject(raw)

        val slotsMap = LinkedHashMap<String, SlotDescriptor>()
        val slotsObj = json.optJSONObject("slots")
        if (slotsObj != null) {
            val keys = slotsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val slotJson = slotsObj.optJSONObject(key) ?: continue
                slotsMap[key] = SlotDescriptor(
                    available = slotJson.optBoolean("available", false),
                    providerId = slotJson.optNullableString("providerId"),
                    modelId = slotJson.optNullableString("modelId"),
                    modelVersion = slotJson.optInt("modelVersion", 1),
                )
            }
        }

        val spaces = ArrayList<RemoteSpaceDescriptor>()
        val spacesArr = json.optJSONArray("spaces")
        if (spacesArr != null) {
            for (i in 0 until spacesArr.length()) {
                val item = spacesArr.optJSONObject(i) ?: continue
                val spaceId = item.optNullableString("spaceId") ?: continue
                spaces.add(
                    RemoteSpaceDescriptor(
                        spaceId = spaceId,
                        textPackageAvailable = item.optBoolean("textPackageAvailable", false),
                        textPackageUrl = item.optNullableString("textPackageUrl"),
                    ),
                )
            }
        }

        val activeSpaceId = json.optNullableString("activeSpaceId")
            ?: json.optNullableString("spaceId")
        val topPkgAvail = json.optBoolean("textPackageAvailable", false)
        if (activeSpaceId != null && topPkgAvail && spaces.none { it.spaceId == activeSpaceId }) {
            spaces.add(
                RemoteSpaceDescriptor(
                    spaceId = activeSpaceId,
                    textPackageAvailable = true,
                    textPackageUrl = "/api/lan/v1/models/$activeSpaceId/text_package.zip",
                ),
            )
        }

        CapabilitiesResponse(
            protocolVersion = json.optString("protocolVersion", "lan-upgrade-v1"),
            deviceName = json.optNullableString("deviceName"),
            activeSpaceId = activeSpaceId,
            textPackageAvailable = topPkgAvail || spaces.any { it.textPackageAvailable },
            vlmAvailable = json.optBoolean("vlmAvailable", false),
            asrAvailable = json.optBoolean("asrAvailable", false),
            slots = slotsMap,
            spaces = spaces,
        )
    }

    suspend fun syncTextCompanions(
        serverBaseUrl: String,
        capabilities: CapabilitiesResponse,
        forceRefresh: Boolean = false,
        skipSpaces: Set<String> = emptySet(),
        shouldStop: () -> Boolean = { false },
        onDownloadProgress: ((spaceId: String, bytesRead: Long, totalBytes: Long) -> Unit)? = null,
        onAlreadyCached: ((spaceId: String) -> Unit)? = null,
        onRegisterError: ((spaceId: String, errorMessage: String) -> Unit)? = null,
    ): Pair<List<String>, List<String>> = withContext(Dispatchers.IO) {
        val registry = textCompanionRegistry ?: return@withContext emptyList<String>() to emptyList()
        val normalizedBase = normalizeBaseUrl(serverBaseUrl)
        val installed = ArrayList<String>()
        val failed = ArrayList<String>()

        for (space in capabilities.spaces) {
            currentCoroutineContext().ensureActive()
            if (shouldStop()) throw CancellationException("LAN upgrade paused during companion sync")
            if (!space.textPackageAvailable) continue
            if (!forceRefresh && space.spaceId in skipSpaces) continue
            if (!forceRefresh && registry.hasSpace(space.spaceId)) {
                onAlreadyCached?.invoke(space.spaceId)
                continue
            }
            if (!isSafeSpaceId(space.spaceId)) {
                failed.add(space.spaceId)
                continue
            }

            tempCacheDir.mkdirs()
            val tempZip = File(tempCacheDir, "text_pkg_${UUID.randomUUID()}.zip")
            try {
                val endpoint = resolveSpacePackageUrl(normalizedBase, space)
                downloadToFile(
                    url = endpoint,
                    targetFile = tempZip,
                    shouldStop = shouldStop,
                ) { bytesRead, totalBytes ->
                    onDownloadProgress?.invoke(space.spaceId, bytesRead, totalBytes)
                }
                val result = registry.registerFromZip(tempZip)
                if (result.isSuccess) {
                    installed.add(result.getOrThrow().spaceId)
                } else {
                    val err = result.exceptionOrNull()
                    val msg = err?.message ?: err?.javaClass?.simpleName ?: "伴侣包校验失败"
                    Log.w(TAG, "Rejected text_package.zip for ${space.spaceId}: $msg", err)
                    onRegisterError?.invoke(space.spaceId, msg)
                    failed.add(space.spaceId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                Log.w(TAG, "Failed downloading/registering text_package.zip for ${space.spaceId}: $msg", t)
                onRegisterError?.invoke(space.spaceId, msg)
                failed.add(space.spaceId)
            } finally {
                runCatching { tempZip.delete() }
            }
        }
        installed to failed
    }

    suspend fun queryPendingCounts(): PendingLanCounts = withContext(Dispatchers.IO) {
        val mediaDao = database.mediaDao()
        val total = mediaDao.countLocalMediaPendingLanUpgrade().coerceAtLeast(0)
        val images = mediaDao.countLocalMediaPendingLanUpgradeByType(MediaType.IMAGE.name)
            .coerceIn(0, total)
        PendingLanCounts(
            total = total,
            images = images,
            videos = (total - images).coerceAtLeast(0),
        )
    }

    /**
     * Best-effort push of phone upgrade progress/telemetry (`start`, `sync_companion`,
     * `upgrading`, `completed`, `cancelled`, `failed`) to `/api/lan/v1/upgrade/status`.
     * Never sends personal filenames, paths, or OCR content.
     */
    suspend fun reportClientStatusBestEffort(
        serverBaseUrl: String,
        payload: JSONObject,
    ): Boolean = withContext(Dispatchers.IO) {
        reportClientStatusBlocking(normalizeBaseUrl(serverBaseUrl), payload)
    }

    private fun reportClientStatusBlocking(
        normalizedBaseUrl: String,
        payload: JSONObject,
    ): Boolean {
        val url = "$normalizedBaseUrl/api/lan/v1/upgrade/status"
        val body = payload.toString().toByteArray(StandardCharsets.UTF_8)
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnection(url, "POST").apply {
                connectTimeout = connectTimeoutMs.coerceAtMost(3_000)
                readTimeout = readTimeoutMs.coerceAtMost(3_000)
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(body.size)
            }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            runCatching {
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                stream?.use { it.readBytes() }
            }
            code in 200..299
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.d(TAG, "Best-effort client status sync skipped: ${t.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Best-effort push of the phone's ignore rules (regex list + built-in default dir names +
     * `.nomedia` preference) to the local PC companion over LAN/USB so PC scans default to the
     * exact same ignore policy as the phone. Never sends media files or crosses public networks.
     */
    suspend fun syncIgnoreRulesBestEffort(
        serverBaseUrl: String,
        ignorePatterns: List<String>,
        respectNomedia: Boolean = true,
        ignoreDirNames: Collection<String> = com.renyxin.localalbum.data.source.MediaSource.DefaultIgnoreDirs,
        deviceName: String? = android.os.Build.MODEL,
    ): Boolean = withContext(Dispatchers.IO) {
        val normalizedBase = normalizeBaseUrl(serverBaseUrl)
        val url = "$normalizedBase/api/lan/v1/ignore-rules"
        val body = JSONObject().apply {
            put("source", "phone")
            put("deviceName", (deviceName ?: "Android").trim().ifEmpty { "Android" })
            put("respectNomedia", respectNomedia)
            put("ignoreDirNames", JSONArray(ignoreDirNames.map { it.trim() }.filter { it.isNotEmpty() }.sorted()))
            put("ignorePatterns", JSONArray(ignorePatterns.map { it.trim() }.filter { it.isNotEmpty() }))
        }.toString().toByteArray(StandardCharsets.UTF_8)
        var conn: HttpURLConnection? = null
        try {
            conn = openConnection(url, "PUT").apply {
                connectTimeout = connectTimeoutMs.coerceAtMost(3_000)
                readTimeout = readTimeoutMs.coerceAtMost(3_000)
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(body.size)
            }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes() }
            code in 200..299
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.d(TAG, "Best-effort ignore-rule sync skipped: ${t.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun upgradePendingBatch(
        serverBaseUrl: String,
        maxItems: Int = DEFAULT_BATCH_SIZE,
        runVlm: Boolean = true,
        forceRefreshCompanions: Boolean = false,
        skipCompanionSpaces: Set<String> = emptySet(),
        shouldStop: () -> Boolean = { false },
        onCompanionProgress: ((spaceId: String, bytesRead: Long, totalBytes: Long) -> Unit)? = null,
        onCompanionAlreadyCached: ((spaceId: String) -> Unit)? = null,
        clientTotalHint: Int = 0,
        completedOffset: Int = 0,
        clientImagesTotalHint: Int = 0,
        clientVideosTotalHint: Int = 0,
        deviceName: String? = null,
        onItemProgress: (suspend (attempted: Int, total: Int, upgraded: Int, failed: Int, mediaType: MediaType) -> Unit)? = null,
    ): UpgradeSummary = withContext(Dispatchers.IO) {
        val limit = maxItems.coerceAtLeast(1)
        val normalizedBase = normalizeBaseUrl(serverBaseUrl)
        val capabilities = fetchCapabilities(normalizedBase)
        var lastCompanionError: String? = null
        val (installedSpaces, failedSpaces) = syncTextCompanions(
            serverBaseUrl = normalizedBase,
            capabilities = capabilities,
            forceRefresh = forceRefreshCompanions,
            skipSpaces = skipCompanionSpaces,
            shouldStop = shouldStop,
            onDownloadProgress = onCompanionProgress,
            onAlreadyCached = onCompanionAlreadyCached,
            onRegisterError = { _, msg -> lastCompanionError = msg },
        )

        val mediaDao = database.mediaDao()
        val checkpointDao = database.lanUpgradeCheckpointDao()

        val selected = ArrayList<Pair<MediaEntity, LanUpgradeCheckpointEntity?>>(limit)
        val seenPaths = HashSet<String>()

        val incompleteCheckpoints = checkpointDao.getIncomplete(limit)
        if (incompleteCheckpoints.isNotEmpty()) {
            val cpPaths = incompleteCheckpoints.map { it.filePath }
            val mediaByPath = cpPaths.chunked(SQL_CHUNK)
                .flatMap { mediaDao.getByFilePathsLight(it) }
                .associateBy { it.filePath }
            val staleCheckpointPaths = ArrayList<String>()
            for (cp in incompleteCheckpoints) {
                val item = mediaByPath[cp.filePath]
                if (item == null || item.libraryId != null || item.isTrashed || !item.isOnline || item.syncTier == SYNC_TIER_PC_HIGH) {
                    staleCheckpointPaths.add(cp.filePath)
                    continue
                }
                if (seenPaths.add(item.filePath)) {
                    selected.add(item to cp)
                }
            }
            if (staleCheckpointPaths.isNotEmpty()) {
                staleCheckpointPaths.chunked(SQL_CHUNK).forEach { chunk ->
                    checkpointDao.deleteByFilePaths(chunk)
                }
            }
        }

        var afterPath: String? = null
        while (selected.size < limit) {
            val remaining = limit - selected.size
            val page = mediaDao.getLocalMediaPendingLanUpgradeAfter(afterPath, remaining)
            if (page.isEmpty()) break
            for (item in page) {
                if (seenPaths.add(item.filePath)) {
                    selected.add(item to null)
                    if (selected.size >= limit) break
                }
            }
            afterPath = page.last().filePath
            if (page.size < remaining) break
        }

        if (selected.isEmpty()) {
            return@withContext UpgradeSummary(
                totalAttempted = 0,
                upgradedCount = 0,
                failedCount = 0,
                companionSpacesInstalled = installedSpaces,
                failedCompanionSpaces = failedSpaces,
                hasMorePending = false,
                lastError = lastCompanionError,
                lastCompanionError = lastCompanionError,
            )
        }

        var attempted = 0
        var upgraded = 0
        var failed = 0
        var skippedMissing = 0
        var lastError: String? = null

        val batchTotal = selected.size
        for ((item, initialCp) in selected) {
            if (shouldStop()) break
            attempted++
            onItemProgress?.invoke(attempted, batchTotal, upgraded, failed, item.mediaType)
            val cp = initialCp ?: checkpointDao.get(item.filePath)
            val file = File(item.filePath)
            if (!file.isFile || file.length() <= 0L) {
                skippedMissing++
                lastError = "Local media missing or empty: ${item.filePath}"
                checkpointDao.upsert(
                    LanUpgradeCheckpointEntity(
                        filePath = item.filePath,
                        sessionId = null,
                        mediaType = item.mediaType.name,
                        stageMask = 0,
                        status = STATUS_SKIPPED_MISSING,
                        updatedAtMs = clockMs(),
                    ),
                )
                continue
            }

            try {
                val ok = upgradeSingleItemInternal(
                    normalizedBaseUrl = normalizedBase,
                    media = item,
                    file = file,
                    existingCheckpoint = cp,
                    capabilities = capabilities,
                    runVlm = runVlm,
                    shouldStop = shouldStop,
                    clientTotalHint = clientTotalHint,
                    clientCompletedHint = completedOffset + upgraded + skippedMissing,
                    clientImagesTotalHint = clientImagesTotalHint,
                    clientVideosTotalHint = clientVideosTotalHint,
                    deviceName = deviceName,
                )
                if (ok) {
                    upgraded++
                } else {
                    failed++
                }
                onItemProgress?.invoke(attempted, batchTotal, upgraded, failed, item.mediaType)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (io: IOException) {
                if (shouldStop() || !currentCoroutineContext().isActive) {
                    throw CancellationException("LAN upgrade interrupted").apply { initCause(io) }
                }
                failed++
                lastError = io.message ?: io.javaClass.simpleName
                val currentCp = checkpointDao.get(item.filePath)
                if (currentCp?.status != STATUS_UPLOADED || currentCp.sessionId.isNullOrBlank()) {
                    checkpointDao.upsert(
                        LanUpgradeCheckpointEntity(
                            filePath = item.filePath,
                            sessionId = null,
                            mediaType = item.mediaType.name,
                            stageMask = 0,
                            status = STATUS_FAILED,
                            updatedAtMs = clockMs(),
                        ),
                    )
                }
                break
            }
        }

        val hasMorePending = mediaDao.getLocalMediaPendingLanUpgradeAfter(null, 1).isNotEmpty() ||
            checkpointDao.getIncomplete(1).any { cp ->
                val m = mediaDao.getByFilePathLight(cp.filePath)
                m != null && m.libraryId == null && !m.isTrashed && m.isOnline && m.syncTier != SYNC_TIER_PC_HIGH
            }

        UpgradeSummary(
            totalAttempted = attempted,
            upgradedCount = upgraded,
            failedCount = failed,
            companionSpacesInstalled = installedSpaces,
            failedCompanionSpaces = failedSpaces,
            hasMorePending = hasMorePending,
            lastError = lastError ?: lastCompanionError,
            skippedMissingCount = skippedMissing,
            lastCompanionError = lastCompanionError,
        )
    }

    private suspend fun upgradeSingleItemInternal(
        normalizedBaseUrl: String,
        media: MediaEntity,
        file: File,
        existingCheckpoint: LanUpgradeCheckpointEntity?,
        capabilities: CapabilitiesResponse,
        runVlm: Boolean,
        shouldStop: () -> Boolean = { false },
        clientTotalHint: Int = 0,
        clientCompletedHint: Int = 0,
        clientImagesTotalHint: Int = 0,
        clientVideosTotalHint: Int = 0,
        deviceName: String? = null,
    ): Boolean {
        val resolvedMediaKey = resolveOrComputeMediaKey(media, file)
        return when (media.mediaType) {
            MediaType.IMAGE -> {
                database.lanUpgradeCheckpointDao().upsert(
                    LanUpgradeCheckpointEntity(
                        filePath = media.filePath,
                        sessionId = null,
                        mediaType = MediaType.IMAGE.name,
                        stageMask = 0,
                        status = STATUS_UPLOADING,
                        updatedAtMs = clockMs(),
                    ),
                )
                val response = uploadImage(
                    normalizedBaseUrl = normalizedBaseUrl,
                    file = file,
                    mediaKey = resolvedMediaKey,
                    runVlm = runVlm,
                    shouldStop = shouldStop,
                    clientTotalHint = clientTotalHint,
                    clientCompletedHint = clientCompletedHint,
                    clientImagesTotalHint = clientImagesTotalHint,
                    clientVideosTotalHint = clientVideosTotalHint,
                    deviceName = deviceName,
                )
                commitImageUpgrade(
                    media = media,
                    resolvedMediaKey = resolvedMediaKey,
                    response = response,
                    capabilities = capabilities,
                )
                true
            }

            MediaType.VIDEO -> {
                val response = uploadAndProcessVideo(
                    normalizedBaseUrl = normalizedBaseUrl,
                    media = media,
                    file = file,
                    existingCheckpoint = existingCheckpoint,
                    mediaKey = resolvedMediaKey,
                    shouldStop = shouldStop,
                )
                commitVideoUpgrade(
                    media = media,
                    resolvedMediaKey = resolvedMediaKey,
                    response = response,
                    capabilities = capabilities,
                )
                true
            }
        }
    }

    private suspend fun uploadImage(
        normalizedBaseUrl: String,
        file: File,
        mediaKey: String,
        runVlm: Boolean,
        shouldStop: () -> Boolean = { false },
        clientTotalHint: Int = 0,
        clientCompletedHint: Int = 0,
        clientImagesTotalHint: Int = 0,
        clientVideosTotalHint: Int = 0,
        deviceName: String? = null,
    ): JSONObject {
        val boundary = "----LocalAlbumLan${UUID.randomUUID().toString().replace("-", "")}"
        val conn = openConnection("$normalizedBaseUrl/api/lan/v1/upgrade/image", "POST").apply {
            doOutput = true
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        return executeCancellable(conn, shouldStop) { activeConn ->
            activeConn.outputStream.use { rawOut ->
                writeFormField(rawOut, boundary, "mediaKey", mediaKey)
                writeFormField(rawOut, boundary, "runVlm", if (runVlm) "true" else "false")
                if (clientTotalHint > 0) {
                    writeFormField(rawOut, boundary, "clientTotal", clientTotalHint.toString())
                    writeFormField(rawOut, boundary, "clientCompleted", clientCompletedHint.toString())
                }
                if (clientImagesTotalHint > 0) {
                    writeFormField(rawOut, boundary, "clientImagesTotal", clientImagesTotalHint.toString())
                }
                if (clientVideosTotalHint > 0) {
                    writeFormField(rawOut, boundary, "clientVideosTotal", clientVideosTotalHint.toString())
                }
                if (!deviceName.isNullOrBlank()) {
                    writeFormField(rawOut, boundary, "deviceName", deviceName.trim())
                }
                writeFileField(rawOut, boundary, "file", file, shouldStop)
                rawOut.write("--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
                rawOut.flush()
            }
            JSONObject(readResponseOrThrow(activeConn))
        }
    }

    private suspend fun uploadAndProcessVideo(
        normalizedBaseUrl: String,
        media: MediaEntity,
        file: File,
        existingCheckpoint: LanUpgradeCheckpointEntity?,
        mediaKey: String,
        shouldStop: () -> Boolean = { false },
    ): JSONObject {
        val checkpointDao = database.lanUpgradeCheckpointDao()
        if (existingCheckpoint?.status == STATUS_UPLOADED && !existingCheckpoint.sessionId.isNullOrBlank()) {
            try {
                return processVideoSession(
                    normalizedBaseUrl = normalizedBaseUrl,
                    sessionId = existingCheckpoint.sessionId,
                    mediaKey = mediaKey,
                    shouldStop = shouldStop,
                )
            } catch (e: HttpStatusException) {
                if (e.statusCode != 404) throw e
                // Expired 120s TTL upload session -> clear sessionId and re-upload from offset 0
                checkpointDao.upsert(
                    LanUpgradeCheckpointEntity(
                        filePath = media.filePath,
                        sessionId = null,
                        mediaType = MediaType.VIDEO.name,
                        stageMask = 0,
                        status = STATUS_UPLOADING,
                        updatedAtMs = clockMs(),
                    ),
                )
            }
        }

        // Upload chunks from offset 0, retrying once from offset 0 if session expires (404) mid-flow
        var attempt = 0
        while (true) {
            attempt++
            try {
                val sid = uploadVideoInChunks(
                    normalizedBaseUrl = normalizedBaseUrl,
                    media = media,
                    file = file,
                    shouldStop = shouldStop,
                )
                return processVideoSession(
                    normalizedBaseUrl = normalizedBaseUrl,
                    sessionId = sid,
                    mediaKey = mediaKey,
                    shouldStop = shouldStop,
                )
            } catch (e: HttpStatusException) {
                if (e.statusCode == 404 && attempt == 1) {
                    checkpointDao.upsert(
                        LanUpgradeCheckpointEntity(
                            filePath = media.filePath,
                            sessionId = null,
                            mediaType = MediaType.VIDEO.name,
                            stageMask = 0,
                            status = STATUS_UPLOADING,
                            updatedAtMs = clockMs(),
                        ),
                    )
                    continue
                }
                throw e
            }
        }
    }

    private suspend fun uploadVideoInChunks(
        normalizedBaseUrl: String,
        media: MediaEntity,
        file: File,
        shouldStop: () -> Boolean = { false },
    ): String {
        val checkpointDao = database.lanUpgradeCheckpointDao()
        val fileLength = file.length()
        val effectiveChunkSize = chunkSizeBytes.coerceAtLeast(1)
        val buffer = ByteArray(effectiveChunkSize)
        var sessionId: String? = null
        var chunkIndex = 0
        var offset = 0L

        FileInputStream(file).use { fis ->
            while (true) {
                currentCoroutineContext().ensureActive()
                if (shouldStop()) throw CancellationException("LAN video upload paused")
                val bytesRead = readFullyUpTo(fis, buffer)
                if (bytesRead <= 0) break
                val isLast = (offset + bytesRead >= fileLength)

                val query = buildString {
                    append("filename=").append(urlEncode(file.name))
                    append("&chunkIndex=").append(chunkIndex)
                    append("&offset=").append(offset)
                    append("&isLast=").append(if (isLast) "true" else "false")
                    if (!sessionId.isNullOrBlank()) {
                        append("&sessionId=").append(urlEncode(sessionId!!))
                    }
                }
                val conn = openConnection("$normalizedBaseUrl/api/lan/v1/upgrade/video/upload?$query", "POST").apply {
                    doOutput = true
                    setFixedLengthStreamingMode(bytesRead)
                    setRequestProperty("Content-Type", "application/octet-stream")
                }
                val respJson = executeCancellable(conn, shouldStop) { activeConn ->
                    activeConn.outputStream.use { out ->
                        out.write(buffer, 0, bytesRead)
                        out.flush()
                    }
                    JSONObject(readResponseOrThrow(activeConn))
                }

                val returnedSid = respJson.optString("sessionId", "").trim()
                if (returnedSid.isNotEmpty()) {
                    sessionId = returnedSid
                }
                checkpointDao.upsert(
                    LanUpgradeCheckpointEntity(
                        filePath = media.filePath,
                        sessionId = sessionId,
                        mediaType = MediaType.VIDEO.name,
                        stageMask = 0,
                        status = if (isLast) STATUS_UPLOADED else STATUS_UPLOADING,
                        updatedAtMs = clockMs(),
                    ),
                )
                offset += bytesRead
                chunkIndex++
                if (isLast) break
            }
        }
        return sessionId?.takeIf { it.isNotBlank() }
            ?: throw IOException("Server did not return sessionId for video upload: ${media.filePath}")
    }

    private suspend fun processVideoSession(
        normalizedBaseUrl: String,
        sessionId: String,
        mediaKey: String,
        shouldStop: () -> Boolean = { false },
    ): JSONObject {
        val payload = JSONObject().apply {
            put("sessionId", sessionId)
            put("mediaKey", mediaKey)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val conn = openConnection("$normalizedBaseUrl/api/lan/v1/upgrade/video/process", "POST").apply {
            doOutput = true
            setFixedLengthStreamingMode(payload.size)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        return executeCancellable(conn, shouldStop) { activeConn ->
            activeConn.outputStream.use { out ->
                out.write(payload)
                out.flush()
            }
            JSONObject(readResponseOrThrow(activeConn))
        }
    }

    private suspend fun commitImageUpgrade(
        media: MediaEntity,
        resolvedMediaKey: String,
        response: JSONObject,
        capabilities: CapabilitiesResponse,
    ) {
        val now = clockMs()
        val embeddings = parseImageEmbeddings(media.filePath, resolvedMediaKey, response, now)
        val faces = parseFaces(media.filePath, resolvedMediaKey, response.optJSONArray("faces"), now)
        val ocrText = response.optNullableString("ocrText")
        val vlmSummary = response.optNullableString("vlmSummary")
        val sceneType = response.optNullableString("sceneType")
        val mediaDomain = response.optNullableString("mediaDomain")
        val aiLabelsCsv = parseAiLabelsCsv(response.opt("aiLabels"))
        val qualityScore = if (response.has("qualityScore") && !response.isNull("qualityScore")) {
            response.optDouble("qualityScore", Double.NaN).toFloat().takeIf { it.isFinite() }
        } else {
            null
        }

        database.withTransaction {
            val existingMedia = database.mediaDao().getByFilePathLight(media.filePath) ?: media
            replaceAndClusterFacesWithIouInheritance(
                filePath = media.filePath,
                newFaces = faces,
                capabilities = capabilities,
                now = now,
            )

            if (embeddings.isNotEmpty()) {
                database.embeddingDao().insertEmbeddings(embeddings)
            }

            val refreshedFaceClusterId = if (faces.isEmpty()) {
                null
            } else {
                database.mediaDao().getByFilePathLight(media.filePath)?.faceClusterId
            }

            val updatedEntity = existingMedia.copy(
                ocrText = ocrText ?: existingMedia.ocrText,
                aiLabels = aiLabelsCsv ?: existingMedia.aiLabels,
                sceneType = sceneType ?: existingMedia.sceneType,
                mediaDomain = mediaDomain ?: existingMedia.mediaDomain,
                qualityScore = qualityScore ?: existingMedia.qualityScore,
                syncTier = SYNC_TIER_PC_HIGH,
                mediaKey = resolvedMediaKey,
                faceClusterId = refreshedFaceClusterId,
            )
            database.mediaDao().insertAll(listOf(updatedEntity))
            syncFtsWithOptionalExtraText(
                entity = updatedEntity,
                extraText = vlmSummary,
            )

            database.lanUpgradeCheckpointDao().upsert(
                LanUpgradeCheckpointEntity(
                    filePath = media.filePath,
                    sessionId = null,
                    mediaType = MediaType.IMAGE.name,
                    stageMask = 0,
                    status = STATUS_COMPLETED,
                    updatedAtMs = now,
                ),
            )
        }
        CompactQuantizedVectorIndex.invalidate()
    }

    private suspend fun commitVideoUpgrade(
        media: MediaEntity,
        resolvedMediaKey: String,
        response: JSONObject,
        capabilities: CapabilitiesResponse,
    ) {
        val now = clockMs()
        val faces = parseFaces(media.filePath, resolvedMediaKey, response.optJSONArray("faces"), now)
        val segmentsBySpace = parseVideoSegments(media.filePath, response.optJSONArray("segmentEmbeddings"))
        val featureEntries = parseFeatureStoreEntries(media.filePath, response, now)
        val ocrText = response.optNullableString("ocrText")
        val vlmSummary = response.optNullableString("vlmSummary")
        val asrText = response.optNullableString("asrText")
        val sceneType = response.optNullableString("sceneType")
        val mediaDomain = response.optNullableString("mediaDomain")
        val aiLabelsCsv = parseAiLabelsCsv(response.opt("aiLabels"))
        val qualityScore = if (response.has("qualityScore") && !response.isNull("qualityScore")) {
            response.optDouble("qualityScore", Double.NaN).toFloat().takeIf { it.isFinite() }
        } else {
            null
        }

        database.withTransaction {
            val existingMedia = database.mediaDao().getByFilePathLight(media.filePath) ?: media
            replaceAndClusterFacesWithIouInheritance(
                filePath = media.filePath,
                newFaces = faces,
                capabilities = capabilities,
                now = now,
            )

            for ((spaceId, segs) in segmentsBySpace) {
                database.videoSegmentEmbeddingDao().deleteByFilePathInSpace(media.filePath, spaceId)
                if (segs.isNotEmpty()) {
                    database.videoSegmentEmbeddingDao().insertAll(segs)
                }
            }

            if (featureEntries.isNotEmpty()) {
                database.featureStoreDao().insertAll(featureEntries)
            }

            val refreshedFaceClusterId = if (faces.isEmpty()) {
                null
            } else {
                database.mediaDao().getByFilePathLight(media.filePath)?.faceClusterId
            }

            val updatedEntity = existingMedia.copy(
                ocrText = ocrText ?: existingMedia.ocrText,
                aiLabels = aiLabelsCsv ?: existingMedia.aiLabels,
                sceneType = sceneType ?: existingMedia.sceneType,
                mediaDomain = mediaDomain ?: existingMedia.mediaDomain,
                qualityScore = qualityScore ?: existingMedia.qualityScore,
                syncTier = SYNC_TIER_PC_HIGH,
                mediaKey = resolvedMediaKey,
                faceClusterId = refreshedFaceClusterId,
            )
            database.mediaDao().insertAll(listOf(updatedEntity))
            val extraFts = listOfNotNull(vlmSummary, asrText)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .ifEmpty { null }
            syncFtsWithOptionalExtraText(
                entity = updatedEntity,
                extraText = extraFts,
            )

            database.lanUpgradeCheckpointDao().upsert(
                LanUpgradeCheckpointEntity(
                    filePath = media.filePath,
                    sessionId = null,
                    mediaType = MediaType.VIDEO.name,
                    stageMask = 0,
                    status = STATUS_COMPLETED,
                    updatedAtMs = now,
                ),
            )
        }
        CompactQuantizedVectorIndex.invalidate()
    }

    private suspend fun replaceAndClusterFacesWithIouInheritance(
        filePath: String,
        newFaces: List<FaceEntity>,
        capabilities: CapabilitiesResponse,
        now: Long,
    ) {
        val faceDao = database.faceDao()
        val faceClusterDao = database.faceClusterDao()
        val faceClusterTagDao = database.faceClusterTagDao()
        val mediaDao = database.mediaDao()

        val oldFaceRows = faceDao.getByFilePath(filePath)
        val oldSnapshots = ArrayList<OldFaceSnapshot>(oldFaceRows.size)
        for (oldFace in oldFaceRows) {
            val oldCid = oldFace.clusterId?.takeIf { it.isNotBlank() } ?: continue
            val oldUuid = oldFace.clusterUuid?.takeIf { it.isNotBlank() }
                ?: faceClusterDao.latestClusterUuid(oldCid)?.takeIf { it.isNotBlank() }
                ?: FaceClusterDao.defaultClusterUuid(oldCid)
            val oldName = faceClusterDao.latestPersonName(oldCid)?.takeIf { it.isNotBlank() }
                ?: oldFace.personName?.takeIf { it.isNotBlank() }
            val oldStatus = faceClusterDao.latestStatus(oldCid)?.takeIf { it.isNotBlank() }
                ?: FaceClusterMetaEntity.STATUS_ACTIVE
            val oldTags = faceClusterTagDao.getActiveForCluster(oldUuid)
            oldSnapshots.add(
                OldFaceSnapshot(
                    face = oldFace,
                    clusterId = oldCid,
                    clusterUuid = oldUuid,
                    personName = oldName,
                    status = oldStatus,
                    tags = oldTags,
                ),
            )
        }

        faceDao.deleteByFilePath(filePath)
        if (newFaces.isEmpty()) {
            return
        }

        faceDao.insertFaces(newFaces)

        val faceSlot = capabilities.slots["face"]
        val faceProviderScope = faceSlot?.providerId?.takeIf { it.isNotBlank() } ?: DEFAULT_FACE_PROVIDER_SCOPE
        val faceModelScope = faceSlot?.modelId?.takeIf { it.isNotBlank() } ?: DEFAULT_FACE_MODEL_SCOPE

        IncrementalFaceClusterAssigner(
            mediaDao = mediaDao,
            faceDao = faceDao,
            faceClusterDao = faceClusterDao,
            providerScope = faceProviderScope,
            modelScope = faceModelScope,
            faceClusterer = faceClusterer,
            database = null,
        ).assign(listOf(filePath))

        val assignedNewFaces = faceDao.getByFilePath(filePath)
        val newClusterIds = assignedNewFaces.mapNotNull { it.clusterId?.takeIf(String::isNotBlank) }.distinct()
        val uuidByNewCid = LinkedHashMap<String, String>(newClusterIds.size)
        for (newCid in newClusterIds) {
            uuidByNewCid[newCid] = faceClusterDao.ensureClusterUuid(newCid, now)
        }

        val annotatedOldSnapshots = oldSnapshots.filter { it.isAnnotated() }
        if (annotatedOldSnapshots.isEmpty()) return

        // Majority vote matching pc_scanner/iou_inheritance.py
        val votes = LinkedHashMap<String, MutableMap<String, VoteStats>>()
        for (newFace in assignedNewFaces) {
            val newCid = newFace.clusterId?.takeIf { it.isNotBlank() } ?: continue
            var bestIou = -1.0
            var bestOld: OldFaceSnapshot? = null
            for (oldSnap in annotatedOldSnapshots) {
                val iou = computeIou(oldSnap.face, newFace)
                if (iou < IOU_INHERITANCE_THRESHOLD) continue
                if (bestOld == null || iou > bestIou || (iou == bestIou && oldSnap.clusterId < bestOld.clusterId)) {
                    bestIou = iou
                    bestOld = oldSnap
                }
            }
            val matched = bestOld ?: continue
            val perNew = votes.getOrPut(newCid) { LinkedHashMap() }
            val prev = perNew[matched.clusterId]
            perNew[matched.clusterId] = if (prev == null) {
                VoteStats(1, bestIou)
            } else {
                VoteStats(prev.count + 1, prev.iouSum + bestIou)
            }
        }

        val bestSnapshotByOldCid = annotatedOldSnapshots.associateBy { it.clusterId }
        for ((newCid, oldVotes) in votes) {
            val winningOldCid = oldVotes.entries.minWithOrNull(
                compareBy<Map.Entry<String, VoteStats>>(
                    { -it.value.count },
                    { -round9(it.value.iouSum) },
                    { it.key },
                ),
            )?.key ?: continue

            val winSnap = bestSnapshotByOldCid[winningOldCid] ?: continue
            val newUuid = uuidByNewCid[newCid] ?: faceClusterDao.ensureClusterUuid(newCid, now)

            val winName = winSnap.personName?.takeIf { it.isNotBlank() }
            if (winName != null && faceClusterDao.latestPersonName(newCid).isNullOrBlank()) {
                faceClusterDao.setPersonName(newCid, winName, now)
                faceDao.setPersonName(newCid, winName)
            }
            if (winSnap.status == FaceClusterMetaEntity.STATUS_HIDDEN) {
                faceClusterDao.setClusterStatus(newCid, FaceClusterMetaEntity.STATUS_HIDDEN, now)
            }
            if (winSnap.tags.isNotEmpty()) {
                val inheritedTags = winSnap.tags.map { tag ->
                    FaceClusterTagEntity(
                        clusterUuid = newUuid,
                        normalizedTag = tag.normalizedTag,
                        tagName = tag.tagName,
                        createdAtMs = now,
                        updatedAtMs = now,
                        isDeleted = false,
                    )
                }
                faceClusterTagDao.upsertAll(inheritedTags)
            }
        }
    }

    private suspend fun syncFtsWithOptionalExtraText(
        entity: MediaEntity,
        extraText: String?,
    ) {
        val mediaDao = database.mediaDao()
        mediaDao.syncFtsRowsFromMainTable(listOf(entity.filePath))
        val trimmedExtra = extraText?.trim()?.takeIf { it.isNotEmpty() } ?: return

        val paths = listOf(entity.filePath)
        val personNames = mediaDao.getPersonNamesByFilePaths(paths).map { it.personName }
        val faceTagNames = mediaDao.getFaceClusterTagNamesByFilePaths(paths).map { it.tagName }
        val userTags = mediaDao.getUserTagNamesByFilePaths(paths)
            .map { it.tagName }
            .distinct()
            .joinToString(" ")
            .ifEmpty { null }
        val mergedPersonNames = (personNames + faceTagNames)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
            .ifEmpty { null }

        val baseFts = indexedMediaFtsOf(
            entity = entity,
            personNames = mergedPersonNames,
            userTagNames = userTags,
        )
        val extraIndexable = FtsTextCodec.indexable(trimmedExtra)
        val combinedOcr = listOfNotNull(baseFts.ocrText, extraIndexable)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { null }

        mediaDao.deleteFtsEntries(paths)
        mediaDao.insertFtsAll(listOf(baseFts.copy(ocrText = combinedOcr)))
    }

    private fun parseImageEmbeddings(
        filePath: String,
        mediaKey: String,
        response: JSONObject,
        now: Long,
    ): List<MediaEmbedding> {
        val arr = response.optJSONArray("embeddings") ?: return emptyList()
        val out = ArrayList<MediaEmbedding>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val blob = decodeEmbeddingBlob(row) ?: continue
            val providerId = row.optNullableString("providerId") ?: "pc_scanner"
            val modelId = row.optNullableString("modelId") ?: "pc_semantic"
            val modelVersion = row.optInt("modelVersion", 1).coerceAtLeast(1)
            val dim = row.optInt("dimension", 0).let { d -> if (d > 0) d else inferDimFromBlob(blob) }
            if (dim <= 0) continue
            val codecId = row.optNullableString("codecId") ?: EmbeddingCodec.CODEC_ID
            val formatVersion = row.optInt("formatVersion", EmbeddingCodec.FORMAT_VERSION).coerceAtLeast(1)
            val spaceId = row.optNullableString("spaceId") ?: SemanticVectorSpace(
                providerId = providerId,
                modelId = modelId,
                modelVersion = modelVersion,
                dimension = dim,
                codecId = codecId,
                formatVersion = formatVersion,
            ).spaceId

            out.add(
                MediaEmbedding(
                    filePath = filePath,
                    embedding = "",
                    modelVersion = modelVersion,
                    generatedAtMs = now,
                    source = "pc_lan",
                    embeddingBlob = blob,
                    providerId = providerId,
                    modelId = modelId,
                    dimension = dim,
                    spaceId = spaceId,
                    generation = 0L,
                    codecId = codecId,
                    formatVersion = formatVersion,
                    mediaKey = mediaKey,
                    syncTier = SYNC_TIER_PC_HIGH,
                ),
            )
        }
        return out
    }

    private fun parseVideoSegments(
        filePath: String,
        arr: JSONArray?,
    ): Map<String, List<VideoSegmentEmbeddingEntity>> {
        if (arr == null || arr.length() == 0) return emptyMap()
        val grouped = LinkedHashMap<String, MutableList<VideoSegmentEmbeddingEntity>>()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val spaceId = row.optNullableString("spaceId") ?: continue
            val blob = decodeEmbeddingBlob(row) ?: continue
            val segIndex = row.optInt("segmentIndex", i)
            val dim = row.optInt("dimension", 0).let { d -> if (d > 0) d else inferDimFromBlob(blob) }
            if (dim <= 0) continue
            val codecId = row.optNullableString("codecId") ?: EmbeddingCodec.CODEC_ID
            val entity = VideoSegmentEmbeddingEntity(
                filePath = filePath,
                spaceId = spaceId,
                segmentIndex = segIndex,
                startMs = row.optLong("startMs", 0L),
                endMs = row.optLong("endMs", 0L),
                embeddingBlob = blob,
                dimension = dim,
                codecId = codecId,
                formatVersion = row.optInt("formatVersion", EmbeddingCodec.FORMAT_VERSION).coerceAtLeast(1),
                modelVersion = row.optInt("modelVersion", 1).coerceAtLeast(1),
                syncTier = SYNC_TIER_PC_HIGH,
            )
            grouped.getOrPut(spaceId) { mutableListOf() }.add(entity)
        }
        return grouped
    }

    private fun parseFeatureStoreEntries(
        filePath: String,
        response: JSONObject,
        now: Long,
    ): List<FeatureStoreEntity> {
        val out = ArrayList<FeatureStoreEntity>()
        val fsArr = response.optJSONArray("featureStore")
        if (fsArr != null) {
            for (i in 0 until fsArr.length()) {
                val row = fsArr.optJSONObject(i) ?: continue
                val pluginId = row.optNullableString("pluginId") ?: continue
                val featureType = row.optNullableString("featureType") ?: "timeline_markers"
                val dataJson = row.optString("dataJson", "[]")
                val schemaJson = row.optString("schemaJson", "{}")
                out.add(
                    FeatureStoreEntity(
                        filePath = filePath,
                        pluginId = pluginId,
                        featureType = featureType,
                        dataJson = dataJson,
                        schemaJson = schemaJson,
                        modelVersion = row.optInt("modelVersion", 1).coerceAtLeast(1),
                        generatedAtMs = now,
                    ),
                )
            }
        }
        if (out.none { it.pluginId == PLUGIN_ID_TIMELINE_MARKERS }) {
            val markersArr = response.optJSONArray("timelineMarkers")
            if (markersArr != null && markersArr.length() > 0) {
                out.add(
                    FeatureStoreEntity(
                        filePath = filePath,
                        pluginId = PLUGIN_ID_TIMELINE_MARKERS,
                        featureType = "timeline_markers",
                        dataJson = markersArr.toString(),
                        schemaJson = """{"type":"timeline_markers","version":1}""",
                        modelVersion = 1,
                        generatedAtMs = now,
                    ),
                )
            }
        }
        return out
    }

    private fun parseFaces(
        filePath: String,
        mediaKey: String,
        arr: JSONArray?,
        now: Long,
    ): List<FaceEntity> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<FaceEntity>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val boxLeft = row.optDouble("boxLeft", 0.0).toFloat()
            val boxTop = row.optDouble("boxTop", 0.0).toFloat()
            val boxRight = row.optDouble("boxRight", 0.0).toFloat()
            val boxBottom = row.optDouble("boxBottom", 0.0).toFloat()
            val embArr = row.optJSONArray("embedding")
            val embCsv = if (embArr != null) {
                buildString {
                    for (j in 0 until embArr.length()) {
                        if (j > 0) append(',')
                        append(embArr.optDouble(j, 0.0).toFloat())
                    }
                }
            } else {
                row.optString("embedding", "")
            }
            if (embCsv.isBlank()) continue
            // CRITICAL: Preserve server faceKey verbatim; only fallback to MediaLocator when absent.
            val serverFaceKey = row.optNullableString("faceKey")
            val resolvedFaceKey = serverFaceKey ?: if (isValidHex64(mediaKey)) {
                MediaLocator.computeFaceKey(mediaKey, boxLeft, boxTop, boxRight, boxBottom)
            } else {
                null
            }
            out.add(
                FaceEntity(
                    filePath = filePath,
                    clusterId = null,
                    personName = null,
                    embedding = embCsv,
                    boxLeft = boxLeft,
                    boxTop = boxTop,
                    boxRight = boxRight,
                    boxBottom = boxBottom,
                    thumbnailPath = null,
                    detectedAtMs = now,
                    faceKey = resolvedFaceKey,
                    clusterUuid = null,
                ),
            )
        }
        return out
    }

    private fun decodeEmbeddingBlob(row: JSONObject): ByteArray? {
        val b64 = row.optNullableString("embeddingB64")
        if (b64 != null) {
            return Base64.getDecoder().decode(b64)
        }
        val vec = row.optJSONArray("vector")
        if (vec != null && vec.length() > 0) {
            val floats = FloatArray(vec.length()) { i -> vec.getDouble(i).toFloat() }
            return EmbeddingCodec.encode(floats)
        }
        return null
    }

    private fun inferDimFromBlob(blob: ByteArray): Int =
        if (EmbeddingCodec.isQuantized(blob)) {
            (blob.size - 12).coerceAtLeast(0)
        } else {
            blob.size / Float.SIZE_BYTES
        }

    private fun parseAiLabelsCsv(raw: Any?): String? = when (raw) {
        is JSONArray -> {
            val labels = ArrayList<String>(raw.length())
            for (i in 0 until raw.length()) {
                if (raw.isNull(i)) continue
                val item = raw.optString(i, "").trim()
                if (item.isNotEmpty()) labels.add(item)
            }
            labels.takeIf { it.isNotEmpty() }?.joinToString(",")
        }
        is String -> raw.trim().ifEmpty { null }
        else -> null
    }

    private fun resolveOrComputeMediaKey(media: MediaEntity, file: File): String {
        val existing = media.mediaKey?.trim()?.lowercase(Locale.ROOT)
        if (existing != null && isValidHex64(existing)) {
            return existing
        }
        val fpHead = media.fingerprintHead?.takeIf { it.isNotBlank() }
            ?: HeadFingerprint.compute(file)
        val relPath = media.relativePath?.takeIf { it.isNotBlank() }
            ?: file.canonicalPath.replace('\\', '/').trimStart('/').ifBlank { file.name }
        return MediaLocator.computeMediaKey(
            libraryId = "local",
            relativePath = relPath,
            fileSize = file.length(),
            fingerprintHead = fpHead,
        )
    }

    private fun resolveSpacePackageUrl(baseUrl: String, space: RemoteSpaceDescriptor): String {
        val rawUrl = space.textPackageUrl?.trim()?.takeIf { it.isNotEmpty() }
        return if (rawUrl != null && rawUrl.startsWith("/api/lan/v1/")) {
            "$baseUrl$rawUrl"
        } else {
            "$baseUrl/api/lan/v1/models/${urlEncode(space.spaceId)}/text_package.zip"
        }
    }

    private fun openConnection(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            useCaches = false
        }

    private suspend fun httpGetString(url: String): String {
        val conn = openConnection(url, "GET")
        return executeCancellable(conn, shouldStop = { false }) { activeConn ->
            readResponseOrThrow(activeConn)
        }
    }

    private suspend fun downloadToFile(
        url: String,
        targetFile: File,
        shouldStop: () -> Boolean = { false },
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ) {
        val conn = openConnection(url, "GET")
        executeCancellable(conn, shouldStop) { activeConn ->
            val code = activeConn.responseCode
            if (code !in 200..299) {
                val err = runCatching { activeConn.errorStream?.readBytes()?.toString(StandardCharsets.UTF_8) }.getOrNull()
                throw HttpStatusException(code, err ?: activeConn.responseMessage ?: "HTTP $code")
            }
            val totalBytes = activeConn.contentLengthLong.coerceAtLeast(0L)
            onProgress?.invoke(0L, totalBytes)
            activeConn.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var readSoFar = 0L
                    var lastEmitBytes = 0L
                    var lastEmitMs = clockMs()
                    while (true) {
                        if (shouldStop()) {
                            throw CancellationException("LAN companion download paused")
                        }
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n > 0) {
                            output.write(buffer, 0, n)
                            readSoFar += n
                            if (onProgress != null) {
                                val now = clockMs()
                                if (readSoFar - lastEmitBytes >= 1024L * 1024L || now - lastEmitMs >= 350L) {
                                    onProgress.invoke(readSoFar, totalBytes)
                                    lastEmitBytes = readSoFar
                                    lastEmitMs = now
                                }
                            }
                        }
                    }
                    output.flush()
                    onProgress?.invoke(readSoFar, if (totalBytes > 0L) totalBytes else readSoFar)
                }
            }
        }
    }

    private fun readResponseOrThrow(conn: HttpURLConnection): String {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        val body = stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty()
        if (code !in 200..299) {
            throw HttpStatusException(code, body.ifBlank { conn.responseMessage ?: "HTTP $code" })
        }
        return body
    }

    private fun writeFormField(out: OutputStream, boundary: String, name: String, value: String) {
        val header = "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.UTF_8))
        out.write(value.toByteArray(StandardCharsets.UTF_8))
        out.write("\r\n".toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeFileField(
        out: OutputStream,
        boundary: String,
        name: String,
        file: File,
        shouldStop: () -> Boolean = { false },
    ) {
        val safeName = file.name.replace("\"", "_")
        val header = "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"$name\"; filename=\"$safeName\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n"
        out.write(header.toByteArray(StandardCharsets.UTF_8))
        BufferedInputStream(FileInputStream(file)).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                if (shouldStop()) throw CancellationException("LAN image upload paused")
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) out.write(buf, 0, n)
            }
        }
        out.write("\r\n".toByteArray(StandardCharsets.UTF_8))
    }

    private fun readFullyUpTo(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        return total
    }

    companion object {
        private const val TAG = "LanMediaUpgradeClient"
        const val DEFAULT_CHUNK_SIZE_BYTES = 1024 * 1024
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_READ_TIMEOUT_MS = 60_000
        const val DEFAULT_BATCH_SIZE = 20
        const val SYNC_TIER_PC_HIGH = "PC_HIGH"
        const val STATUS_UPLOADING = "UPLOADING"
        const val STATUS_UPLOADED = "UPLOADED"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_SKIPPED_MISSING = "SKIPPED_MISSING"
        const val IOU_INHERITANCE_THRESHOLD = 0.5
        private const val SQL_CHUNK = 500
        private const val PLUGIN_ID_TIMELINE_MARKERS = "video:timeline_markers"
        private const val DEFAULT_FACE_PROVIDER_SCOPE = "pc_scanner"
        private const val DEFAULT_FACE_MODEL_SCOPE = "pc_face"

        internal fun normalizeBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            require(trimmed.isNotEmpty()) { "LAN server URL must not be blank" }
            val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "http://$trimmed"
            }
            val parsed = runCatching { URL(withScheme) }.getOrElse {
                throw IllegalArgumentException("无效的局域网服务地址：$raw", it)
            }
            val host = parsed.host?.trim().orEmpty()
            require(host.isNotEmpty()) { "无效的局域网服务地址（缺少主机名）：$raw" }
            require(isPrivateOrLanHost(host)) {
                "为保护媒体隐私，局域网升级仅支持本机或私有局域网地址（已拒绝：$host）"
            }
            return withScheme
        }

        internal fun isPrivateOrLanHost(rawHost: String): Boolean {
            val host = rawHost.trim().trimStart('[').trimEnd(']').substringBefore('%').lowercase(Locale.ROOT)
            if (host.isEmpty()) return false
            if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan")) return true
            if (':' in host) {
                // IPv6 literal: loopback (::1), link-local (fe80::/10), unique local (fc00::/7)
                if (host == "::1" || host == "0:0:0:0:0:0:0:1") return true
                val firstHextet = host.substringBefore(':').toIntOrNull(16) ?: return false
                return (firstHextet and 0xFE00) == 0xFC00 || (firstHextet and 0xFFC0) == 0xFE80
            }
            val parts = host.split('.')
            if (parts.size == 1) return true // single-label LAN hostname
            if (parts.size == 4 && parts.all { it.all(Char::isDigit) && it.length in 1..3 }) {
                val octets = parts.map { it.toIntOrNull() ?: return false }
                if (octets.any { it !in 0..255 }) return false
                val (a, b) = octets[0] to octets[1]
                return a == 127 ||
                    a == 10 ||
                    (a == 172 && b in 16..31) ||
                    (a == 192 && b == 168) ||
                    (a == 169 && b == 254) ||
                    (a == 100 && b in 64..127)
            }
            return false
        }

        internal fun computeIou(a: FaceEntity, b: FaceEntity): Double {
            val aLeft = a.boxLeft.toDouble()
            val aTop = a.boxTop.toDouble()
            val aRight = a.boxRight.toDouble()
            val aBottom = a.boxBottom.toDouble()
            val bLeft = b.boxLeft.toDouble()
            val bTop = b.boxTop.toDouble()
            val bRight = b.boxRight.toDouble()
            val bBottom = b.boxBottom.toDouble()
            val w1 = aRight - aLeft
            val h1 = aBottom - aTop
            val w2 = bRight - bLeft
            val h2 = bBottom - bTop
            if (w1 <= 0.0 || h1 <= 0.0 || w2 <= 0.0 || h2 <= 0.0) return 0.0
            val interW = minOf(aRight, bRight) - maxOf(aLeft, bLeft)
            val interH = minOf(aBottom, bBottom) - maxOf(aTop, bTop)
            if (interW <= 0.0 || interH <= 0.0) return 0.0
            val inter = interW * interH
            val union = (w1 * h1) + (w2 * h2) - inter
            if (union <= 0.0) return 0.0
            return (inter / union).coerceIn(0.0, 1.0)
        }

        private fun round9(value: Double): Double =
            BigDecimal.valueOf(value).setScale(9, RoundingMode.HALF_UP).toDouble()

        private fun isSafeSpaceId(spaceId: String): Boolean =
            spaceId.isNotBlank() && "/" !in spaceId && "\\" !in spaceId && ".." !in spaceId

        private fun isValidHex64(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name())

        private fun JSONObject.optNullableString(key: String): String? {
            if (!has(key) || isNull(key)) return null
            val v = optString(key, "").trim()
            return v.ifEmpty { null }
        }
    }
}
