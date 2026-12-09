package com.renyxin.localalbum.data.backup

import android.database.Cursor
import androidx.room.withTransaction
import com.renyxin.localalbum.core.portable.VolumeMountMonitor
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Streaming, sharded, `.localalbum/`-isomorphic archive exporter.
 *
 * - Streams directly into the caller's [OutputStream] (`ZipOutputStream`) with **zero**
 *   `cacheDir` temporary ZIP staging.
 * - Uses keyset pagination across all tables (never calling `getAllForLegacyExport`).
 * - Automatically shards large tables (`<table>_001.ndjson`, `<table>_002.ndjson`, ...)
 *   when UTF-8 payload size exceeds [maxShardBytes] (default 64 MiB, strictly < 128 MiB).
 * - Preserves all semantic spaces in `media_embeddings` via composite `(filePath, spaceId)`
 *   keyset pagination.
 */
class PortableArchiveExporter(
    private val database: AppDatabase,
    private val isLite: Boolean = false,
) {

    sealed interface ExportScope {
        data object All : ExportScope
        data class Directories(val parentPaths: Set<String>) : ExportScope
        data class CustomAlbums(val albumIds: Set<Long>) : ExportScope
        data class Volume(val libraryId: String) : ExportScope
    }

    data class PortableExportResult(
        val success: Boolean,
        val mediaCount: Int = 0,
        val embeddingCount: Int = 0,
        val shardCount: Int = 0,
        val originalsCount: Int = 0,
        val totalBytesWritten: Long = 0L,
        val errorMessage: String? = null,
    )

    private data class ShardMeta(
        val name: String,
        val relPath: String,
        val sha256: String,
        val byteSize: Long,
        val recordCount: Int,
    )

    private class ShardedZipTableWriter(
        private val zip: ZipOutputStream,
        private val snapshotDir: String,
        private val tableName: String,
        private val maxShardBytes: Long,
        private val onShardClosed: (ShardMeta) -> Unit,
    ) {
        private var shardIndex = 0
        private var currentEntryName = ""
        private var currentEntryRelPath = ""
        private var currentBytes = 0L
        private var currentCount = 0
        private var digest: MessageDigest? = null
        private var isOpen = false
        var totalRecords = 0
            private set
        var totalBytes = 0L
            private set

        fun writeLine(jsonLine: String) {
            val bytes = (jsonLine + "\n").toByteArray(StandardCharsets.UTF_8)
            if (!isOpen || (currentBytes > 0L && currentBytes + bytes.size > maxShardBytes)) {
                closeCurrentShard()
                openNextShard()
            }
            zip.write(bytes)
            digest?.update(bytes)
            currentBytes += bytes.size
            currentCount++
            totalRecords++
            totalBytes += bytes.size
        }

        fun finish() {
            closeCurrentShard()
        }

        private fun openNextShard() {
            shardIndex++
            currentEntryName = "%s_%03d.ndjson".format(Locale.ROOT, tableName, shardIndex)
            currentEntryRelPath = "$snapshotDir/$currentEntryName"
            zip.putNextEntry(ZipEntry(currentEntryRelPath))
            currentBytes = 0L
            currentCount = 0
            digest = MessageDigest.getInstance("SHA-256")
            isOpen = true
        }

        private fun closeCurrentShard() {
            if (!isOpen) return
            zip.closeEntry()
            val hex = digest?.digest()?.joinToString("") { "%02x".format(Locale.ROOT, it) }.orEmpty()
            onShardClosed(
                ShardMeta(
                    name = tableName,
                    relPath = currentEntryRelPath,
                    sha256 = hex,
                    byteSize = currentBytes,
                    recordCount = currentCount,
                ),
            )
            isOpen = false
            digest = null
        }
    }

    suspend fun exportStreaming(
        outputStream: OutputStream,
        scope: ExportScope = ExportScope.All,
        includeOriginals: Boolean = false,
        maxShardBytes: Long = DEFAULT_MAX_SHARD_BYTES,
        storageBackendRegistry: StorageBackendRegistry? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): PortableExportResult = withContext(Dispatchers.IO) {
        require(maxShardBytes in 1L until HARD_MAX_SHARD_BYTES) {
            "maxShardBytes must be in 1 until $HARD_MAX_SHARD_BYTES, got $maxShardBytes"
        }
        try {
            val snapshotVersion = "v_${nowMs}_0001"
            val snapshotDir = ".localalbum/snapshots/$snapshotVersion"
            val libraryId = when (scope) {
                is ExportScope.Volume -> scope.libraryId
                else -> "portable-export-$nowMs"
            }

            val allShards = ArrayList<ShardMeta>()
            val spaces = LinkedHashSet<String>()
            var mediaCount = 0
            var embeddingCount = 0
            var originalsCount = 0
            var totalBytesWritten = 0L

            val resolvedAlbumIds = when (scope) {
                is ExportScope.CustomAlbums -> expandAlbumSubtrees(scope.albumIds)
                else -> emptySet()
            }
            val normalizedParentDirs = when (scope) {
                is ExportScope.Directories -> scope.parentPaths.map { it.trimEnd('/', '\\') }.toSet()
                else -> emptySet()
            }

            suspend fun isPathInScope(entity: MediaEntity): Boolean = when (scope) {
                ExportScope.All -> true
                is ExportScope.Volume -> entity.libraryId == scope.libraryId
                is ExportScope.Directories -> {
                    val p = entity.parentPath.trimEnd('/', '\\')
                    p in normalizedParentDirs || normalizedParentDirs.any { dir ->
                        dir.isNotEmpty() && p.startsWith("$dir/")
                    }
                }
                is ExportScope.CustomAlbums -> {
                    if (resolvedAlbumIds.isEmpty()) false
                    else database.customAlbumDao().getMembershipsForFiles(listOf(entity.filePath))
                        .any { it.albumId in resolvedAlbumIds }
                }
            }

            suspend fun filterScopedPaths(paths: List<String>): Set<String> {
                if (paths.isEmpty()) return emptySet()
                val distinct = paths.distinct()
                if (scope == ExportScope.All) return distinct.toSet()
                val out = HashSet<String>()
                distinct.chunked(PAGE_SIZE).forEach { chunk ->
                    val entities = database.mediaDao().getByFilePathsLight(chunk)
                    for (e in entities) {
                        if (isPathInScope(e)) out += e.filePath
                    }
                }
                return out
            }

            ZipOutputStream(BufferedOutputStream(outputStream)).use { zip ->
                val libMeta = JSONObject().apply {
                    put("libraryId", libraryId)
                    put("alias", "LocalAlbum Portable Archive")
                    put("formatVersion", 1)
                    put("createdAtMs", nowMs)
                    put("scope", scopeName(scope))
                }
                totalBytesWritten += writeTextZipEntry(zip, ".localalbum/library.json", libMeta.toString(2))

                val originalsToStream = ArrayList<Pair<String, String>>() // filePath to originalEntryRel

                database.withTransaction {
                    // 1. media
                    val mediaWriter = ShardedZipTableWriter(zip, snapshotDir, "media", maxShardBytes) { allShards += it }
                    var afterMediaPath: String? = null
                    while (true) {
                        val page = database.mediaDao().getExportPageAfter(afterMediaPath, PAGE_SIZE)
                        if (page.isEmpty()) break
                        for (entity in page) {
                            if (!isPathInScope(entity)) continue
                            mediaWriter.writeLine(encodeMediaEntity(entity).toString())
                            mediaCount++
                            if (includeOriginals && !entity.isTrashed) {
                                val relOrig = originalArchivePath(entity)
                                originalsToStream += entity.filePath to relOrig
                            }
                        }
                        afterMediaPath = page.last().filePath
                        if (page.size < PAGE_SIZE) break
                    }
                    mediaWriter.finish()
                    totalBytesWritten += mediaWriter.totalBytes

                    // 2. custom_albums & custom_album_media
                    val albumWriter = ShardedZipTableWriter(zip, snapshotDir, "custom_albums", maxShardBytes) { allShards += it }
                    val albums = database.customAlbumDao().getAllAlbumsIncludingDeleted()
                    val albumUuidById = HashMap<Long, String>(albums.size)
                    for (album in albums) {
                        albumUuidById[album.albumId] = album.albumUuid.ifBlank { "alb-${album.albumId}" }
                    }
                    for (album in albums) {
                        if (scope is ExportScope.CustomAlbums && album.albumId !in resolvedAlbumIds) continue
                        val albumUuid = albumUuidById[album.albumId] ?: "alb-${album.albumId}"
                        albumWriter.writeLine(
                            JSONObject().apply {
                                put("albumId", album.albumId)
                                put("albumUuid", albumUuid)
                                album.parentId?.let { pid ->
                                    put("parentId", pid)
                                    albumUuidById[pid]?.let { pUuid -> put("parentUuid", pUuid) }
                                }
                                put("name", album.name)
                                album.coverPath?.let { put("coverPath", it) }
                                put("sortOrder", album.sortOrder)
                                put("createdAtMs", album.createdAtMs)
                                put("updatedAtMs", album.updatedAtMs)
                                put("isDeleted", album.isDeleted)
                            }.toString(),
                        )
                    }
                    albumWriter.finish()
                    totalBytesWritten += albumWriter.totalBytes

                    val albumMediaWriter = ShardedZipTableWriter(zip, snapshotDir, "custom_album_media", maxShardBytes) { allShards += it }
                    streamSqlTablePaged(
                        tableName = "custom_album_media",
                        whereClause = null,
                        filterRow = { row ->
                            val fp = row.optString("filePath", "")
                            val aid = row.optLong("albumId", -1L)
                            val albumMatch = scope !is ExportScope.CustomAlbums || aid in resolvedAlbumIds
                            val keep = albumMatch && fp.isNotEmpty() && fp in filterScopedPaths(listOf(fp))
                            if (keep && !row.has("albumUuid") && aid > 0L) {
                                row.put("albumUuid", albumUuidById[aid] ?: "alb-$aid")
                            }
                            keep
                        },
                        writer = albumMediaWriter,
                    )
                    albumMediaWriter.finish()
                    totalBytesWritten += albumMediaWriter.totalBytes

                    // 3. user_tags & media_tag_refs
                    val tagWriter = ShardedZipTableWriter(zip, snapshotDir, "user_tags", maxShardBytes) { allShards += it }
                    val tags = database.userTagDao().getAllTagsIncludingDeleted()
                    val tagUuidById = HashMap<Long, String>(tags.size)
                    for (tag in tags) {
                        tagUuidById[tag.tagId] = tag.tagUuid.ifBlank { "tag-${tag.tagId}" }
                    }
                    for (tag in tags) {
                        val tagUuid = tagUuidById[tag.tagId] ?: "tag-${tag.tagId}"
                        tagWriter.writeLine(
                            JSONObject().apply {
                                put("tagId", tag.tagId)
                                put("tagUuid", tagUuid)
                                put("name", tag.name)
                                put("normalizedName", tag.normalizedName)
                                tag.colorHex?.let { put("colorHex", it) }
                                put("pinned", tag.pinned)
                                put("createdAtMs", tag.createdAtMs)
                                put("updatedAtMs", tag.updatedAtMs)
                                put("isDeleted", tag.isDeleted)
                            }.toString(),
                        )
                    }
                    tagWriter.finish()
                    totalBytesWritten += tagWriter.totalBytes

                    val tagRefWriter = ShardedZipTableWriter(zip, snapshotDir, "media_tag_refs", maxShardBytes) { allShards += it }
                    streamSqlTablePaged(
                        tableName = "media_tag_refs",
                        whereClause = null,
                        filterRow = { row ->
                            val fp = row.optString("filePath", "")
                            val keep = fp.isNotEmpty() && fp in filterScopedPaths(listOf(fp))
                            if (keep && !row.has("tagUuid")) {
                                val tid = row.optLong("tagId", -1L)
                                if (tid > 0L) {
                                    row.put("tagUuid", tagUuidById[tid] ?: "tag-$tid")
                                }
                            }
                            keep
                        },
                        writer = tagRefWriter,
                    )
                    tagRefWriter.finish()
                    totalBytesWritten += tagRefWriter.totalBytes

                    // 4. deletion_tombstones
                    val tombstoneWriter = ShardedZipTableWriter(zip, snapshotDir, "deletion_tombstones", maxShardBytes) { allShards += it }
                    streamSqlTablePaged(
                        tableName = "deletion_tombstones",
                        whereClause = null,
                        filterRow = { row ->
                            if (scope == ExportScope.All) true
                            else {
                                val fp = row.optString("filePath", "")
                                fp in filterScopedPaths(listOf(fp))
                            }
                        },
                        writer = tombstoneWriter,
                    )
                    tombstoneWriter.finish()
                    totalBytesWritten += tombstoneWriter.totalBytes

                    if (!isLite) {
                        // 5. faces
                        val faceWriter = ShardedZipTableWriter(zip, snapshotDir, "faces", maxShardBytes) { allShards += it }
                        var afterFaceId = 0L
                        while (true) {
                            val page = database.faceDao().getPagedAfter(afterFaceId, PAGE_SIZE)
                            if (page.isEmpty()) break
                            val allowed = filterScopedPaths(page.map { it.filePath })
                            for (face in page) {
                                if (face.filePath !in allowed) continue
                                faceWriter.writeLine(
                                    JSONObject().apply {
                                        put("faceId", face.faceId)
                                        put("filePath", face.filePath)
                                        face.clusterId?.let { put("clusterId", it) }
                                        face.clusterUuid?.let { put("clusterUuid", it) }
                                        face.personName?.let { put("personName", it) }
                                        put("embedding", face.embedding)
                                        put("boxLeft", face.boxLeft.toDouble())
                                        put("boxTop", face.boxTop.toDouble())
                                        put("boxRight", face.boxRight.toDouble())
                                        put("boxBottom", face.boxBottom.toDouble())
                                        face.thumbnailPath?.let { put("thumbnailPath", it) }
                                        put("detectedAtMs", face.detectedAtMs)
                                        face.faceKey?.let { put("faceKey", it) }
                                    }.toString(),
                                )
                            }
                            afterFaceId = page.last().faceId
                            if (page.size < PAGE_SIZE) break
                        }
                        faceWriter.finish()
                        totalBytesWritten += faceWriter.totalBytes

                        // 6. media_embeddings (composite keyset across ALL semantic spaces)
                        val embWriter = ShardedZipTableWriter(zip, snapshotDir, "embeddings", maxShardBytes) { allShards += it }
                        var afterEmbPath: String? = null
                        var afterEmbSpace: String? = null
                        while (true) {
                            val page = database.embeddingDao().getPagedAfterComposite(afterEmbPath, afterEmbSpace, PAGE_SIZE)
                            if (page.isEmpty()) break
                            val allowed = filterScopedPaths(page.map { it.filePath })
                            for (emb in page) {
                                if (emb.filePath !in allowed) continue
                                spaces += emb.spaceId
                                embWriter.writeLine(encodeEmbedding(emb).toString())
                                embeddingCount++
                            }
                            val last = page.last()
                            afterEmbPath = last.filePath
                            afterEmbSpace = last.spaceId
                            if (page.size < PAGE_SIZE) break
                        }
                        embWriter.finish()
                        totalBytesWritten += embWriter.totalBytes

                        // 7. video_segment_embeddings
                        val segWriter = ShardedZipTableWriter(zip, snapshotDir, "video_segment_embeddings", maxShardBytes) { allShards += it }
                        streamSqlTablePaged(
                            tableName = "video_segment_embeddings",
                            whereClause = null,
                            filterRow = { row ->
                                val fp = row.optString("filePath", "")
                                val ok = fp.isNotEmpty() && fp in filterScopedPaths(listOf(fp))
                                if (ok) {
                                    row.optString("spaceId", "").trim().takeIf { it.isNotEmpty() }?.let { spaces += it }
                                }
                                ok
                            },
                            writer = segWriter,
                        )
                        segWriter.finish()
                        totalBytesWritten += segWriter.totalBytes

                        // 8. fts
                        val ftsWriter = ShardedZipTableWriter(zip, snapshotDir, "fts", maxShardBytes) { allShards += it }
                        var afterFtsPath: String? = null
                        while (true) {
                            val page = database.mediaDao().getFtsEntriesAfter(afterFtsPath, PAGE_SIZE)
                            if (page.isEmpty()) break
                            val allowed = filterScopedPaths(page.map { it.filePath })
                            for (fts in page) {
                                if (fts.filePath !in allowed) continue
                                ftsWriter.writeLine(
                                    JSONObject().apply {
                                        put("filePath", fts.filePath)
                                        put("fileName", fts.fileName)
                                        put("parentPath", fts.parentPath)
                                        fts.ocrText?.let { put("ocrText", it) }
                                        fts.make?.let { put("make", it) }
                                        fts.model?.let { put("model", it) }
                                    }.toString(),
                                )
                            }
                            afterFtsPath = page.last().filePath
                            if (page.size < PAGE_SIZE) break
                        }
                        ftsWriter.finish()
                        totalBytesWritten += ftsWriter.totalBytes

                        // 9. analysis_state, feature_store, face_cluster_meta, face_cluster_prototypes, face_cluster_tags
                        listOf(
                            "analysis_state" to true,
                            "feature_store" to true,
                            "face_cluster_meta" to false,
                            "face_cluster_prototypes" to false,
                            "face_cluster_tags" to false,
                        ).forEach { (tbl, filterByPath) ->
                            val writer = ShardedZipTableWriter(zip, snapshotDir, tbl, maxShardBytes) { allShards += it }
                            streamSqlTablePaged(
                                tableName = tbl,
                                whereClause = null,
                                filterRow = { row ->
                                    if (!filterByPath || scope == ExportScope.All) true
                                    else {
                                        val fp = row.optString("filePath", "")
                                        fp.isNotEmpty() && fp in filterScopedPaths(listOf(fp))
                                    }
                                },
                                writer = writer,
                            )
                            writer.finish()
                            totalBytesWritten += writer.totalBytes
                        }
                    }
                }

                // Optional streaming copy of original media files (no whole-file RAM buffering)
                if (includeOriginals && originalsToStream.isNotEmpty()) {
                    val buf = ByteArray(STREAM_COPY_BUFFER_BYTES)
                    for ((sourcePath, archiveRel) in originalsToStream) {
                        val streamResult = runCatching {
                            val input = if (MediaLocator.isExternalPath(sourcePath)) {
                                val (backend, rel) = storageBackendRegistry?.getForExternalPath(sourcePath)
                                    ?: return@runCatching false
                                backend.openInputStream(rel)
                            } else {
                                val f = File(sourcePath)
                                if (!f.isFile) return@runCatching false
                                FileInputStream(f)
                            }
                            input.use { inp ->
                                zip.putNextEntry(ZipEntry(archiveRel))
                                try {
                                    while (true) {
                                        val n = inp.read(buf)
                                        if (n < 0) break
                                        zip.write(buf, 0, n)
                                        totalBytesWritten += n
                                    }
                                } finally {
                                    zip.closeEntry()
                                }
                            }
                            true
                        }.getOrDefault(false)
                        if (streamResult) originalsCount++
                    }
                }

                // Final manifest pointer
                val manifest = JSONObject().apply {
                    put("libraryId", libraryId)
                    put("snapshotVersion", snapshotVersion)
                    put("snapshotDir", snapshotDir)
                    put("createdAtMs", nowMs)
                    put("formatVersion", 1)
                    put("mediaCount", mediaCount)
                    put("spaces", JSONArray(spaces.toList()))
                    put("shards", JSONArray().apply {
                        for (shard in allShards) {
                            put(
                                JSONObject().apply {
                                    put("name", shard.name)
                                    put("relPath", shard.relPath)
                                    put("sha256", shard.sha256)
                                    put("byteSize", shard.byteSize)
                                    put("recordCount", shard.recordCount)
                                },
                            )
                        }
                    })
                    put("compactedPatches", JSONArray())
                    put("compactedDeltaOffsets", JSONObject())
                }
                totalBytesWritten += writeTextZipEntry(
                    zip,
                    VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
                    manifest.toString(2),
                )
            }

            PortableExportResult(
                success = true,
                mediaCount = mediaCount,
                embeddingCount = embeddingCount,
                shardCount = allShards.size,
                originalsCount = originalsCount,
                totalBytesWritten = totalBytesWritten,
            )
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            PortableExportResult(
                success = false,
                errorMessage = t.message ?: t::class.java.simpleName,
            )
        }
    }

    private suspend fun expandAlbumSubtrees(rootIds: Set<Long>): Set<Long> {
        if (rootIds.isEmpty()) return emptySet()
        val all = database.customAlbumDao().getAllAlbums()
        val out = LinkedHashSet<Long>()
        for (id in rootIds) {
            out += com.renyxin.localalbum.core.model.CustomAlbumTreeBuilder.collectSubtreeIds(id, all)
        }
        return out
    }

    private suspend fun streamSqlTablePaged(
        tableName: String,
        whereClause: String?,
        filterRow: suspend (JSONObject) -> Boolean,
        writer: ShardedZipTableWriter,
    ) {
        val db = database.openHelper.readableDatabase
        var afterRowId = Long.MIN_VALUE
        while (true) {
            val where = listOfNotNull(whereClause, "rowid > ?").joinToString(" AND ")
            val sql = "SELECT rowid AS __export_rowid, * FROM $tableName WHERE $where ORDER BY rowid ASC LIMIT $PAGE_SIZE"
            val rows = ArrayList<JSONObject>(PAGE_SIZE)
            db.query(sql, arrayOf(afterRowId)).use { cursor ->
                val rowIdCol = cursor.getColumnIndexOrThrow("__export_rowid")
                while (cursor.moveToNext()) {
                    val obj = JSONObject()
                    for (idx in 0 until cursor.columnCount) {
                        val col = cursor.getColumnName(idx)
                        if (col == "__export_rowid") continue
                        when (cursor.getType(idx)) {
                            Cursor.FIELD_TYPE_NULL -> obj.put(col, JSONObject.NULL)
                            Cursor.FIELD_TYPE_INTEGER -> obj.put(col, cursor.getLong(idx))
                            Cursor.FIELD_TYPE_FLOAT -> obj.put(col, cursor.getDouble(idx))
                            Cursor.FIELD_TYPE_BLOB -> obj.put(
                                col,
                                Base64.getEncoder().encodeToString(cursor.getBlob(idx)),
                            )
                            else -> obj.put(col, cursor.getString(idx))
                        }
                    }
                    afterRowId = cursor.getLong(rowIdCol)
                    rows += obj
                }
            }
            if (rows.isEmpty()) break
            for (row in rows) {
                if (filterRow(row)) {
                    writer.writeLine(row.toString())
                }
            }
            if (rows.size < PAGE_SIZE) break
        }
    }

    private fun encodeMediaEntity(entity: MediaEntity): JSONObject = JSONObject().apply {
        put("filePath", entity.filePath)
        put("fileName", entity.fileName)
        put("mediaType", entity.mediaType.name)
        put("capturedAtMs", entity.capturedAtMs)
        put("modifiedAtMs", entity.modifiedAtMs)
        put("indexedAtMs", entity.indexedAtMs)
        put("parentPath", entity.parentPath)
        put("fileSize", entity.fileSize)
        put("isFavorite", entity.isFavorite)
        put("isTrashed", entity.isTrashed)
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
        entity.fingerprintHead?.let { put("fingerprintHead", it) }
        put("perceptualHash", entity.perceptualHash)
        put("deletedAtMs", entity.deletedAtMs)
        put("isCorrupted", entity.isCorrupted)
        entity.libraryId?.let { put("libraryId", it) }
        entity.relativePath?.let { put("relativePath", it) }
        entity.mediaKey?.let { put("mediaKey", it) }
        put("syncTier", entity.syncTier)
        entity.contentFingerprint?.let { put("contentFingerprint", it) }
        if (!isLite) {
            entity.sceneType?.let { put("sceneType", it) }
            entity.ocrText?.let { put("ocrText", it) }
            put("qualityScore", entity.qualityScore.toDouble())
            entity.faceClusterId?.let { put("faceClusterId", it) }
            entity.mediaDomain?.let { put("mediaDomain", it) }
            entity.aiLabels?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.let { labels ->
                if (labels.isNotEmpty()) put("aiLabels", JSONArray(labels))
            }
            entity.aigcPrompt?.let { put("aigcPrompt", it) }
            entity.aigcModel?.let { put("aigcModel", it) }
        }
    }

    private fun encodeEmbedding(emb: MediaEmbedding): JSONObject = JSONObject().apply {
        put("filePath", emb.filePath)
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
        put("syncTier", emb.syncTier)
        emb.mediaKey?.let { put("mediaKey", it) }
        val blob = emb.embeddingBlob
        if (blob != null && blob.isNotEmpty()) {
            put("embeddingB64", Base64.getEncoder().encodeToString(blob))
        }
        if (emb.embedding.isNotEmpty()) {
            put("embedding", emb.embedding)
        }
    }

    private fun writeTextZipEntry(zip: ZipOutputStream, entryPath: String, content: String): Long {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        zip.putNextEntry(ZipEntry(entryPath))
        zip.write(bytes)
        zip.closeEntry()
        return bytes.size.toLong()
    }

    private fun originalArchivePath(entity: MediaEntity): String {
        val extParts = MediaLocator.parseExternalPath(entity.filePath)
        val raw = when {
            extParts != null -> "${extParts.libraryId}/${extParts.relativePath}"
            !entity.relativePath.isNullOrBlank() -> entity.relativePath
            else -> entity.filePath.trimStart('/')
        }
        val clean = raw.replace('\\', '/').split('/')
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/")
        return "originals/${clean.ifEmpty { entity.fileName }}"
    }

    private fun scopeName(scope: ExportScope): String = when (scope) {
        ExportScope.All -> "ALL"
        is ExportScope.Directories -> "DIRECTORIES"
        is ExportScope.CustomAlbums -> "CUSTOM_ALBUMS"
        is ExportScope.Volume -> "VOLUME:${scope.libraryId}"
    }

    companion object {
        const val DEFAULT_MAX_SHARD_BYTES = 64L * 1024L * 1024L
        const val HARD_MAX_SHARD_BYTES = 128L * 1024L * 1024L
        private const val PAGE_SIZE = 500
        private const val STREAM_COPY_BUFFER_BYTES = 64 * 1024
    }
}
