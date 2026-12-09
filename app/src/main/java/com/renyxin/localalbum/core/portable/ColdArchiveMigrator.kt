package com.renyxin.localalbum.core.portable

import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.FtsTextCodec
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.PendingPortableDeltaEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Migrates local phone media files (`/storage/...`) to an external/NAS portable library
 * (`ext://<libraryId>/<targetSubdir>/...`).
 *
 * Guarantees:
 * - Fails closed immediately if `!targetBackend.isWritable`.
 * - Does **NOT** block on an active PC `locks/scan.lease.json` (writes only immutable
 *   `thumbs/`, `patches/<deviceId>_<patchId>.zip`, and append-only `deltas/<deviceId>.ndjson`).
 * - Streams each source file via [StorageBackend.writeStreamAtomic] with zero full-file RAM buffering.
 * - Verifies remote `byteSize` and SHA-256 by streaming back `targetBackend.openInputStream(...)`
 *   before purging local Room rows (`lan_upgrade_checkpoints`, `media_items`, etc.) via
 *   [MediaDeletionCoordinator.purge] or deleting/trashing the local physical file.
 * - Remaps `extPath`, `mediaKey`, `faceKey`, albums, tags, faces, multi-space embeddings,
 *   and `feature_store` into `.localalbum/patches/` + `.localalbum/deltas/`.
 */
class ColdArchiveMigrator(
    private val database: AppDatabase,
    private val mediaDeletionCoordinator: MediaDeletionCoordinator,
    private val prefsStore: ExternalVolumePreferencesStore? = null,
    private val syncEngineSupplier: (() -> PortableSnapshotSyncEngine)? = null,
    private val isLite: Boolean = false,
    private val cleanupHandler: LocalFileCleanupHandler = DefaultLocalFileCleanupHandler,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    enum class LocalCleanupPolicy {
        DELETE,
        MOVE_TO_TRASH,
    }

    fun interface LocalFileCleanupHandler {
        suspend fun cleanup(localFile: File, policy: LocalCleanupPolicy): Boolean
    }

    data class ColdArchiveResult(
        val success: Boolean,
        val migratedCount: Int = 0,
        val migratedExtPaths: List<String> = emptyList(),
        val failedPaths: List<String> = emptyList(),
        val deniedReadOnly: Boolean = false,
        val patchRelPath: String? = null,
        val errorMessage: String? = null,
    )

    private object DefaultLocalFileCleanupHandler : LocalFileCleanupHandler {
        override suspend fun cleanup(localFile: File, policy: LocalCleanupPolicy): Boolean {
            if (!localFile.exists()) return true
            return when (policy) {
                LocalCleanupPolicy.DELETE -> localFile.delete()
                LocalCleanupPolicy.MOVE_TO_TRASH -> {
                    val parent = localFile.parentFile ?: return localFile.delete()
                    val trashed = File(parent, ".trashed-${System.currentTimeMillis()}-${localFile.name}")
                    localFile.renameTo(trashed) || localFile.delete()
                }
            }
        }
    }

    suspend fun migrateToVolume(
        localPaths: List<String>,
        targetVolume: LibraryVolumeEntity,
        targetBackend: StorageBackend,
        targetSubdir: String,
        cleanupPolicy: LocalCleanupPolicy = LocalCleanupPolicy.MOVE_TO_TRASH,
    ): ColdArchiveResult = withContext(Dispatchers.IO) {
        val distinctLocalPaths = localPaths.distinct().filter {
            it.isNotBlank() && !MediaLocator.isExternalPath(it)
        }
        if (distinctLocalPaths.isEmpty()) {
            return@withContext ColdArchiveResult(
                success = true,
                migratedCount = 0,
            )
        }
        if (!targetBackend.isWritable) {
            return@withContext ColdArchiveResult(
                success = false,
                failedPaths = distinctLocalPaths,
                deniedReadOnly = true,
                errorMessage = "目标外置卷为只读挂载，已中止冷归档迁移",
            )
        }

        val normalizedSubdir = targetSubdir.replace('\\', '/').trim().trim('/')
        val deviceId = runCatching { prefsStore?.getOrCreateDeviceId() }.getOrNull()
            ?: "and-${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val patchId = UUID.randomUUID().toString().replace("-", "").take(12)
        val patchRelPath = "${VolumeMountMonitor.PATCHES_DIR_REL}/${deviceId}_$patchId.zip"
        val now = clockMs()

        val mediaLines = ArrayList<String>()
        val faceLines = ArrayList<String>()
        val embeddingLines = ArrayList<String>()
        val segEmbeddingLines = ArrayList<String>()
        val ftsLines = ArrayList<String>()
        val analysisStateLines = ArrayList<String>()
        val featureStoreLines = ArrayList<String>()
        val faceClusterMetaLines = ArrayList<String>()
        val faceClusterTagLines = ArrayList<String>()
        val customAlbumLines = ArrayList<String>()
        val customAlbumMediaLines = ArrayList<String>()
        val userTagLines = ArrayList<String>()
        val mediaTagRefLines = ArrayList<String>()

        val deltaOps = ArrayList<PortableDeltaCodec.DeltaOp>()
        val spacesUsed = LinkedHashSet<String>()
        val seenAlbumIds = HashSet<Long>()
        val seenTagIds = HashSet<Long>()
        val seenClusterUuids = HashSet<String>()

        val verifiedLocalPaths = ArrayList<String>()
        val verifiedLocalFiles = ArrayList<File>()
        val migratedExtPaths = ArrayList<String>()
        val failedPaths = ArrayList<String>()
        val usedRelPaths = HashSet<String>()

        try {
            val entitiesByPath = distinctLocalPaths.chunked(SQL_CHUNK).flatMap { chunk ->
                database.mediaDao().getByFilePathsLight(chunk)
            }.associateBy { it.filePath }

            val allAlbums = database.customAlbumDao().getAllAlbumsIncludingDeleted().associateBy { it.albumId }
            val allTags = database.userTagDao().getAllTagsIncludingDeleted().associateBy { it.tagId }

            for (localPath in distinctLocalPaths) {
                val localFile = File(localPath)
                val entity = entitiesByPath[localPath]
                if (!localFile.isFile || entity == null) {
                    failedPaths += localPath
                    continue
                }

                val targetRelPath = allocateTargetRelPath(
                    subdir = normalizedSubdir,
                    fileName = localFile.name.ifBlank { entity.fileName },
                    usedRelPaths = usedRelPaths,
                )
                val extPath = MediaLocator.toExternalPath(targetVolume.libraryId, targetRelPath)

                // Compute local file SHA-256 and 4096B fingerprintHead via streaming
                val localSize = localFile.length()
                val localSha256 = computeFileSha256(localFile)
                val fpHead = entity.fingerprintHead?.takeIf { it.isNotBlank() }
                    ?: FileInputStream(localFile).use { MediaLocator.computeFingerprintHead(it) }
                val mediaKey = MediaLocator.computeMediaKey(
                    libraryId = targetVolume.libraryId,
                    relativePath = targetRelPath,
                    fileSize = localSize,
                    fingerprintHead = fpHead,
                )

                // Stream original file to targetBackend without full-file RAM buffering
                val streamWriteOk = runCatching {
                    targetBackend.writeStreamAtomic(targetRelPath) {
                        FileInputStream(localFile)
                    }
                    true
                }.getOrDefault(false)
                if (!streamWriteOk) {
                    failedPaths += localPath
                    continue
                }

                // Verify remote byteSize + SHA-256 by streaming back from targetBackend
                val remoteStat = runCatching { targetBackend.stat(targetRelPath) }.getOrNull()
                val remoteSha256 = runCatching {
                    targetBackend.openInputStream(targetRelPath).use { computeStreamSha256(it) }
                }.getOrNull()
                if (remoteStat == null || remoteStat.byteSize != localSize || remoteSha256 != localSha256) {
                    runCatching { targetBackend.deleteFile(targetRelPath) }
                    failedPaths += localPath
                    continue
                }

                // Copy cached local thumbnails (grid/preview) before local purge removes them
                copyLocalMediaThumbIfPresent(localPath, entity, targetBackend, mediaKey)

                val aiLabelsList = entity.aiLabels
                    ?.split(',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    .orEmpty()

                val remappedTier = entity.syncTier.ifBlank { "LOCAL" }
                mediaLines += JSONObject().apply {
                    put("filePath", extPath)
                    put("relativePath", targetRelPath)
                    put("fileName", localFile.name.ifBlank { entity.fileName })
                    put("mediaType", entity.mediaType.name)
                    put("capturedAtMs", entity.capturedAtMs)
                    put("modifiedAtMs", entity.modifiedAtMs)
                    put("indexedAtMs", entity.indexedAtMs)
                    put("fileSize", localSize)
                    put("isFavorite", entity.isFavorite)
                    put("isTrashed", entity.isTrashed)
                    put("deletedAtMs", entity.deletedAtMs)
                    put("width", entity.width)
                    put("height", entity.height)
                    put("mimeType", entity.mimeType)
                    put("durationMs", entity.durationMs)
                    entity.latitude?.let { put("latitude", it) }
                    entity.longitude?.let { put("longitude", it) }
                    entity.make?.let { put("make", it) }
                    entity.model?.let { put("model", it) }
                    entity.aperture?.let { put("aperture", it) }
                    entity.focalLength?.let { put("focalLength", it) }
                    entity.iso?.let { put("iso", it) }
                    entity.exposureTime?.let { put("exposureTime", it) }
                    put("orientation", entity.orientation)
                    put("fingerprintHead", fpHead)
                    put("perceptualHash", entity.perceptualHash)
                    put("mediaKey", mediaKey)
                    put("contentFingerprint", localSha256)
                    put("syncTier", remappedTier)
                    if (!isLite) {
                        entity.sceneType?.let { put("sceneType", it) }
                        entity.mediaDomain?.let { put("mediaDomain", it) }
                        if (aiLabelsList.isNotEmpty()) put("aiLabels", JSONArray(aiLabelsList))
                        entity.ocrText?.let { put("ocrText", it) }
                        put("qualityScore", entity.qualityScore.toDouble())
                        entity.aigcPrompt?.let { put("aigcPrompt", it) }
                        entity.aigcModel?.let { put("aigcModel", it) }
                        entity.faceClusterId?.let { put("faceClusterId", it) }
                    }
                }.toString()

                if (entity.isFavorite) {
                    deltaOps += PortableDeltaCodec.favoriteOp(
                        opId = UUID.randomUUID().toString(),
                        deviceId = deviceId,
                        timestampMs = now,
                        filePath = extPath,
                        mediaKey = mediaKey,
                        isFavorite = true,
                    )
                }

                // Remap custom albums & members
                val albumMemberships = database.customAlbumDao().getMembershipsForFiles(listOf(localPath))
                for (membership in albumMemberships) {
                    val album = allAlbums[membership.albumId] ?: continue
                    val albumUuid = album.albumUuid.ifBlank { "alb-${album.albumId}" }
                    if (seenAlbumIds.add(album.albumId)) {
                        val parentUuid = album.parentId?.let { pid ->
                            allAlbums[pid]?.let { it.albumUuid.ifBlank { "alb-$pid" } }
                        }
                        customAlbumLines += JSONObject().apply {
                            put("albumId", album.albumId)
                            put("albumUuid", albumUuid)
                            parentUuid?.let { put("parentUuid", it) }
                            put("name", album.name)
                            put("sortOrder", album.sortOrder)
                            put("createdAtMs", album.createdAtMs)
                            put("updatedAtMs", album.updatedAtMs)
                            put("isDeleted", album.isDeleted)
                        }.toString()
                        deltaOps += PortableDeltaCodec.albumUpsertOp(
                            opId = UUID.randomUUID().toString(),
                            deviceId = deviceId,
                            timestampMs = maxOf(now, album.updatedAtMs),
                            albumUuid = albumUuid,
                            name = album.name,
                            parentUuid = parentUuid,
                            sortOrder = album.sortOrder,
                            createdAtMs = album.createdAtMs,
                        )
                    }
                    customAlbumMediaLines += JSONObject().apply {
                        put("albumUuid", albumUuid)
                        put("filePath", extPath)
                        put("mediaKey", mediaKey)
                        put("addedAtMs", now)
                    }.toString()
                    deltaOps += PortableDeltaCodec.albumMemberAddOp(
                        opId = UUID.randomUUID().toString(),
                        deviceId = deviceId,
                        timestampMs = now,
                        albumUuid = albumUuid,
                        filePath = extPath,
                        mediaKey = mediaKey,
                        addedAtMs = now,
                    )
                }

                // Remap user tags & refs
                val tagPairs = database.userTagDao().getTagPairsForFiles(listOf(localPath))
                for (pair in tagPairs) {
                    val tag = allTags[pair.tagId] ?: continue
                    val tagUuid = tag.tagUuid.ifBlank { "tag-${tag.tagId}" }
                    if (seenTagIds.add(tag.tagId)) {
                        userTagLines += JSONObject().apply {
                            put("tagId", tag.tagId)
                            put("tagUuid", tagUuid)
                            put("name", tag.name)
                            put("normalizedName", tag.normalizedName)
                            tag.colorHex?.let { put("colorHex", it) }
                            put("pinned", tag.pinned)
                            put("createdAtMs", tag.createdAtMs)
                            put("updatedAtMs", tag.updatedAtMs)
                            put("isDeleted", tag.isDeleted)
                        }.toString()
                        deltaOps += PortableDeltaCodec.tagUpsertOp(
                            opId = UUID.randomUUID().toString(),
                            deviceId = deviceId,
                            timestampMs = maxOf(now, tag.updatedAtMs),
                            tagUuid = tagUuid,
                            name = tag.name,
                            normalizedName = tag.normalizedName,
                            colorHex = tag.colorHex,
                            pinned = tag.pinned,
                            createdAtMs = tag.createdAtMs,
                        )
                    }
                    mediaTagRefLines += JSONObject().apply {
                        put("tagUuid", tagUuid)
                        put("filePath", extPath)
                        put("mediaKey", mediaKey)
                        put("createdAtMs", now)
                    }.toString()
                    deltaOps += PortableDeltaCodec.tagRefAddOp(
                        opId = UUID.randomUUID().toString(),
                        deviceId = deviceId,
                        timestampMs = now,
                        tagUuid = tagUuid,
                        filePath = extPath,
                        mediaKey = mediaKey,
                        createdAtMs = now,
                    )
                }

                if (!isLite) {
                    // Remap faces + faceKey + face thumbs + cluster meta/tags
                    val faces = database.faceDao().getByFilePath(localPath)
                    for (face in faces) {
                        val fk = MediaLocator.computeFaceKey(
                            mediaKey = mediaKey,
                            boxLeft = face.boxLeft,
                            boxTop = face.boxTop,
                            boxRight = face.boxRight,
                            boxBottom = face.boxBottom,
                        )
                        val faceThumbRel = MediaLocator.thumbRelPath("faces", fk)
                        val localFaceThumb = face.thumbnailPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
                        if (localFaceThumb != null) {
                            runCatching {
                                targetBackend.writeStreamAtomic(faceThumbRel) { FileInputStream(localFaceThumb) }
                            }
                        }
                        val clusterUuid = face.clusterUuid?.takeIf { it.isNotBlank() }
                            ?: face.clusterId?.let { "clu-$it" }
                        val clusterId = face.clusterId ?: clusterUuid

                        if (clusterId != null && clusterUuid != null && seenClusterUuids.add(clusterUuid)) {
                            val latestName = database.faceClusterDao().latestPersonName(clusterId) ?: face.personName
                            val latestStatus = database.faceClusterDao().latestStatus(clusterId) ?: FaceClusterMetaEntity.STATUS_ACTIVE
                            faceClusterMetaLines += JSONObject().apply {
                                put("clusterId", clusterId)
                                put("clusterUuid", clusterUuid)
                                latestName?.let { put("personName", it) }
                                put("status", latestStatus)
                                put("createdAt", now)
                                put("updatedAt", now)
                            }.toString()
                            if (!latestName.isNullOrBlank()) {
                                deltaOps += PortableDeltaCodec.personNameSetOp(
                                    opId = UUID.randomUUID().toString(),
                                    deviceId = deviceId,
                                    timestampMs = now,
                                    clusterUuid = clusterUuid,
                                    personName = latestName,
                                )
                            }
                            val clusterTags = database.faceClusterTagDao().getActiveForCluster(clusterUuid)
                            for (ct in clusterTags) {
                                faceClusterTagLines += JSONObject().apply {
                                    put("clusterUuid", ct.clusterUuid)
                                    put("normalizedTag", ct.normalizedTag)
                                    put("tagName", ct.tagName)
                                    put("createdAtMs", ct.createdAtMs)
                                    put("updatedAtMs", ct.updatedAtMs)
                                    put("isDeleted", ct.isDeleted)
                                }.toString()
                                deltaOps += PortableDeltaCodec.personTagAddOp(
                                    opId = UUID.randomUUID().toString(),
                                    deviceId = deviceId,
                                    timestampMs = maxOf(now, ct.updatedAtMs),
                                    clusterUuid = ct.clusterUuid,
                                    tagName = ct.tagName,
                                )
                            }
                        }

                        faceLines += JSONObject().apply {
                            put("filePath", extPath)
                            put("mediaKey", mediaKey)
                            put("faceKey", fk)
                            clusterId?.let { put("clusterId", it) }
                            clusterUuid?.let { put("clusterUuid", it) }
                            face.personName?.let { put("personName", it) }
                            put("embedding", face.embedding)
                            put("boxLeft", face.boxLeft.toDouble())
                            put("boxTop", face.boxTop.toDouble())
                            put("boxRight", face.boxRight.toDouble())
                            put("boxBottom", face.boxBottom.toDouble())
                            put("thumbnailPath", faceThumbRel)
                            put("detectedAtMs", face.detectedAtMs)
                            put("syncTier", remappedTier)
                        }.toString()
                    }

                    // Remap ALL semantic space embeddings for this localPath
                    val embeddings = loadEmbeddingsForFile(localPath)
                    for (emb in embeddings) {
                        spacesUsed += emb.spaceId
                        embeddingLines += JSONObject().apply {
                            put("filePath", extPath)
                            put("mediaKey", mediaKey)
                            put("spaceId", emb.spaceId)
                            put("providerId", emb.providerId)
                            put("modelId", emb.modelId)
                            put("modelVersion", emb.modelVersion)
                            put("dimension", emb.dimension)
                            put("codecId", emb.codecId.ifBlank { EmbeddingCodec.CODEC_ID })
                            put("formatVersion", emb.formatVersion)
                            put("generation", emb.generation)
                            put("generatedAtMs", emb.generatedAtMs)
                            put("source", emb.source)
                            put("syncTier", emb.syncTier.ifBlank { remappedTier })
                            val blob = emb.embeddingBlob
                            if (blob != null && blob.isNotEmpty()) {
                                put("embeddingB64", Base64.getEncoder().encodeToString(blob))
                            }
                            if (emb.embedding.isNotEmpty()) {
                                put("embedding", emb.embedding)
                            }
                        }.toString()
                    }

                    // Remap video_segment_embeddings
                    val segSpaces = database.videoSegmentEmbeddingDao().getDistinctSpaces()
                    for (sp in segSpaces) {
                        val segs = database.videoSegmentEmbeddingDao().getByFilePathInSpace(localPath, sp)
                        for (seg in segs) {
                            spacesUsed += sp
                            segEmbeddingLines += JSONObject().apply {
                                put("filePath", extPath)
                                put("mediaKey", mediaKey)
                                put("spaceId", seg.spaceId)
                                put("segmentIndex", seg.segmentIndex)
                                put("startMs", seg.startMs)
                                put("endMs", seg.endMs)
                                put("embeddingB64", Base64.getEncoder().encodeToString(seg.embeddingBlob))
                                put("dimension", seg.dimension)
                                put("codecId", seg.codecId)
                                put("formatVersion", seg.formatVersion)
                                put("modelVersion", seg.modelVersion)
                                put("syncTier", seg.syncTier.ifBlank { remappedTier })
                            }.toString()
                        }
                    }

                    // Remap feature_store
                    val features = database.featureStoreDao().getByFilePath(localPath)
                    for (feat in features) {
                        featureStoreLines += JSONObject().apply {
                            put("filePath", extPath)
                            put("mediaKey", mediaKey)
                            put("pluginId", feat.pluginId)
                            put("featureType", feat.featureType)
                            put("dataJson", feat.dataJson)
                            put("schemaJson", feat.schemaJson)
                            put("modelVersion", feat.modelVersion)
                            put("generatedAtMs", feat.generatedAtMs)
                        }.toString()
                    }

                    // Remap analysis_state
                    loadAnalysisStatesForFile(localPath).forEach { st ->
                        analysisStateLines += st.apply {
                            put("filePath", extPath)
                            put("mediaKey", mediaKey)
                        }.toString()
                    }

                    // Remap FTS
                    ftsLines += JSONObject().apply {
                        put("filePath", extPath)
                        put("mediaKey", mediaKey)
                        put("fileName", FtsTextCodec.indexable(localFile.name.ifBlank { entity.fileName }))
                        put("parentPath", FtsTextCodec.indexable(extPath.substringBeforeLast('/')))
                        entity.ocrText?.let { put("ocrText", FtsTextCodec.indexable(it)) }
                        entity.make?.let { put("make", FtsTextCodec.indexable(it)) }
                        entity.model?.let { put("model", FtsTextCodec.indexable(it)) }
                    }.toString()
                }

                verifiedLocalPaths += localPath
                verifiedLocalFiles += localFile
                migratedExtPaths += extPath
            }

            if (verifiedLocalPaths.isEmpty()) {
                return@withContext ColdArchiveResult(
                    success = false,
                    migratedCount = 0,
                    failedPaths = failedPaths,
                    errorMessage = "没有校验通过可迁移的媒体文件",
                )
            }

            // Emit patches/<deviceId>_<patchId>.zip
            val manifest = JSONObject().apply {
                put("patchId", patchId)
                put("deviceId", deviceId)
                put("libraryId", targetVolume.libraryId)
                put("createdAtMs", now)
                put("tier", "LOCAL")
                put("spaces", JSONArray(spacesUsed.toList()))
            }
            targetBackend.writeAtomic(patchRelPath) { out ->
                ZipOutputStream(out).use { zip ->
                    writeZipEntry(zip, "manifest.json", manifest.toString())
                    writeZipLinesIfNotEmpty(zip, "media.ndjson", mediaLines)
                    writeZipLinesIfNotEmpty(zip, "faces.ndjson", faceLines)
                    writeZipLinesIfNotEmpty(zip, "embeddings.ndjson", embeddingLines)
                    writeZipLinesIfNotEmpty(zip, "video_segment_embeddings.ndjson", segEmbeddingLines)
                    writeZipLinesIfNotEmpty(zip, "fts.ndjson", ftsLines)
                    writeZipLinesIfNotEmpty(zip, "analysis_state.ndjson", analysisStateLines)
                    writeZipLinesIfNotEmpty(zip, "feature_store.ndjson", featureStoreLines)
                    writeZipLinesIfNotEmpty(zip, "face_cluster_meta.ndjson", faceClusterMetaLines)
                    writeZipLinesIfNotEmpty(zip, "face_cluster_tags.ndjson", faceClusterTagLines)
                    writeZipLinesIfNotEmpty(zip, "custom_albums.ndjson", customAlbumLines)
                    writeZipLinesIfNotEmpty(zip, "custom_album_media.ndjson", customAlbumMediaLines)
                    writeZipLinesIfNotEmpty(zip, "user_tags.ndjson", userTagLines)
                    writeZipLinesIfNotEmpty(zip, "media_tag_refs.ndjson", mediaTagRefLines)
                }
            }

            // Emit deltas/<deviceId>.ndjson (with pending_portable_deltas fallback)
            val deltaRelPath = "${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson"
            for (op in deltaOps) {
                val appended = runCatching {
                    targetBackend.appendLine(deltaRelPath, PortableDeltaCodec.encodeOp(op))
                    true
                }.getOrDefault(false)
                if (!appended) {
                    database.pendingPortableDeltaDao().insert(
                        PendingPortableDeltaEntity(
                            libraryId = targetVolume.libraryId,
                            opId = op.opId,
                            opType = op.opType,
                            payloadJson = op.payloadJson,
                            createdAtMs = op.timestampMs,
                        ),
                    )
                }
            }

            // Purge local lan_upgrade_checkpoints + local media_items via MediaDeletionCoordinator
            database.lanUpgradeCheckpointDao().deleteByFilePaths(verifiedLocalPaths)
            mediaDeletionCoordinator.purge(verifiedLocalPaths, removeFromHomeSnapshot = true)

            // Sync mounted volume so ext:// rows appear immediately if sync engine is wired
            if (targetVolume.isOnline) {
                syncEngineSupplier?.invoke()?.mountAndSync(targetVolume, targetBackend)
            }
            CompactQuantizedVectorIndex.invalidate()

            // Cleanup verified local physical files per user policy
            for (file in verifiedLocalFiles) {
                runCatching { cleanupHandler.cleanup(file, cleanupPolicy) }
            }

            ColdArchiveResult(
                success = failedPaths.isEmpty(),
                migratedCount = verifiedLocalPaths.size,
                migratedExtPaths = migratedExtPaths,
                failedPaths = failedPaths,
                patchRelPath = patchRelPath,
            )
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            ColdArchiveResult(
                success = false,
                migratedCount = verifiedLocalPaths.size,
                migratedExtPaths = migratedExtPaths,
                failedPaths = (failedPaths + distinctLocalPaths.filterNot { it in verifiedLocalPaths }).distinct(),
                errorMessage = t.message ?: t::class.java.simpleName,
            )
        }
    }

    private suspend fun copyLocalMediaThumbIfPresent(
        localPath: String,
        entity: MediaEntity,
        backend: StorageBackend,
        mediaKey: String,
    ) {
        val sourceVersion = com.renyxin.localalbum.core.thumbnail.SourceVersionCodec.encode(
            entity.modifiedAtMs,
            entity.fileSize,
            entity.fingerprintHead,
        )
        val mediaKind = if (entity.mediaType == com.renyxin.localalbum.core.model.MediaType.VIDEO) {
            ThumbnailIdentity.MEDIA_VIDEO
        } else {
            ThumbnailIdentity.MEDIA_IMAGE
        }
        val gridEntry = runCatching {
            database.thumbnailCacheDao().getReady(localPath, ThumbnailIdentity.SIZE_GRID, sourceVersion, mediaKind)
        }.getOrNull()
        val gridFile = gridEntry?.path?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
            ?: entity.thumbnailPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        if (gridFile != null) {
            runCatching {
                backend.writeStreamAtomic(MediaLocator.thumbRelPath("grid", mediaKey)) {
                    FileInputStream(gridFile)
                }
            }
        }
        val previewEntry = runCatching {
            database.thumbnailCacheDao().getReady(localPath, ThumbnailIdentity.SIZE_PREVIEW, sourceVersion, mediaKind)
        }.getOrNull()
        val previewFile = previewEntry?.path?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        if (previewFile != null) {
            runCatching {
                backend.writeStreamAtomic(MediaLocator.thumbRelPath("preview", mediaKey)) {
                    FileInputStream(previewFile)
                }
            }
        }
    }

    private fun loadEmbeddingsForFile(filePath: String): List<MediaEmbedding> {
        val out = ArrayList<MediaEmbedding>()
        val db = database.openHelper.readableDatabase
        db.query(
            """
            SELECT filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                   providerId, modelId, dimension, spaceId, generation, codecId, formatVersion,
                   mediaKey, syncTier
            FROM media_embeddings
            WHERE filePath = ?
            """.trimIndent(),
            arrayOf(filePath),
        ).use { c ->
            while (c.moveToNext()) {
                out += MediaEmbedding(
                    filePath = c.getString(0),
                    embedding = c.getString(1) ?: "",
                    modelVersion = c.getInt(2),
                    generatedAtMs = c.getLong(3),
                    source = c.getString(4) ?: "local",
                    embeddingBlob = if (c.isNull(5)) null else c.getBlob(5),
                    providerId = c.getString(6) ?: "",
                    modelId = c.getString(7) ?: "",
                    dimension = c.getInt(8),
                    spaceId = c.getString(9),
                    generation = c.getLong(10),
                    codecId = c.getString(11) ?: EmbeddingCodec.CODEC_ID,
                    formatVersion = c.getInt(12),
                    mediaKey = if (c.isNull(13)) null else c.getString(13),
                    syncTier = c.getString(14) ?: "LOCAL",
                )
            }
        }
        return out
    }

    private fun loadAnalysisStatesForFile(filePath: String): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val db = database.openHelper.readableDatabase
        db.query(
            "SELECT filePath, stageId, status, modelVersion, updatedAtMs FROM analysis_state WHERE filePath = ?",
            arrayOf(filePath),
        ).use { c ->
            while (c.moveToNext()) {
                out += JSONObject().apply {
                    put("filePath", c.getString(0))
                    put("stageId", c.getString(1))
                    put("status", c.getString(2))
                    put("modelVersion", c.getInt(3))
                    put("updatedAtMs", c.getLong(4))
                }
            }
        }
        return out
    }

    private fun allocateTargetRelPath(
        subdir: String,
        fileName: String,
        usedRelPaths: MutableSet<String>,
    ): String {
        val cleanName = fileName.replace('\\', '/').substringAfterLast('/').ifBlank { "media_item" }
        val baseRel = if (subdir.isEmpty()) cleanName else "$subdir/$cleanName"
        val normBase = MediaLocator.normalizeRelativePath(baseRel)
        if (usedRelPaths.add(normBase)) return normBase
        val dot = cleanName.lastIndexOf('.')
        val stem = if (dot > 0) cleanName.substring(0, dot) else cleanName
        val ext = if (dot > 0) cleanName.substring(dot) else ""
        var idx = 1
        while (true) {
            val candidateName = "${stem}_$idx$ext"
            val candidateRel = MediaLocator.normalizeRelativePath(
                if (subdir.isEmpty()) candidateName else "$subdir/$candidateName",
            )
            if (usedRelPaths.add(candidateRel)) return candidateRel
            idx++
        }
    }

    private fun computeFileSha256(file: File): String =
        FileInputStream(file).use { computeStreamSha256(it) }

    private fun computeStreamSha256(stream: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun writeZipEntry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()
    }

    private fun writeZipLinesIfNotEmpty(zip: ZipOutputStream, name: String, lines: List<String>) {
        if (lines.isEmpty()) return
        zip.putNextEntry(ZipEntry(name))
        val nl = "\n".toByteArray(StandardCharsets.UTF_8)
        for (line in lines) {
            zip.write(line.toByteArray(StandardCharsets.UTF_8))
            zip.write(nl)
        }
        zip.closeEntry()
    }

    companion object {
        private const val SQL_CHUNK = 400
        private const val STREAM_BUFFER_BYTES = 64 * 1024
    }
}
