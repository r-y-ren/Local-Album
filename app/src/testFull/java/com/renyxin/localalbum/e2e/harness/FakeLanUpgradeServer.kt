package com.renyxin.localalbum.e2e.harness

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Embedded pure-JVM `com.sun.net.httpserver.HttpServer` implementing `/api/lan/v1/...`
 * matching `pc_scanner/src/localalbum_scanner/lan_server.py` schemas verbatim.
 *
 * Reusable across `LanMediaUpgradeClientTest` (Task 22) and
 * `FullPortableAiAndLanUpgradeE2eTest` (Task 23).
 */
class FakeLanUpgradeServer(
    val deviceName: String = "FakePcCompanion",
    var activeSpaceId: String = DEFAULT_SPACE_ID,
    var semanticProviderId: String = "pc:siglip2",
    var semanticModelId: String = "siglip2-base",
    var semanticModelVersion: Int = 1,
    var semanticDimension: Int = 4,
    var semanticCodecId: String = "float32-le",
    var semanticFormatVersion: Int = 1,
    var faceProviderId: String = "pc:insightface",
    var faceModelId: String = "buffalo_l",
    var faceModelVersion: Int = 1,
    var vlmAvailable: Boolean = true,
    var asrAvailable: Boolean = true,
) : Closeable {

    data class UploadedFile(
        val filename: String?,
        val contentType: String?,
        val bytes: ByteArray,
    )

    data class ImageUpgradeRequest(
        val filename: String?,
        val imageBytes: ByteArray,
        val mediaKey: String?,
        val runVlm: Boolean,
        val stages: List<String>?,
    )

    data class VideoProcessRequest(
        val sessionId: String,
        val mediaKey: String?,
        val assembledVideoBytes: ByteArray,
        val filename: String?,
    )

    data class RecordedRequest(
        val index: Int,
        val method: String,
        val path: String,
        val query: String?,
    )

    data class InjectedHttpFailure(
        val statusCode: Int,
        val detail: String,
        val closeConnectionWithoutResponse: Boolean = false,
    )

    private data class UploadSession(
        val sessionId: String,
        var filename: String?,
        val chunksByIndex: MutableMap<Int, ByteArray> = LinkedHashMap(),
        var offsetBuffer: ByteArrayOutputStream? = null,
        var totalBytes: Long = 0L,
    ) {
        @Synchronized
        fun appendChunk(chunkIndex: Int, offset: Long?, bytes: ByteArray, filename: String?): Long {
            if (!filename.isNullOrBlank()) {
                this.filename = filename
            }
            if (offset != null) {
                val existing = offsetBuffer?.toByteArray() ?: ByteArray(0)
                val endPos = (offset.toInt() + bytes.size).coerceAtLeast(existing.size)
                val next = ByteArray(endPos)
                System.arraycopy(existing, 0, next, 0, existing.size)
                System.arraycopy(bytes, 0, next, offset.toInt(), bytes.size)
                offsetBuffer = ByteArrayOutputStream(next.size).apply { write(next) }
                totalBytes = next.size.toLong()
            } else {
                chunksByIndex[chunkIndex] = bytes
                totalBytes = chunksByIndex.values.sumOf { it.size.toLong() }
            }
            return totalBytes
        }

        @Synchronized
        fun assembleBytes(): ByteArray {
            val ob = offsetBuffer
            if (ob != null) return ob.toByteArray()
            val out = ByteArrayOutputStream()
            chunksByIndex.keys.sorted().forEach { idx ->
                out.write(chunksByIndex.getValue(idx))
            }
            return out.toByteArray()
        }
    }

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val executor = Executors.newCachedThreadPool()
    private val requestCounter = AtomicInteger(0)
    private val textPackages = ConcurrentHashMap<String, ByteArray>()
    private val uploadSessions = ConcurrentHashMap<String, UploadSession>()
    private val failureByRequestIndex = ConcurrentHashMap<Int, InjectedHttpFailure>()
    private val failureByPathPrefix = ConcurrentHashMap<String, CopyOnWriteArrayList<InjectedHttpFailure>>()
    private val _recordedRequests = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile
    var imageUpgradeHandler: (ImageUpgradeRequest) -> JSONObject = { req ->
        defaultImageResponse(req)
    }

    @Volatile
    var videoProcessHandler: (VideoProcessRequest) -> JSONObject = { req ->
        defaultVideoResponse(req)
    }

    @Volatile
    var customFailureHook: ((RecordedRequest) -> InjectedHttpFailure?)? = null

    val port: Int
        get() = server.address.port

    val baseUrl: String
        get() = "http://127.0.0.1:$port"

    val recordedRequests: List<RecordedRequest>
        get() = _recordedRequests.toList()

    val requestCount: Int
        get() = requestCounter.get()

    init {
        server.executor = executor
        server.createContext("/api/lan/v1/") { exchange ->
            handleRequest(exchange)
        }
        server.start()
    }

    fun registerTextPackage(spaceId: String, zipBytes: ByteArray) {
        textPackages[spaceId] = zipBytes
    }

    fun removeTextPackage(spaceId: String) {
        textPackages.remove(spaceId)
    }

    fun expireUploadSession(sessionId: String) {
        uploadSessions.remove(sessionId)
    }

    fun expireAllUploadSessions() {
        uploadSessions.clear()
    }

    fun activeUploadSessionIds(): Set<String> = uploadSessions.keys.toSet()

    /** Fail the 1-based Nth HTTP request arriving at the server. */
    fun injectFailureOnRequestIndex(
        oneBasedIndex: Int,
        statusCode: Int = 503,
        detail: String = "Injected transient failure",
        closeConnectionWithoutResponse: Boolean = false,
    ) {
        failureByRequestIndex[oneBasedIndex] = InjectedHttpFailure(
            statusCode = statusCode,
            detail = detail,
            closeConnectionWithoutResponse = closeConnectionWithoutResponse,
        )
    }

    /** Enqueue a one-shot failure for the next request whose path matches [path]. */
    fun enqueueFailureForPath(
        path: String,
        statusCode: Int = 503,
        detail: String = "Injected failure for $path",
        closeConnectionWithoutResponse: Boolean = false,
    ) {
        failureByPathPrefix.computeIfAbsent(path) { CopyOnWriteArrayList() }
            .add(InjectedHttpFailure(statusCode, detail, closeConnectionWithoutResponse))
    }

    fun clearFailureInjections() {
        failureByRequestIndex.clear()
        failureByPathPrefix.clear()
        customFailureHook = null
    }

    private fun handleRequest(exchange: HttpExchange) {
        val reqIdx = requestCounter.incrementAndGet()
        val method = exchange.requestMethod.uppercase()
        val path = exchange.requestURI.path ?: "/"
        val query = exchange.requestURI.rawQuery
        val recorded = RecordedRequest(reqIdx, method, path, query)
        _recordedRequests.add(recorded)

        try {
            // Drain body if failure hook triggers cleanly on response
            val injected = failureByRequestIndex.remove(reqIdx)
                ?: failureByPathPrefix[path]?.let { queue ->
                    if (queue.isNotEmpty()) queue.removeAt(0) else null
                }
                ?: customFailureHook?.invoke(recorded)

            if (injected != null) {
                if (injected.closeConnectionWithoutResponse) {
                    exchange.close()
                    return
                }
                runCatching { exchange.requestBody.readBytes() }
                sendJsonError(exchange, injected.statusCode, injected.detail)
                return
            }

            when {
                method == "GET" && path == "/api/lan/v1/capabilities" -> {
                    sendJson(exchange, 200, buildCapabilitiesJson())
                }

                method == "POST" && path == "/api/lan/v1/upgrade/image" -> {
                    handleUpgradeImage(exchange)
                }

                method == "POST" && path == "/api/lan/v1/upgrade/video/upload" -> {
                    handleVideoUpload(exchange)
                }

                method == "POST" && path == "/api/lan/v1/upgrade/video/process" -> {
                    handleVideoProcess(exchange)
                }

                method in listOf("POST", "PUT") && path == "/api/lan/v1/upgrade/status" -> {
                    runCatching { exchange.requestBody.readBytes() }
                    sendJson(exchange, 200, JSONObject().apply { put("ok", true) })
                }

                method == "GET" && path.startsWith("/api/lan/v1/models/") && path.endsWith("/text_package.zip") -> {
                    handleTextPackage(exchange, path)
                }

                else -> {
                    sendJsonError(exchange, 404, "Not found: $method $path")
                }
            }
        } catch (t: Throwable) {
            runCatching {
                sendJsonError(exchange, 500, t.message ?: t.javaClass.simpleName)
            }
        } finally {
            runCatching { exchange.close() }
        }
    }

    private fun buildCapabilitiesJson(): JSONObject {
        val registeredSpaces = textPackages.keys.sorted()
        val activePkgAvail = activeSpaceId in registeredSpaces

        val spacesArr = JSONArray()
        spacesArr.put(
            JSONObject().apply {
                put("spaceId", activeSpaceId)
                put("providerId", semanticProviderId)
                put("modelId", semanticModelId)
                put("modelVersion", semanticModelVersion)
                put("dimension", semanticDimension)
                put("codecId", semanticCodecId)
                put("formatVersion", semanticFormatVersion)
                put("textPackageAvailable", activePkgAvail)
                if (activePkgAvail) {
                    put("textPackageUrl", "/api/lan/v1/models/$activeSpaceId/text_package.zip")
                }
            },
        )
        registeredSpaces.filter { it != activeSpaceId }.forEach { spId ->
            spacesArr.put(
                JSONObject().apply {
                    put("spaceId", spId)
                    put("textPackageAvailable", true)
                    put("textPackageUrl", "/api/lan/v1/models/$spId/text_package.zip")
                },
            )
        }

        val slots = JSONObject().apply {
            put(
                "semantic",
                JSONObject().apply {
                    put("available", true)
                    put("providerId", semanticProviderId)
                    put("modelId", semanticModelId)
                    put("modelVersion", semanticModelVersion)
                    put("spaceId", activeSpaceId)
                    put("dimension", semanticDimension)
                    put("codecId", semanticCodecId)
                    put("formatVersion", semanticFormatVersion)
                    put("textPackageAvailable", activePkgAvail)
                },
            )
            put(
                "face",
                JSONObject().apply {
                    put("available", true)
                    put("providerId", faceProviderId)
                    put("modelId", faceModelId)
                    put("modelVersion", faceModelVersion)
                },
            )
            put(
                "scene",
                JSONObject().apply {
                    put("available", true)
                    put("providerId", "pc:scene")
                    put("modelId", "scene-v1")
                    put("modelVersion", 1)
                },
            )
            put(
                "ocr",
                JSONObject().apply {
                    put("available", true)
                    put("providerId", "pc:ocr")
                    put("modelId", "paddleocr-v5")
                    put("modelVersion", 1)
                },
            )
            put(
                "quality",
                JSONObject().apply {
                    put("available", true)
                    put("providerId", "pc:quality")
                    put("modelId", "quality-v1")
                    put("modelVersion", 1)
                },
            )
        }

        val availableSpaceIds = LinkedHashSet<String>().apply {
            if (activeSpaceId.isNotBlank()) add(activeSpaceId)
            addAll(registeredSpaces)
        }

        return JSONObject().apply {
            put("protocolVersion", "lan-upgrade-v1")
            put("serverVersion", "0.1.0")
            put("deviceName", deviceName)
            put("statelessFaceClustering", true)
            put("activeSpaceId", activeSpaceId)
            put("spaceId", activeSpaceId)
            put("availableSpaceIds", JSONArray(availableSpaceIds.toList()))
            put("textPackageAvailable", activePkgAvail || registeredSpaces.isNotEmpty())
            put("vlmAvailable", vlmAvailable)
            put("asrAvailable", asrAvailable)
            put("slots", slots)
            put("spaces", spacesArr)
        }
    }

    private fun handleUpgradeImage(exchange: HttpExchange) {
        val ct = exchange.requestHeaders.getFirst("Content-Type").orEmpty()
        val body = exchange.requestBody.readBytes()
        if (!ct.lowercase().contains("multipart/form-data")) {
            sendJsonError(exchange, 400, "Expected multipart/form-data")
            return
        }
        val (fields, files) = parseMultipart(ct, body)
        val filePart = files["file"] ?: files["image"]
        if (filePart == null || filePart.bytes.isEmpty()) {
            sendJsonError(exchange, 400, "Missing or empty multipart 'file' field")
            return
        }
        val stagesRaw = fields["stages"]?.trim()?.takeIf { it.isNotEmpty() }
        val stages = stagesRaw?.let { raw ->
            if (raw.startsWith("[")) {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.getString(it) }
            } else {
                raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            }
        }
        val runVlm = fields["runVlm"]?.trim()?.lowercase() in setOf("1", "true", "yes")
        val req = ImageUpgradeRequest(
            filename = filePart.filename,
            imageBytes = filePart.bytes,
            mediaKey = fields["mediaKey"]?.trim()?.ifEmpty { null },
            runVlm = runVlm,
            stages = stages,
        )
        val response = imageUpgradeHandler(req)
        sendJson(exchange, 200, response)
    }

    private fun handleVideoUpload(exchange: HttpExchange) {
        val ct = exchange.requestHeaders.getFirst("Content-Type").orEmpty()
        val queryParams = parseQueryParams(exchange.requestURI.rawQuery)
        val body = exchange.requestBody.readBytes()

        val filename: String?
        val sessionIdRaw: String?
        val chunkIdxRaw: String?
        val offsetRaw: String?
        val isLastRaw: String?
        val chunkBytes: ByteArray

        if (ct.lowercase().contains("multipart/form-data")) {
            val (fields, files) = parseMultipart(ct, body)
            val part = files["file"] ?: files["chunk"]
            if (part == null) {
                sendJsonError(exchange, 400, "Missing multipart 'file' or 'chunk' field")
                return
            }
            chunkBytes = part.bytes
            filename = part.filename ?: fields["filename"] ?: queryParams["filename"]
            sessionIdRaw = fields["sessionId"] ?: queryParams["sessionId"]
            chunkIdxRaw = fields["chunkIndex"] ?: queryParams["chunkIndex"] ?: "0"
            offsetRaw = fields["offset"] ?: queryParams["offset"]
            isLastRaw = fields["isLast"] ?: queryParams["isLast"] ?: "false"
        } else {
            chunkBytes = body
            filename = queryParams["filename"]
            sessionIdRaw = queryParams["sessionId"]
            chunkIdxRaw = queryParams["chunkIndex"] ?: "0"
            offsetRaw = queryParams["offset"]
            isLastRaw = queryParams["isLast"] ?: "false"
        }

        val chunkIndex = chunkIdxRaw?.toIntOrNull()
        if (chunkIndex == null || chunkIndex < 0) {
            sendJsonError(exchange, 400, "Invalid chunkIndex")
            return
        }
        val offset = offsetRaw?.takeIf { it.isNotBlank() }?.let { raw ->
            raw.toLongOrNull() ?: run {
                sendJsonError(exchange, 400, "Invalid offset")
                return
            }
        }
        if (offset != null && offset < 0L) {
            sendJsonError(exchange, 400, "Negative offset")
            return
        }
        val isLast = isLastRaw?.trim()?.lowercase() in setOf("1", "true", "yes")
        val isInitial = (offset == null || offset == 0L) && chunkIndex == 0

        val session: UploadSession = if (sessionIdRaw != null) {
            val sid = sessionIdRaw.trim()
            if (sid.isEmpty() || "/" in sid || "\\" in sid || ".." in sid) {
                sendJsonError(exchange, 400, "Invalid sessionId")
                return
            }
            val existing = uploadSessions[sid]
            if (existing == null) {
                if (!isInitial) {
                    sendJsonError(exchange, 404, "Upload session $sid does not exist or has expired")
                    return
                }
                UploadSession(sid, filename).also { uploadSessions[sid] = it }
            } else {
                existing
            }
        } else {
            if (!isInitial) {
                sendJsonError(exchange, 400, "sessionId is required for continuation chunks")
                return
            }
            val sid = UUID.randomUUID().toString().replace("-", "")
            UploadSession(sid, filename).also { uploadSessions[sid] = it }
        }

        val totalBytes = session.appendChunk(chunkIndex, offset, chunkBytes, filename)
        val resp = JSONObject().apply {
            put("sessionId", session.sessionId)
            put("chunkIndex", chunkIndex)
            put("bytesReceived", chunkBytes.size)
            put("totalBytes", totalBytes)
            put("isLast", isLast)
            put("expiresInSeconds", 120.0)
        }
        sendJson(exchange, 200, resp)
    }

    private fun handleVideoProcess(exchange: HttpExchange) {
        val ct = exchange.requestHeaders.getFirst("Content-Type").orEmpty().lowercase()
        val queryParams = parseQueryParams(exchange.requestURI.rawQuery)
        val body = exchange.requestBody.readBytes()

        var sessionId: String? = queryParams["sessionId"]
        var mediaKey: String? = queryParams["mediaKey"]

        if (ct.contains("application/json") && body.isNotEmpty()) {
            val obj = JSONObject(String(body, StandardCharsets.UTF_8))
            if (obj.has("sessionId") && !obj.isNull("sessionId")) {
                sessionId = obj.optString("sessionId", "")
            }
            if (obj.has("mediaKey") && !obj.isNull("mediaKey")) {
                mediaKey = obj.optString("mediaKey", "")
            }
        } else if (ct.contains("multipart/form-data")) {
            val (fields, _) = parseMultipart(ct, body)
            fields["sessionId"]?.let { sessionId = it }
            fields["mediaKey"]?.let { mediaKey = it }
        }

        val sid = sessionId?.trim().orEmpty()
        if (sid.isEmpty()) {
            sendJsonError(exchange, 400, "Missing sessionId")
            return
        }
        val session = uploadSessions[sid]
        if (session == null) {
            sendJsonError(exchange, 404, "Upload session $sid does not exist or has expired")
            return
        }
        val assembled = session.assembleBytes()
        if (assembled.isEmpty()) {
            sendJsonError(exchange, 400, "Upload session $sid contains no video chunks")
            return
        }
        uploadSessions.remove(sid)
        val response = videoProcessHandler(
            VideoProcessRequest(
                sessionId = sid,
                mediaKey = mediaKey?.trim()?.ifEmpty { null },
                assembledVideoBytes = assembled,
                filename = session.filename,
            ),
        )
        if (!response.has("sessionId")) response.put("sessionId", sid)
        if (!response.has("syncTier")) response.put("syncTier", "PC_HIGH")
        sendJson(exchange, 200, response)
    }

    private fun handleTextPackage(exchange: HttpExchange, path: String) {
        val encodedSpace = path.removePrefix("/api/lan/v1/models/").removeSuffix("/text_package.zip")
        val spaceId = URLDecoder.decode(encodedSpace, StandardCharsets.UTF_8.name())
        if (spaceId.isBlank() || "/" in spaceId || "\\" in spaceId || ".." in spaceId) {
            sendJsonError(exchange, 400, "Invalid space_id: $spaceId")
            return
        }
        val zipBytes = textPackages[spaceId]
        if (zipBytes == null) {
            sendJsonError(exchange, 404, "No text companion package for space $spaceId")
            return
        }
        exchange.responseHeaders.set("Content-Type", "application/zip")
        exchange.responseHeaders.set("Content-Disposition", "attachment; filename=\"text_package.zip\"")
        exchange.sendResponseHeaders(200, zipBytes.size.toLong())
        exchange.responseBody.use { it.write(zipBytes) }
    }

    private fun defaultImageResponse(req: ImageUpgradeRequest): JSONObject {
        val vec = JSONArray().apply {
            for (i in 0 until semanticDimension) put(if (i == 0) 1.0 else 0.0)
        }
        return JSONObject().apply {
            put(
                "embeddings",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("spaceId", activeSpaceId)
                            put("providerId", semanticProviderId)
                            put("modelId", semanticModelId)
                            put("modelVersion", semanticModelVersion)
                            put("dimension", semanticDimension)
                            put("codecId", semanticCodecId)
                            put("formatVersion", semanticFormatVersion)
                            put("vector", vec)
                            put("syncTier", "PC_HIGH")
                        },
                    )
                },
            )
            put("ocrText", JSONObject.NULL)
            put("aiLabels", JSONArray(listOf("photo")))
            put("sceneType", "nature")
            put("mediaDomain", "photo")
            put("qualityScore", 0.9)
            put("vlmSummary", JSONObject.NULL)
            put("ftsText", "nature photo")
            put("faces", JSONArray())
            put("syncTier", "PC_HIGH")
        }
    }

    private fun defaultVideoResponse(req: VideoProcessRequest): JSONObject {
        val segVec = JSONArray().apply {
            for (i in 0 until semanticDimension) put(if (i == 0) 1.0 else 0.0)
        }
        val markers = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("timestampMs", 2000L)
                    put("kind", "vlm")
                    put("label", "Default marker")
                },
            )
        }
        val featureStore = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("pluginId", "video:timeline_markers")
                    put("featureType", "timeline_markers")
                    put("dataJson", markers.toString())
                    put("schemaJson", """{"type":"timeline_markers","version":1}""")
                    put("modelVersion", 1)
                },
            )
        }
        return JSONObject().apply {
            put("sessionId", req.sessionId)
            put("syncTier", "PC_HIGH")
            put("faces", JSONArray())
            put(
                "segmentEmbeddings",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("segmentIndex", 0)
                            put("startMs", 0L)
                            put("endMs", 5000L)
                            put("spaceId", activeSpaceId)
                            put("vector", segVec)
                            put("dimension", semanticDimension)
                            put("codecId", semanticCodecId)
                            put("formatVersion", semanticFormatVersion)
                            put("modelVersion", semanticModelVersion)
                            put("syncTier", "PC_HIGH")
                        },
                    )
                },
            )
            put("asrText", "")
            put("ocrText", "")
            put("vlmSummary", "")
            put("timelineMarkers", markers)
            put("featureStore", featureStore)
            put("aiLabels", JSONArray(listOf("video")))
            put("sceneType", "nature")
            put("mediaDomain", "photo")
            put("qualityScore", 0.85)
            put("ftsText", "")
            put("hasAudio", false)
            put("durationMs", 5000L)
        }
    }

    private fun sendJson(exchange: HttpExchange, statusCode: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun sendJsonError(exchange: HttpExchange, statusCode: Int, detail: String) {
        sendJson(exchange, statusCode, JSONObject().apply { put("detail", detail) })
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        rawQuery.split('&').forEach { pair ->
            if (pair.isBlank()) return@forEach
            val idx = pair.indexOf('=')
            val key = URLDecoder.decode(if (idx >= 0) pair.substring(0, idx) else pair, StandardCharsets.UTF_8.name())
            val value = if (idx >= 0) URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name()) else ""
            map[key] = value
        }
        return map
    }

    private fun parseMultipart(
        contentType: String,
        body: ByteArray,
    ): Pair<Map<String, String>, Map<String, UploadedFile>> {
        val boundaryMatch = Regex("boundary=(\"([^\"]+)\"|([^;\\s]+))", RegexOption.IGNORE_CASE)
            .find(contentType)
            ?: return emptyMap<String, String>() to emptyMap()
        val boundary = (boundaryMatch.groupValues[2].ifEmpty { boundaryMatch.groupValues[3] }).trim()
        val delim = "--$boundary".toByteArray(StandardCharsets.ISO_8859_1)
        val headerSep = "\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1)

        val fields = LinkedHashMap<String, String>()
        val files = LinkedHashMap<String, UploadedFile>()

        val positions = findAllOccurrences(body, delim)
        for (i in 0 until positions.size - 1) {
            val partStart = positions[i] + delim.size
            // Check closing "--"
            if (partStart + 1 < body.size && body[partStart] == '-'.code.toByte() && body[partStart + 1] == '-'.code.toByte()) {
                break
            }
            val contentStart = if (partStart + 1 < body.size && body[partStart] == '\r'.code.toByte() && body[partStart + 1] == '\n'.code.toByte()) {
                partStart + 2
            } else {
                partStart
            }
            var partEnd = positions[i + 1]
            if (partEnd >= 2 && body[partEnd - 2] == '\r'.code.toByte() && body[partEnd - 1] == '\n'.code.toByte()) {
                partEnd -= 2
            }
            if (contentStart >= partEnd) continue

            val headerEndIdx = indexOf(body, headerSep, contentStart, partEnd)
            if (headerEndIdx < 0) continue

            val headersRaw = String(body, contentStart, headerEndIdx - contentStart, StandardCharsets.UTF_8)
            val payloadStart = headerEndIdx + headerSep.size
            val payloadBytes = body.copyOfRange(payloadStart, partEnd)

            var fieldName: String? = null
            var filename: String? = null
            var partContentType: String? = null
            headersRaw.split("\r\n").forEach { line ->
                val colon = line.indexOf(':')
                if (colon <= 0) return@forEach
                val hName = line.substring(0, colon).trim().lowercase()
                val hVal = line.substring(colon + 1).trim()
                if (hName == "content-disposition") {
                    fieldName = Regex("""name="([^"]+)"""").find(hVal)?.groupValues?.get(1)
                    filename = Regex("""filename="([^"]*)"""").find(hVal)?.groupValues?.get(1)
                } else if (hName == "content-type") {
                    partContentType = hVal
                }
            }
            val key = fieldName ?: continue
            if (filename != null) {
                files[key] = UploadedFile(filename = filename, contentType = partContentType, bytes = payloadBytes)
            } else {
                fields[key] = String(payloadBytes, StandardCharsets.UTF_8)
            }
        }
        return fields to files
    }

    private fun findAllOccurrences(haystack: ByteArray, needle: ByteArray): List<Int> {
        val out = ArrayList<Int>()
        var idx = 0
        while (idx <= haystack.size - needle.size) {
            val found = indexOf(haystack, needle, idx, haystack.size)
            if (found < 0) break
            out.add(found)
            idx = found + needle.size
        }
        return out
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int, to: Int): Int {
        val limit = to - needle.size
        outer@ for (i in from..limit) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    override fun close() {
        runCatching { server.stop(0) }
        runCatching { executor.shutdownNow() }
    }

    companion object {
        const val DEFAULT_SPACE_ID = "sem:fake_pc_siglip2_v1"
    }
}
