package com.renyxin.localalbum.e2e.harness

import android.graphics.Color
import androidx.room.withTransaction
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.thumbnail.SourceVersionCodec
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.core.thumbnail.ThumbnailSpec
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.AnalysisStateEntity
import com.renyxin.localalbum.data.db.entity.AnalysisTaskEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity
import com.renyxin.localalbum.data.db.entity.DuplicateHashStagingEntity
import com.renyxin.localalbum.data.db.entity.EnhancementOutboxEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterPrototypeEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.LibraryPipelineEntity
import com.renyxin.localalbum.data.db.entity.LibraryPipelineStage
import com.renyxin.localalbum.data.db.entity.MaintenanceRunEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterGenerationEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterMemberEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.SemanticIndexMetaEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailCacheEntryEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailTaskEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.edition.EditionFeatures
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * High-level real Room v36 SQLite library seeder for simulated-user E2E tests.
 *
 * Operates exclusively on the REAL in-memory Room [AppDatabase] and REAL filesystem files via
 * [TempMediaFileFactory] — zero DAO or Room mocks. Automatically generates matching `READY`
 * `_grid_v5.webp` [ThumbnailCacheEntryEntity] rows unless opted out, so `home_media_snapshot`
 * marks `thumbnailState = 'READY'` and `LibraryPipelineCoordinator.wake()` never triggers spurious
 * thumbnail repairs.
 */
class RoomLibrarySeeder(
    private val database: AppDatabase,
    private val mediaFactory: TempMediaFileFactory,
    private val albumRepository: AlbumRepository,
    private val editionFeatures: EditionFeatures,
) {
    private val thumbsDir: File = File(mediaFactory.tempRoot, ".thumbs").apply { mkdirs() }
    private val duplicateGenCounter = AtomicLong(0L)
    private val facePrototypeGenCounter = AtomicLong(0L)
    private val defaultTimestampCursor = AtomicLong(1_735_689_600_000L) // 2025-01-01T00:00:00Z

    fun nextTimestampMs(stepMs: Long = 60_000L): Long =
        defaultTimestampCursor.addAndGet(stepMs)

    /**
     * Inserts [items] into `media_items` in SQLite-safe chunks (≤500 rows) and optionally seeds
     * matching `READY` grid [ThumbnailCacheEntryEntity] files + rows for every non-trashed item.
     */
    suspend fun seedMedia(
        items: List<MediaEntity>,
        withReadyThumbs: Boolean = true,
    ): List<MediaEntity> {
        if (items.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val resolved = items.map { entity ->
            if (!withReadyThumbs || entity.isTrashed || entity.isCorrupted) {
                entity
            } else {
                val thumbFile = createGridThumbFile(entity)
                entity.copy(thumbnailPath = thumbFile.absolutePath)
            }
        }
        database.withTransaction {
            resolved.chunked(SQL_CHUNK_SIZE).forEach { chunk ->
                database.mediaDao().insertAll(chunk)
            }
            if (withReadyThumbs) {
                val cacheDao = database.thumbnailCacheDao()
                for (entity in resolved) {
                    val thumbPath = entity.thumbnailPath ?: continue
                    if (entity.isTrashed || entity.isCorrupted) continue
                    val thumbFile = File(thumbPath)
                    if (!thumbFile.isFile) continue
                    val sourceVersion = SourceVersionCodec.encode(
                        modifiedAtMs = entity.modifiedAtMs.coerceAtLeast(0L),
                        fileSize = entity.fileSize.coerceAtLeast(0L),
                        fingerprintHead = entity.fingerprintHead,
                    )
                    cacheDao.upsert(
                        ThumbnailCacheEntryEntity(
                            filePath = entity.filePath,
                            sizeClass = ThumbnailSpec.SIZE_GRID,
                            sourceVersion = sourceVersion,
                            path = thumbPath,
                            byteSize = thumbFile.length(),
                            lastAccessAt = now,
                            createdAt = now,
                            mediaType = entity.mediaType.name,
                            formatVersion = ThumbnailIdentity.CURRENT_FORMAT_VERSION,
                            state = ThumbnailCacheEntryEntity.STATE_READY,
                        ),
                    )
                }
            }
        }
        return resolved
    }

    /**
     * Creates a real PNG or JPEG file on disk and seeds its corresponding [MediaEntity] (plus a
     * matching `READY` `_grid_v5.webp` thumbnail cache entry when [withReadyThumb] is true).
     */
    suspend fun seedPhoto(
        relativePath: String,
        capturedAtMs: Long = nextTimestampMs(),
        modifiedAtMs: Long = capturedAtMs,
        width: Int = 16,
        height: Int = 16,
        color: Int = Color.rgb(72, 136, 216),
        isFavorite: Boolean = false,
        isTrashed: Boolean = false,
        deletedAtMs: Long = if (isTrashed) System.currentTimeMillis() else 0L,
        make: String? = null,
        model: String? = null,
        aperture: String? = null,
        focalLength: String? = null,
        iso: String? = null,
        exposureTime: String? = null,
        latitude: Double? = null,
        longitude: Double? = null,
        sceneType: String? = null,
        ocrText: String? = null,
        qualityScore: Float = 0.85f,
        isCorrupted: Boolean = false,
        corruptedBytesOnDisk: Boolean = isCorrupted,
        faceClusterId: String? = null,
        mediaDomain: String? = null,
        aiLabels: String? = null,
        aigcPrompt: String? = null,
        aigcModel: String? = null,
        exif: TempMediaFileFactory.ExifSpec? = null,
        pngChunks: List<TempMediaFileFactory.PngTextChunk> = emptyList(),
        withReadyThumb: Boolean = !isTrashed && !isCorrupted && !corruptedBytesOnDisk,
    ): MediaEntity {
        val lower = relativePath.lowercase(Locale.US)
        val file = when {
            corruptedBytesOnDisk -> mediaFactory.createCorruptedFile(relativePath, lastModifiedMs = modifiedAtMs)
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> mediaFactory.createJpeg(
                relativePath = relativePath,
                width = width,
                height = height,
                color = color,
                exif = exif,
                lastModifiedMs = modifiedAtMs,
            )
            else -> mediaFactory.createPng(
                relativePath = relativePath,
                width = width,
                height = height,
                color = color,
                textChunks = pngChunks,
                lastModifiedMs = modifiedAtMs,
            )
        }
        val mime = when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            else -> "image/png"
        }
        val entity = MediaEntity(
            filePath = file.absolutePath,
            fileName = file.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = capturedAtMs,
            modifiedAtMs = file.lastModified().coerceAtLeast(0L),
            parentPath = file.parentFile?.absolutePath ?: mediaFactory.tempRoot.absolutePath,
            fileSize = file.length(),
            isFavorite = isFavorite,
            isTrashed = isTrashed,
            deletedAtMs = deletedAtMs,
            width = width,
            height = height,
            mimeType = mime,
            latitude = latitude,
            longitude = longitude,
            make = make ?: exif?.make,
            model = model ?: exif?.model,
            aperture = aperture ?: exif?.fNumber,
            focalLength = focalLength ?: exif?.focalLength,
            iso = iso ?: exif?.iso,
            exposureTime = exposureTime ?: exif?.exposureTime,
            sceneType = sceneType,
            ocrText = ocrText,
            qualityScore = qualityScore,
            isCorrupted = isCorrupted,
            faceClusterId = faceClusterId,
            mediaDomain = mediaDomain,
            aiLabels = aiLabels,
            aigcPrompt = aigcPrompt,
            aigcModel = aigcModel,
        )
        return seedMedia(listOf(entity), withReadyThumbs = withReadyThumb).single()
    }

    /**
     * Creates a real ISO BMFF MP4 stub file on disk and seeds its corresponding [MediaEntity].
     */
    suspend fun seedVideo(
        relativePath: String,
        capturedAtMs: Long = nextTimestampMs(),
        modifiedAtMs: Long = capturedAtMs,
        durationMs: Long = 15_000L,
        width: Int = 1280,
        height: Int = 720,
        sizeBytes: Int = 4096,
        isFavorite: Boolean = false,
        isTrashed: Boolean = false,
        deletedAtMs: Long = if (isTrashed) System.currentTimeMillis() else 0L,
        withReadyThumb: Boolean = !isTrashed,
    ): MediaEntity {
        val file = mediaFactory.createVideoStub(
            relativePath = relativePath,
            sizeBytes = sizeBytes,
            lastModifiedMs = modifiedAtMs,
        )
        val entity = MediaEntity(
            filePath = file.absolutePath,
            fileName = file.name,
            mediaType = MediaType.VIDEO,
            capturedAtMs = capturedAtMs,
            modifiedAtMs = file.lastModified().coerceAtLeast(0L),
            parentPath = file.parentFile?.absolutePath ?: mediaFactory.tempRoot.absolutePath,
            fileSize = file.length(),
            isFavorite = isFavorite,
            isTrashed = isTrashed,
            deletedAtMs = deletedAtMs,
            width = width,
            height = height,
            mimeType = "video/mp4",
            durationMs = durationMs,
        )
        return seedMedia(listOf(entity), withReadyThumbs = withReadyThumb).single()
    }

    suspend fun seedTrashedMedia(
        relativePath: String,
        capturedAtMs: Long = nextTimestampMs(),
        deletedAtMs: Long = System.currentTimeMillis(),
        isFavorite: Boolean = false,
    ): MediaEntity = seedPhoto(
        relativePath = relativePath,
        capturedAtMs = capturedAtMs,
        isFavorite = isFavorite,
        isTrashed = true,
        deletedAtMs = deletedAtMs,
        withReadyThumb = false,
    )

    suspend fun seedCustomAlbum(
        name: String,
        parentId: Long? = null,
        coverPath: String? = null,
        sortOrder: Int = 0,
        memberPaths: List<String> = emptyList(),
    ): Long {
        val albumId = database.customAlbumDao().insertAlbum(
            CustomAlbumEntity(
                parentId = parentId,
                name = name,
                coverPath = coverPath,
                sortOrder = sortOrder,
            ),
        )
        if (memberPaths.isNotEmpty()) {
            seedCustomAlbumMedia(albumId, memberPaths)
        }
        return albumId
    }

    suspend fun seedCustomAlbumMedia(
        albumId: Long,
        filePaths: List<String>,
        addedAtMs: Long = System.currentTimeMillis(),
    ) {
        if (filePaths.isEmpty()) return
        val members = filePaths.mapIndexed { idx, path ->
            CustomAlbumMediaEntity(
                albumId = albumId,
                filePath = path,
                addedAtMs = addedAtMs + idx,
            )
        }
        members.chunked(SQL_CHUNK_SIZE).forEach { chunk ->
            database.customAlbumDao().insertMembers(chunk)
        }
    }

    suspend fun seedUserTag(
        name: String,
        colorHex: String? = null,
        pinned: Boolean = false,
        filePaths: List<String> = emptyList(),
    ): Long {
        val display = UserTagEntity.displayName(name)
        val normalized = UserTagEntity.normalizeName(name)
        val tagId = database.userTagDao().insertTag(
            UserTagEntity(
                name = display,
                normalizedName = normalized,
                colorHex = colorHex,
                pinned = pinned,
            ),
        )
        if (filePaths.isNotEmpty()) {
            seedMediaTagRefs(filePaths, listOf(tagId))
        }
        return tagId
    }

    suspend fun seedMediaTagRefs(
        filePaths: List<String>,
        tagIds: List<Long>,
        createdAtMs: Long = System.currentTimeMillis(),
    ) {
        if (filePaths.isEmpty() || tagIds.isEmpty()) return
        val refs = buildList {
            for (path in filePaths) {
                for (tagId in tagIds) {
                    add(MediaTagRefEntity(filePath = path, tagId = tagId, createdAtMs = createdAtMs))
                }
            }
        }
        refs.chunked(SQL_CHUNK_SIZE).forEach { chunk ->
            database.userTagDao().insertRefs(chunk)
        }
    }

    /**
     * Publishes one or more exact duplicate groups via the real
     * `duplicateMaintenanceDao.finalizeAndPublish(...)` transaction!
     *
     * Pass a map of `exactHash -> list of MediaEntity` (each group needs ≥ 2 members).
     */
    suspend fun seedExactDuplicateGroups(
        groupsByHash: Map<String, List<MediaEntity>>,
    ): Long {
        val dao = database.duplicateMaintenanceDao()
        val generation = maxOf(
            dao.maxGeneration(MaintenanceRunEntity.TASK_DUPLICATE_EXACT) + 1L,
            duplicateGenCounter.incrementAndGet(),
        )
        val now = System.currentTimeMillis()
        dao.insertRun(
            MaintenanceRunEntity(
                taskType = MaintenanceRunEntity.TASK_DUPLICATE_EXACT,
                generation = generation,
                status = MaintenanceRunEntity.STATUS_FINALIZING,
                startedAt = now,
                updatedAt = now,
            ),
        )
        val staging = groupsByHash.flatMap { (hash, members) ->
            members.map { entity ->
                DuplicateHashStagingEntity(
                    generation = generation,
                    filePath = entity.filePath,
                    fileSize = entity.fileSize.coerceAtLeast(1L),
                    exactHash = hash,
                    qualityScore = entity.qualityScore,
                    modifiedAtMs = entity.modifiedAtMs,
                )
            }
        }
        staging.chunked(SQL_CHUNK_SIZE).forEach { dao.insertHashes(it) }
        val published = dao.finalizeAndPublish(MaintenanceRunEntity.TASK_DUPLICATE_EXACT, generation, now)
        check(published) { "Failed to publish exact duplicate generation $generation" }
        return generation
    }

    suspend fun seedExactDuplicateGroup(
        exactHash: String,
        members: List<MediaEntity>,
    ): Long = seedExactDuplicateGroups(mapOf(exactHash to members))

    /**
     * Inserts a `FAILED` row directly into `analysis_tasks` (since `AnalysisTaskDao.insertIgnore`
     * is `protected`).
     */
    fun seedFailedAnalysisTask(
        filePath: String,
        lastError: String = "推理超时",
        sourceVersion: String = SourceVersionCodec.encode(1000L, 1024L, null),
        pipelineScope: String = AnalysisTaskEntity.DEFAULT_PIPELINE_SCOPE,
        priority: Int = AnalysisTaskEntity.PRIORITY_SCAN,
        attemptCount: Int = 3,
        scanId: String? = null,
    ) {
        val now = System.currentTimeMillis()
        database.openHelper.writableDatabase.execSQL(
            """
            INSERT OR REPLACE INTO analysis_tasks
                (filePath, sourceVersion, pipelineScope, priority, status, attemptCount,
                 nextRetryAt, leaseUntil, leaseToken, lastError, createdAt, updatedAt, scanId)
            VALUES (?, ?, ?, ?, ?, ?, 0, 0, NULL, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf<Any?>(
                filePath,
                sourceVersion,
                pipelineScope,
                priority,
                AnalysisTaskEntity.STATUS_FAILED,
                attemptCount,
                lastError,
                now,
                now,
                scanId,
            ),
        )
        database.invalidationTracker.refreshVersionsAsync()
    }

    /**
     * Inserts a `FAILED` row directly into `thumbnail_tasks` (since `ThumbnailTaskDao.insertIgnore`
     * is `protected`).
     */
    fun seedFailedThumbnailTask(
        filePath: String,
        mediaType: String = ThumbnailIdentity.MEDIA_IMAGE,
        lastError: String = "缩略图解码失败",
        sourceVersion: String = SourceVersionCodec.encode(1000L, 1024L, null),
        sizeClass: String = ThumbnailTaskEntity.SIZE_GRID,
        formatVersion: Int = ThumbnailIdentity.CURRENT_FORMAT_VERSION,
        priority: Int = ThumbnailTaskEntity.PRIORITY_BACKGROUND,
        attemptCount: Int = 3,
        scanId: String? = null,
    ) {
        val now = System.currentTimeMillis()
        database.openHelper.writableDatabase.execSQL(
            """
            INSERT OR REPLACE INTO thumbnail_tasks
                (filePath, sizeClass, sourceVersion, mediaType, formatVersion, priority, status,
                 attemptCount, nextRetryAt, leaseUntil, leaseToken, lastError, createdAt, updatedAt, scanId)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 0, NULL, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf<Any?>(
                filePath,
                sizeClass,
                sourceVersion,
                mediaType,
                formatVersion,
                priority,
                ThumbnailTaskEntity.STATUS_FAILED,
                attemptCount,
                lastError,
                now,
                now,
                scanId,
            ),
        )
        database.invalidationTracker.refreshVersionsAsync()
    }

    /**
     * Inserts a `FAILED` row directly into `enhancement_outbox` (since `EnhancementOutboxDao.insertIgnore`
     * is `protected`).
     */
    fun seedFailedOutbox(
        filePath: String,
        scanId: String = "scan-e2e-1",
        profileId: String = editionFeatures.editionId,
        mediaType: String = ThumbnailIdentity.MEDIA_IMAGE,
        lastError: String = "增强任务入队失败",
        sourceVersion: String = SourceVersionCodec.encode(1000L, 1024L, null),
        pipelineScope: String = AnalysisTaskEntity.DEFAULT_PIPELINE_SCOPE,
        enqueueAnalysis: Boolean = true,
        enqueueThumbnail: Boolean = true,
        parentPath: String = File(filePath).parent ?: mediaFactory.tempRoot.absolutePath,
        attemptCount: Int = 3,
    ) {
        val now = System.currentTimeMillis()
        database.openHelper.writableDatabase.execSQL(
            """
            INSERT OR REPLACE INTO enhancement_outbox
                (scanId, profileId, filePath, sourceVersion, mediaType, pipelineScope,
                 enqueueAnalysis, enqueueThumbnail, parentPath, status, attemptCount,
                 nextRetryAt, leaseUntil, leaseToken, lastError, createdAt, updatedAt)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, NULL, ?, ?, ?)
            """.trimIndent(),
            arrayOf<Any?>(
                scanId,
                profileId,
                filePath,
                sourceVersion,
                mediaType,
                pipelineScope,
                if (enqueueAnalysis) 1 else 0,
                if (enqueueThumbnail) 1 else 0,
                parentPath,
                EnhancementOutboxEntity.STATUS_FAILED,
                attemptCount,
                lastError,
                now,
                now,
            ),
        )
        database.invalidationTracker.refreshVersionsAsync()
    }

    suspend fun seedAnalysisState(
        filePath: String,
        stageId: String,
        status: String = AnalysisStateEntity.STATUS_DONE,
        modelVersion: Int = 1,
    ) {
        database.analysisStateDao().upsertAll(
            listOf(
                AnalysisStateEntity(
                    filePath = filePath,
                    stageId = stageId,
                    status = status,
                    modelVersion = modelVersion,
                ),
            ),
        )
    }

    suspend fun seedDeletionTombstone(tombstone: DeletionTombstoneEntity) {
        database.deletionTombstoneDao().upsert(tombstone)
    }

    suspend fun seedFace(
        filePath: String,
        clusterId: String?,
        personName: String? = null,
        embedding: FloatArray = defaultFaceEmbedding(clusterId ?: filePath),
        boxLeft: Float = 0.2f,
        boxTop: Float = 0.2f,
        boxRight: Float = 0.6f,
        boxBottom: Float = 0.6f,
        thumbnailPath: String? = filePath,
    ) {
        val serialized = embedding.joinToString(",") { String.format(Locale.US, "%.6f", it) }
        database.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    filePath = filePath,
                    clusterId = clusterId,
                    personName = personName,
                    embedding = serialized,
                    boxLeft = boxLeft,
                    boxTop = boxTop,
                    boxRight = boxRight,
                    boxBottom = boxBottom,
                    thumbnailPath = thumbnailPath,
                ),
            ),
        )
    }

    suspend fun seedFaceClusterMeta(
        clusterId: String,
        personName: String? = null,
        status: String = FaceClusterMetaEntity.STATUS_ACTIVE,
        generation: Long = 1L,
        providerScope: String = "fake:insightface",
        modelScope: String = "fake:insightface",
    ) {
        database.faceClusterDao().upsertMeta(
            FaceClusterMetaEntity(
                generation = generation,
                clusterId = clusterId,
                personName = personName,
                status = status,
                providerScope = providerScope,
                modelScope = modelScope,
            ),
        )
    }

    /**
     * Seeds face prototypes and publishes an active `TASK_FACE_PROTOTYPES` maintenance run so
     * merge-suggestion and incremental-assignment queries read them via `activePrototypesAfter`.
     */
    suspend fun seedFacePrototypes(
        prototypesByCluster: Map<String, List<FloatArray>>,
        providerScope: String = "fake:insightface",
        modelScope: String = "fake:insightface",
        sampleCount: Long = 2L,
    ): Long {
        val dao = database.faceClusterDao()
        val generation = maxOf(
            dao.maxGeneration(MaintenanceRunEntity.TASK_FACE_PROTOTYPES) + 1L,
            facePrototypeGenCounter.incrementAndGet(),
        )
        val now = System.currentTimeMillis()
        dao.insertRun(
            MaintenanceRunEntity(
                taskType = MaintenanceRunEntity.TASK_FACE_PROTOTYPES,
                generation = generation,
                status = MaintenanceRunEntity.STATUS_FINALIZING,
                startedAt = now,
                updatedAt = now,
            ),
        )
        val rows = buildList {
            for ((clusterId, vectors) in prototypesByCluster) {
                vectors.forEachIndexed { idx, vec ->
                    val serialized = vec.joinToString(",") { String.format(Locale.US, "%.6f", it) }
                    add(
                        FaceClusterPrototypeEntity(
                            generation = generation,
                            clusterId = clusterId,
                            prototypeIndex = idx,
                            embedding = serialized,
                            sampleCount = sampleCount,
                            providerScope = providerScope,
                            modelScope = modelScope,
                            updatedAt = now,
                        ),
                    )
                }
            }
        }
        if (rows.isNotEmpty()) {
            dao.upsertPrototypes(rows)
        }
        val published = dao.publish(generation, now)
        check(published) { "Failed to publish face prototypes generation $generation" }
        return generation
    }

    suspend fun seedSemanticEmbeddings(
        provider: SemanticEmbedProvider,
        vectorsByPath: Map<String, FloatArray>,
        activateMeta: Boolean = true,
        overrideSpaceId: String? = null,
        quantized: Boolean = false,
        indexStatus: String = SemanticIndexMetaEntity.STATUS_READY,
        generation: Long = 1L,
    ): SemanticVectorSpace {
        val baseSpace = SemanticVectorSpace.from(provider)
        val effectiveSpaceId = overrideSpaceId ?: baseSpace.spaceId
        val now = System.currentTimeMillis()
        val codecId = if (quantized) EmbeddingCodec.CODEC_ID_SQ8 else EmbeddingCodec.CODEC_ID
        val rows = vectorsByPath.map { (path, vector) ->
            val normalized = FakeSemanticEmbedProvider.normalize(vector)
            val blob = if (quantized) {
                EmbeddingCodec.encodeQuantized(normalized)
            } else {
                EmbeddingCodec.encode(normalized)
            }
            MediaEmbedding(
                filePath = path,
                embedding = "",
                modelVersion = baseSpace.modelVersion,
                generatedAtMs = now,
                source = "clip",
                embeddingBlob = blob,
                providerId = baseSpace.providerId,
                modelId = baseSpace.modelId,
                dimension = baseSpace.dimension,
                spaceId = effectiveSpaceId,
                generation = generation,
                codecId = codecId,
                formatVersion = EmbeddingCodec.FORMAT_VERSION,
            )
        }
        rows.chunked(SQL_CHUNK_SIZE).forEach { chunk ->
            database.embeddingDao().insertEmbeddings(chunk)
        }
        if (activateMeta) {
            seedSemanticIndexMeta(
                SemanticIndexMetaEntity(
                    spaceId = effectiveSpaceId,
                    providerId = baseSpace.providerId,
                    modelId = baseSpace.modelId,
                    modelVersion = baseSpace.modelVersion,
                    dimension = baseSpace.dimension,
                    codecId = baseSpace.codecId,
                    formatVersion = baseSpace.formatVersion,
                    activeGeneration = generation,
                    isActive = true,
                    status = indexStatus,
                    vectorCount = rows.size.toLong(),
                    indexedCount = rows.size.toLong(),
                    deletedCount = 0L,
                    indexKind = SemanticIndexMetaEntity.INDEX_EXACT,
                    builtAt = now,
                    updatedAt = now,
                ),
            )
        }
        CompactQuantizedVectorIndex.invalidate()
        return baseSpace
    }

    suspend fun seedSemanticIndexMeta(meta: SemanticIndexMetaEntity) {
        database.semanticDao().upsertIndexMeta(meta)
    }

    suspend fun seedSemanticClusters(
        spaceId: String,
        clusters: List<SemanticClusterMetaEntity>,
        members: List<SemanticClusterMemberEntity>,
        generation: Long = 1L,
    ): Boolean {
        val now = System.currentTimeMillis()
        val genEntity = SemanticClusterGenerationEntity(
            spaceId = spaceId,
            generation = generation,
            status = "BUILDING",
            isActive = false,
            sampleLimit = 500,
            sampledCount = members.size,
            clusterCount = clusters.size,
            createdAt = now,
            completedAt = 0L,
        )
        return database.semanticDao().replaceAndPublishClusters(
            generation = genEntity,
            clusters = clusters,
            members = members,
            now = now,
        )
    }

    /**
     * Replaces the single `library_pipeline` row (`pipelineId = "default"`) cleanly via SQL so
     * tests can drive any durable pipeline stage (`READY`, empty-library `READY`, `UNINITIALIZED`,
     * `INITIAL_SCAN`, `INITIAL_THUMBNAILS`, `NEEDS_REBUILD`, `FAILED`, etc.).
     */
    fun setPipelineState(
        stage: LibraryPipelineStage = LibraryPipelineStage.READY,
        activeRunId: String? = null,
        candidateGeneration: Long = 0L,
        publishedGeneration: Long = 1L,
        hasPublishedBaseline: Boolean = true,
        rebuildRequested: Boolean = false,
        rebuildRequired: Boolean = false,
        rebuildReason: String? = null,
        progressCompleted: Int = 0,
        progressTotal: Int = 0,
        failureCount: Int = 0,
        lastError: String? = null,
    ) {
        val now = System.currentTimeMillis()
        database.openHelper.writableDatabase.execSQL(
            """
            INSERT OR REPLACE INTO library_pipeline
                (pipelineId, stage, activeRunId, candidateGeneration, publishedGeneration,
                 hasPublishedBaseline, rebuildRequested, rebuildRequired, rebuildReason,
                 progressCompleted, progressTotal, failureCount, lastError, updatedAt)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf<Any?>(
                LibraryPipelineEntity.DEFAULT_PIPELINE_ID,
                stage.name,
                activeRunId,
                candidateGeneration,
                publishedGeneration,
                if (hasPublishedBaseline) 1 else 0,
                if (rebuildRequested) 1 else 0,
                if (rebuildRequired) 1 else 0,
                rebuildReason,
                progressCompleted,
                progressTotal,
                failureCount,
                lastError,
                now,
            ),
        )
        database.invalidationTracker.refreshVersionsAsync()
    }

    /**
     * Publishes all seeded canonical rows into every production read model in the exact order
     * required by Room v36:
     * 1. Chunked `rebuildFtsRowsFromEntities` (≤500/chunk, after tags & faces are seeded!)
     * 2. `homeMediaSnapshotDao.replaceFromCanonical(generation)`
     * 3. `library_pipeline` `READY` + `hasPublishedBaseline = 1` (or `UNINITIALIZED` when empty
     *    unless `publishEmptyBaseline = true`)
     * 4. `albumRepository.loadFromDb()` (publishes `album_snapshot_*`, `_albumTree`, `_stats`)
     * 5. `CompactQuantizedVectorIndex.invalidate()`
     */
    suspend fun commitAndPublish(
        generation: Long = 1L,
        publishEmptyBaseline: Boolean = false,
    ) {
        var cursor: String? = null
        var nonTrashedCount = 0
        while (true) {
            val chunk = database.mediaDao().getExportPageAfter(cursor, SQL_CHUNK_SIZE)
            if (chunk.isEmpty()) break
            database.mediaDao().rebuildFtsRowsFromEntities(chunk)
            nonTrashedCount += chunk.count { !it.isTrashed }
            cursor = chunk.last().filePath
            if (chunk.size < SQL_CHUNK_SIZE) break
        }
        database.homeMediaSnapshotDao().replaceFromCanonical(generation)

        if (nonTrashedCount > 0 || publishEmptyBaseline) {
            setPipelineState(
                stage = LibraryPipelineStage.READY,
                publishedGeneration = generation,
                hasPublishedBaseline = true,
            )
        } else {
            setPipelineState(
                stage = LibraryPipelineStage.UNINITIALIZED,
                publishedGeneration = 0L,
                hasPublishedBaseline = false,
            )
        }

        albumRepository.loadFromDb()
        CompactQuantizedVectorIndex.invalidate()
    }

    private fun createGridThumbFile(entity: MediaEntity): File {
        val key = ThumbnailIdentity.sha256Hex(entity.filePath)
        val thumbName = "${key}_${ThumbnailSpec.SIZE_GRID}_v${ThumbnailIdentity.CURRENT_FORMAT_VERSION}.webp"
        val relative = ".thumbs/$thumbName"
        val existing = File(thumbsDir, thumbName)
        return if (existing.isFile && existing.length() > 0L) {
            existing
        } else {
            mediaFactory.createFastWebp(relative)
        }
    }

    companion object {
        private const val SQL_CHUNK_SIZE = 500

        fun defaultFaceEmbedding(seed: String, dim: Int = 512): FloatArray {
            val vec = FloatArray(dim)
            val idx = (seed.hashCode().and(0x7fffffff)) % dim
            vec[idx] = 1f
            return vec
        }
    }
}
