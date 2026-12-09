package com.renyxin.localalbum.core.portable

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import com.renyxin.localalbum.core.exif.AigcMetadataExtractor
import com.renyxin.localalbum.core.exif.ExifExtractor
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.QualityProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.FtsTextCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.ExternalShareCache
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `full`-only manual fallback analyzer for external/NAS libraries when a PC companion
 * is unavailable and no active `scan.lease.json` is held.
 *
 * Strictly manual (never auto-invoked on mount), reuses [AnalysisBitmapResolver],
 * [ExifExtractor], [AigcMetadataExtractor], and active [CapabilityRegistryV2] providers
 * (never calling `OrtEnvironment.getEnvironment` directly), writes WebP `thumbs/` and
 * `patches/<deviceId>_<patchId>.zip` (`tier = "MOBILE_FALLBACK"`), never modifies
 * `snapshots/`, and triggers [PortableSnapshotSyncEngine.mountAndSync] +
 * [CompactQuantizedVectorIndex.invalidate].
 */
class ExternalMobileFallbackScanner(
    private val context: Context,
    private val database: AppDatabase,
    private val storageBackendRegistry: StorageBackendRegistry,
    private val capabilityRegistry: CapabilityRegistryV2,
    private val prefsStore: ExternalVolumePreferencesStore,
    private val syncEngineSupplier: () -> PortableSnapshotSyncEngine,
    private val externalShareCache: ExternalShareCache? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : PortableMobileFallbackRunner {

    override suspend fun runManualFallback(libraryId: String): MobileFallbackOutcome =
        runManualFallback(libraryId = libraryId, maxItems = DEFAULT_MAX_ITEMS)

    suspend fun runManualFallback(
        libraryId: String,
        maxItems: Int = DEFAULT_MAX_ITEMS,
    ): MobileFallbackOutcome = withContext(Dispatchers.IO) {
        val volume = database.libraryVolumeDao().getById(libraryId)
            ?: return@withContext MobileFallbackOutcome(
                success = false,
                errorMessage = "未找到外置库 $libraryId",
            )
        val backend = storageBackendRegistry.getBackend(libraryId)
            ?: return@withContext MobileFallbackOutcome(
                success = false,
                deniedReadOnly = true,
                errorMessage = "外置库当前未挂载",
            )
        if (!backend.isWritable) {
            return@withContext MobileFallbackOutcome(
                success = false,
                deniedReadOnly = true,
                errorMessage = "当前挂载通道为只读，无法写入兜底分析补丁",
            )
        }

        val probe = PortableLibraryProbe(
            database = database,
            storageBackendRegistry = storageBackendRegistry,
            clockMs = clockMs,
        )
        val activeLease = probe.readScanLease(backend)
        if (activeLease != null && activeLease.isActive(clockMs())) {
            return@withContext MobileFallbackOutcome(
                success = false,
                skippedActiveLease = true,
                errorMessage = "${activeLease.ownerName.ifBlank { "电脑端" }} 正在建立索引，已暂停本机兜底识别",
            )
        }

        val candidates = collectCandidates(libraryId, backend, maxItems)
        if (candidates.isEmpty()) {
            return@withContext MobileFallbackOutcome(
                success = true,
                processedCount = 0,
            )
        }

        val faceProvider = capabilityRegistry.getActiveProvider<FaceProvider>("face")
        val semanticProvider = capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic")
        val sceneProvider = capabilityRegistry.getActiveProvider<SceneProvider>("scene")
        val qualityProvider = capabilityRegistry.getActiveProvider<QualityProvider>("quality")
        val ocrProvider = capabilityRegistry.getActiveProvider<OcrProvider>("ocr")

        val semanticSpace = semanticProvider?.let { SemanticVectorSpace.from(it) }
        val deviceId = prefsStore.getOrCreateDeviceId()
        val patchId = UUID.randomUUID().toString().replace("-", "").take(12)
        val patchRelPath = "${VolumeMountMonitor.PATCHES_DIR_REL}/${deviceId}_$patchId.zip"
        val now = clockMs()

        val mediaLines = ArrayList<String>()
        val faceLines = ArrayList<String>()
        val embeddingLines = ArrayList<String>()
        val ftsLines = ArrayList<String>()
        val analysisStateLines = ArrayList<String>()
        val spacesUsed = LinkedHashSet<String>()

        val workDir = File(context.cacheDir, "mobile_fallback_$patchId").apply { mkdirs() }
        var processedCount = 0
        try {
            for (entity in candidates) {
                if (entity.syncTier.equals("PC_HIGH", ignoreCase = true)) continue
                val parts = MediaLocator.parseExternalPath(entity.filePath) ?: continue
                val relPath = parts.relativePath

                val stat = runCatching { backend.stat(relPath) }.getOrNull()
                val fileSize = entity.fileSize.takeIf { it > 0L } ?: stat?.byteSize ?: 0L
                val fpHead = entity.fingerprintHead?.takeIf { it.isNotBlank() }
                    ?: runCatching {
                        backend.openInputStream(relPath).use { MediaLocator.computeFingerprintHead(it) }
                    }.getOrNull()
                    ?: continue
                val mediaKey = entity.mediaKey?.takeIf { it.isNotBlank() }
                    ?: MediaLocator.computeMediaKey(libraryId, relPath, fileSize, fpHead)

                val exif = runCatching { ExifExtractor.extractFromPath(entity.filePath, storageBackendRegistry) }.getOrNull()
                val aigc = runCatching { AigcMetadataExtractor.extractFromPath(entity.filePath, storageBackendRegistry) }.getOrNull()

                val decodedPreview = AnalysisBitmapResolver.decodeForAnalysis(
                    filePath = entity.filePath,
                    maxDim = 1280,
                    allowVideoPoster = true,
                    backendRegistryOverride = storageBackendRegistry,
                    shareCacheOverride = externalShareCache,
                )

                val stagedImageFile = if (decodedPreview != null) {
                    val tmp = File(workDir, "${mediaKey}.jpg")
                    FileOutputStream(tmp).use { out ->
                        decodedPreview.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    }
                    tmp
                } else {
                    AnalysisBitmapResolver.resolveReadableImageFile(
                        filePath = entity.filePath,
                        minAcceptableDim = 512,
                        allowVideoPoster = false,
                        backendRegistryOverride = storageBackendRegistry,
                        shareCacheOverride = externalShareCache,
                    )
                }

                // Write grid & preview WebP thumbnails when decoded
                if (decodedPreview != null) {
                    writeWebpThumb(backend, MediaLocator.thumbRelPath("preview", mediaKey), decodedPreview, 1280, centerCrop = false)
                    writeWebpThumb(backend, MediaLocator.thumbRelPath("grid", mediaKey), decodedPreview, 256, centerCrop = true)
                }

                var sceneType = entity.sceneType
                var mediaDomain = entity.mediaDomain
                var aiLabelsList: List<String> = entity.aiLabels
                    ?.split(',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()
                var qualityScore = entity.qualityScore
                var ocrText = entity.ocrText

                if (stagedImageFile != null && stagedImageFile.isFile) {
                    if (qualityProvider != null) {
                        runCatching { qualityProvider.assess(stagedImageFile) }.getOrNull()?.let { q ->
                            qualityScore = q.overall
                        }
                    }
                    if (sceneProvider != null) {
                        runCatching { sceneProvider.classify(stagedImageFile) }.getOrNull()?.let { sc ->
                            sceneType = sc.topLabel.ifBlank { sceneType }
                            mediaDomain = sc.mediaDomain ?: mediaDomain
                            if (sc.aiLabels.isNotEmpty()) {
                                aiLabelsList = sc.aiLabels
                            }
                        }
                    }
                    if (ocrProvider != null && entity.mediaType == MediaType.IMAGE) {
                        runCatching { ocrProvider.recognize(stagedImageFile) }.getOrNull()?.let { ocr ->
                            val clean = ocr.fullText.trim()
                            if (clean.isNotEmpty()) {
                                ocrText = clean
                            }
                        }
                    }
                    if (semanticProvider != null && semanticSpace != null) {
                        val imgCtx = SemanticEmbedProvider.ImageContext(
                            sceneType = sceneType,
                            ocrText = ocrText,
                            qualityScore = qualityScore,
                        )
                        runCatching { semanticProvider.embedImage(stagedImageFile, imgCtx) }.getOrNull()?.let { vec ->
                            val sq8 = EmbeddingCodec.encodeQuantized(vec)
                            val b64 = Base64.getEncoder().encodeToString(sq8)
                            spacesUsed += semanticSpace.spaceId
                            embeddingLines += JSONObject().apply {
                                put("filePath", entity.filePath)
                                put("mediaKey", mediaKey)
                                put("spaceId", semanticSpace.spaceId)
                                put("providerId", semanticSpace.providerId)
                                put("modelId", semanticSpace.modelId)
                                put("modelVersion", semanticSpace.modelVersion)
                                put("dimension", semanticSpace.dimension)
                                put("codecId", EmbeddingCodec.CODEC_ID_SQ8)
                                put("formatVersion", EmbeddingCodec.FORMAT_VERSION)
                                put("embeddingB64", b64)
                                put("generatedAtMs", now)
                                put("source", "mobile_fallback")
                                put("syncTier", SYNC_TIER_MOBILE_FALLBACK)
                            }.toString()
                        }
                    }
                    if (faceProvider != null && entity.mediaType == MediaType.IMAGE) {
                        val detected = runCatching { faceProvider.detectFaces(stagedImageFile) }.getOrDefault(emptyList())
                        val sourceBmpForCrop = decodedPreview ?: runCatching {
                            BitmapFactory.decodeFile(stagedImageFile.absolutePath)
                        }.getOrNull()
                        for (face in detected) {
                            val fk = MediaLocator.computeFaceKey(
                                mediaKey = mediaKey,
                                boxLeft = face.box.left,
                                boxTop = face.box.top,
                                boxRight = face.box.right,
                                boxBottom = face.box.bottom,
                            )
                            val faceThumbRel = MediaLocator.thumbRelPath("faces", fk)
                            if (sourceBmpForCrop != null) {
                                cropFaceBitmap(sourceBmpForCrop, face.box)?.let { crop ->
                                    writeWebpThumb(backend, faceThumbRel, crop, 192, centerCrop = false)
                                    crop.recycle()
                                }
                            }
                            faceLines += JSONObject().apply {
                                put("filePath", entity.filePath)
                                put("mediaKey", mediaKey)
                                put("faceKey", fk)
                                put("boxLeft", face.box.left.toDouble())
                                put("boxTop", face.box.top.toDouble())
                                put("boxRight", face.box.right.toDouble())
                                put("boxBottom", face.box.bottom.toDouble())
                                put("embedding", JSONArray(face.embedding.map { it.toDouble() }))
                                put("thumbnailPath", faceThumbRel)
                                put("detectedAtMs", now)
                                put("syncTier", SYNC_TIER_MOBILE_FALLBACK)
                            }.toString()
                        }
                    }
                }

                if (decodedPreview != null) {
                    decodedPreview.recycle()
                }
                if (stagedImageFile != null && stagedImageFile.parentFile == workDir) {
                    stagedImageFile.delete()
                }

                val mergedEntity = entity.copy(
                    fileSize = fileSize,
                    fingerprintHead = fpHead,
                    mediaKey = mediaKey,
                    latitude = entity.latitude ?: exif?.gpsLatitude?.toDoubleOrNull(),
                    longitude = entity.longitude ?: exif?.gpsLongitude?.toDoubleOrNull(),
                    make = entity.make ?: exif?.make,
                    model = entity.model ?: exif?.model,
                    aperture = entity.aperture ?: exif?.aperture,
                    focalLength = entity.focalLength ?: exif?.focalLength,
                    iso = entity.iso ?: exif?.iso,
                    exposureTime = entity.exposureTime ?: exif?.exposureTime,
                    orientation = if (entity.orientation != 0) entity.orientation else (exif?.orientation?.toIntOrNull() ?: 0),
                    sceneType = sceneType,
                    mediaDomain = mediaDomain,
                    aiLabels = aiLabelsList.joinToString(",").ifEmpty { null },
                    ocrText = ocrText,
                    qualityScore = qualityScore,
                    aigcPrompt = entity.aigcPrompt ?: aigc?.compactPrompt,
                    aigcModel = entity.aigcModel ?: aigc?.compactModel,
                    syncTier = SYNC_TIER_MOBILE_FALLBACK,
                )

                mediaLines += JSONObject().apply {
                    put("filePath", mergedEntity.filePath)
                    put("relativePath", relPath)
                    put("fileName", mergedEntity.fileName)
                    put("mediaType", mergedEntity.mediaType.name)
                    put("capturedAtMs", mergedEntity.capturedAtMs)
                    put("modifiedAtMs", mergedEntity.modifiedAtMs)
                    put("indexedAtMs", mergedEntity.indexedAtMs)
                    put("fileSize", mergedEntity.fileSize)
                    put("fingerprintHead", fpHead)
                    put("mediaKey", mediaKey)
                    put("width", mergedEntity.width)
                    put("height", mergedEntity.height)
                    put("mimeType", mergedEntity.mimeType)
                    put("durationMs", mergedEntity.durationMs)
                    mergedEntity.latitude?.let { put("latitude", it) }
                    mergedEntity.longitude?.let { put("longitude", it) }
                    mergedEntity.make?.let { put("make", it) }
                    mergedEntity.model?.let { put("model", it) }
                    mergedEntity.aperture?.let { put("aperture", it) }
                    mergedEntity.focalLength?.let { put("focalLength", it) }
                    mergedEntity.iso?.let { put("iso", it) }
                    mergedEntity.exposureTime?.let { put("exposureTime", it) }
                    if (mergedEntity.orientation != 0) {
                        put("orientation", mergedEntity.orientation)
                    }
                    mergedEntity.sceneType?.let { put("sceneType", it) }
                    mergedEntity.mediaDomain?.let { put("mediaDomain", it) }
                    if (aiLabelsList.isNotEmpty()) {
                        put("aiLabels", JSONArray(aiLabelsList))
                    }
                    mergedEntity.ocrText?.let { put("ocrText", it) }
                    put("qualityScore", mergedEntity.qualityScore.toDouble())
                    mergedEntity.aigcPrompt?.let { put("aigcPrompt", it) }
                    mergedEntity.aigcModel?.let { put("aigcModel", it) }
                    put("syncTier", SYNC_TIER_MOBILE_FALLBACK)
                }.toString()

                val ftsText = FtsTextCodec.indexable(
                    listOfNotNull(
                        mergedEntity.fileName,
                        mergedEntity.ocrText,
                        mergedEntity.make,
                        mergedEntity.model,
                        mergedEntity.sceneType,
                        mergedEntity.mediaDomain,
                        mergedEntity.aiLabels,
                        mergedEntity.aigcPrompt,
                        mergedEntity.aigcModel,
                    ).joinToString(" "),
                )
                ftsLines += JSONObject().apply {
                    put("filePath", mergedEntity.filePath)
                    put("mediaKey", mediaKey)
                    put("fileName", FtsTextCodec.indexable(mergedEntity.fileName))
                    put("parentPath", FtsTextCodec.indexable(mergedEntity.parentPath))
                    put("ocrText", ftsText)
                    put("make", FtsTextCodec.indexable(mergedEntity.make))
                    put("model", FtsTextCodec.indexable(mergedEntity.model))
                }.toString()

                analysisStateLines += JSONObject().apply {
                    put("filePath", mergedEntity.filePath)
                    put("mediaKey", mediaKey)
                    put("stageId", "mobile_fallback:v1")
                    put("status", "done")
                    put("modelVersion", 1)
                    put("updatedAtMs", now)
                }.toString()

                processedCount++
            }

            if (mediaLines.isEmpty()) {
                return@withContext MobileFallbackOutcome(success = true, processedCount = 0)
            }

            val patchManifest = JSONObject().apply {
                put("patchId", patchId)
                put("deviceId", deviceId)
                put("libraryId", libraryId)
                put("tier", SYNC_TIER_MOBILE_FALLBACK)
                put("createdAtMs", now)
                put("spaces", JSONArray(spacesUsed.toList()))
            }

            backend.writeAtomic(patchRelPath) { out ->
                ZipOutputStream(out).use { zip ->
                    writeZipEntry(zip, "manifest.json", patchManifest.toString())
                    writeZipLines(zip, "media.ndjson", mediaLines)
                    if (faceLines.isNotEmpty()) writeZipLines(zip, "faces.ndjson", faceLines)
                    if (embeddingLines.isNotEmpty()) writeZipLines(zip, "embeddings.ndjson", embeddingLines)
                    if (ftsLines.isNotEmpty()) writeZipLines(zip, "fts.ndjson", ftsLines)
                    if (analysisStateLines.isNotEmpty()) writeZipLines(zip, "analysis_state.ndjson", analysisStateLines)
                }
            }

            syncEngineSupplier().mountAndSync(volume, backend)
            CompactQuantizedVectorIndex.invalidate()

            MobileFallbackOutcome(
                success = true,
                processedCount = processedCount,
                patchRelPath = patchRelPath,
            )
        } finally {
            workDir.deleteRecursively()
        }
    }

    private suspend fun collectCandidates(
        libraryId: String,
        backend: StorageBackend,
        maxItems: Int,
    ): List<MediaEntity> {
        if (maxItems <= 0) return emptyList()
        val result = ArrayList<MediaEntity>()
        val seenPaths = HashSet<String>()
        var afterPath = ""
        while (result.size < maxItems) {
            val pathPage = database.mediaDao().getPathsByLibraryIdAfter(libraryId, afterPath, 200)
            if (pathPage.isEmpty()) break
            afterPath = pathPage.last()
            val entities = database.mediaDao().getByFilePathsLight(pathPage)
            for (entity in entities) {
                if (!entity.isTrashed &&
                    entity.isOnline &&
                    !entity.syncTier.equals("PC_HIGH", ignoreCase = true) &&
                    !entity.syncTier.equals(SYNC_TIER_MOBILE_FALLBACK, ignoreCase = true)
                ) {
                    if (seenPaths.add(entity.filePath)) {
                        result += entity
                    }
                    if (result.size >= maxItems) break
                }
            }
            if (pathPage.size < 200) break
        }
        if (result.size < maxItems) {
            val discovered = PortableExternalDiscovery.discoverExternalMedia(
                libraryId = libraryId,
                backend = backend,
                database = database,
                maxItems = maxItems - result.size,
                skipIfAlreadyInRoom = true,
                nowMs = clockMs(),
            )
            for (entity in discovered) {
                if (seenPaths.add(entity.filePath)) {
                    result += entity
                    if (result.size >= maxItems) break
                }
            }
        }
        return result
    }

    private suspend fun writeWebpThumb(
        backend: StorageBackend,
        relPath: String,
        source: Bitmap,
        targetMaxDim: Int,
        centerCrop: Boolean,
    ) {
        val scaled = if (centerCrop) {
            scaleCenterCrop(source, targetMaxDim)
        } else {
            scaleFit(source, targetMaxDim)
        }
        try {
            val bytes = ByteArrayOutputStream().use { baos ->
                val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                scaled.compress(format, 82, baos)
                baos.toByteArray()
            }
            backend.writeAtomic(relPath) { out ->
                out.write(bytes)
            }
        } finally {
            if (scaled !== source) {
                scaled.recycle()
            }
        }
    }

    private fun scaleFit(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val maxSide = maxOf(w, h)
        if (maxSide <= maxDim) return src
        val ratio = maxDim.toFloat() / maxSide.toFloat()
        return Bitmap.createScaledBitmap(
            src,
            (w * ratio).toInt().coerceAtLeast(1),
            (h * ratio).toInt().coerceAtLeast(1),
            true,
        )
    }

    private fun scaleCenterCrop(src: Bitmap, size: Int): Bitmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val sq = minOf(w, h)
        val x = ((w - sq) / 2).coerceAtLeast(0)
        val y = ((h - sq) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(src, x, y, sq, sq)
        if (sq == size) return cropped
        val resized = Bitmap.createScaledBitmap(cropped, size, size, true)
        cropped.recycle()
        return resized
    }

    private fun cropFaceBitmap(src: Bitmap, box: android.graphics.RectF): Bitmap? {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return null
        val left = (box.left.coerceIn(0f, 1f) * w).toInt().coerceIn(0, w - 1)
        val top = (box.top.coerceIn(0f, 1f) * h).toInt().coerceIn(0, h - 1)
        val right = (box.right.coerceIn(0f, 1f) * w).toInt().coerceIn(left + 1, w)
        val bottom = (box.bottom.coerceIn(0f, 1f) * h).toInt().coerceIn(top + 1, h)
        val cw = (right - left).coerceAtLeast(1)
        val ch = (bottom - top).coerceAtLeast(1)
        return runCatching { Bitmap.createBitmap(src, left, top, cw, ch) }.getOrNull()
    }

    private fun writeZipEntry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()
    }

    private fun writeZipLines(zip: ZipOutputStream, name: String, lines: List<String>) {
        zip.putNextEntry(ZipEntry(name))
        val nl = "\n".toByteArray(StandardCharsets.UTF_8)
        for (line in lines) {
            zip.write(line.toByteArray(StandardCharsets.UTF_8))
            zip.write(nl)
        }
        zip.closeEntry()
    }

    companion object {
        const val SYNC_TIER_MOBILE_FALLBACK = "MOBILE_FALLBACK"
        const val DEFAULT_MAX_ITEMS = 100
    }
}
