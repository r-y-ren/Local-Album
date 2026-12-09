package com.renyxin.localalbum.e2e.harness

import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.portable.VolumeMountMonitor
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.storage.MediaLocator
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Deterministic builder for complete `.localalbum/` portable library trees on [FakeStorageBackend].
 */
object PortableLibraryFixtures {

    data class MediaSeed(
        val relPath: String,
        val bytes: ByteArray = minimalPngBytes(),
        val mediaType: String = "IMAGE",
        val capturedAtMs: Long = 1_700_000_000_000L,
        val modifiedAtMs: Long = capturedAtMs,
        val durationMs: Long = 0L,
        val syncTier: String = "PC_HIGH",
        val ocrText: String? = null,
        val aiLabels: List<String> = emptyList(),
        val sceneType: String? = null,
        val mediaDomain: String? = "photo",
        val qualityScore: Float = 0.85f,
        val faceClusterId: String? = null,
        val isFavorite: Boolean = false,
        val isTrashed: Boolean = false,
        val deletedAtMs: Long? = null,
        val withGridAndPreviewThumbs: Boolean = true,
    ) {
        val fingerprintHead: String by lazy { MediaLocator.computeFingerprintHead(bytes.inputStream()) }

        fun mediaKey(libraryId: String): String =
            MediaLocator.computeMediaKey(
                libraryId = libraryId,
                relativePath = MediaLocator.normalizeRelativePath(relPath),
                fileSize = bytes.size.toLong(),
                fingerprintHead = fingerprintHead,
            )

        fun extPath(libraryId: String): String =
            MediaLocator.toExternalPath(libraryId, relPath)
    }

    data class FaceSeed(
        val mediaRelPath: String,
        val clusterId: String,
        val clusterUuid: String = "clu-$clusterId",
        val personName: String? = null,
        val status: String = "ACTIVE",
        val identityTags: List<String> = emptyList(),
        val boxLeft: Float = 0.15f,
        val boxTop: Float = 0.15f,
        val boxRight: Float = 0.55f,
        val boxBottom: Float = 0.55f,
        val embedding: FloatArray = floatArrayOf(1f, 0f, 0f, 0f),
        val syncTier: String = "PC_HIGH",
        val withFaceThumb: Boolean = true,
        val faceKeyOverride: String? = null,
    )

    data class EmbeddingSeed(
        val mediaRelPath: String,
        val spaceId: String,
        val vector: FloatArray,
        val providerId: String = "pc_scanner",
        val modelId: String = "siglip2-base",
        val modelVersion: Int = 1,
        val syncTier: String = "PC_HIGH",
        val quantized: Boolean = true,
    )

    data class VideoSegmentSeed(
        val mediaRelPath: String,
        val spaceId: String,
        val segmentIndex: Int,
        val startMs: Long,
        val endMs: Long,
        val vector: FloatArray,
        val modelVersion: Int = 1,
        val syncTier: String = "PC_HIGH",
        val quantized: Boolean = true,
    )

    data class FeatureStoreSeed(
        val mediaRelPath: String,
        val pluginId: String = "video:timeline_markers",
        val featureType: String = "timeline_markers",
        val dataJson: String,
        val schemaJson: String = """{"type":"timeline_markers","version":1}""",
        val modelVersion: Int = 1,
    )

    data class AlbumSeed(
        val albumUuid: String,
        val name: String,
        val parentUuid: String? = null,
        val coverRelPath: String? = null,
        val sortOrder: Int = 0,
        val createdAtMs: Long = 1_000L,
        val updatedAtMs: Long = 1_000L,
        val isDeleted: Boolean = false,
        val memberRelPaths: List<String> = emptyList(),
    )

    data class TagSeed(
        val tagUuid: String,
        val name: String,
        val normalizedName: String = name.trim().lowercase(Locale.ROOT),
        val colorHex: String? = null,
        val pinned: Boolean = false,
        val createdAtMs: Long = 1_000L,
        val updatedAtMs: Long = 1_000L,
        val isDeleted: Boolean = false,
        val taggedRelPaths: List<String> = emptyList(),
    )

    data class BuiltLibraryFixture(
        val libraryId: String,
        val snapshotVersion: String,
        val mediaKeysByRelPath: Map<String, String>,
        val faceKeysByMediaRelPath: Map<String, List<String>>,
        val shardPaths: List<String>,
    )

    fun writeLibraryJson(
        backend: FakeStorageBackend,
        libraryId: String = backend.libraryId,
        alias: String = libraryId,
        formatVersion: Int = 1,
        createdAtMs: Long = 1_000L,
    ) {
        val payload = JSONObject().apply {
            put("libraryId", libraryId)
            put("alias", alias)
            put("formatVersion", formatVersion)
            put("createdAtMs", createdAtMs)
        }
        backend.putText(PortableLibraryProbe.LIBRARY_JSON_REL, payload.toString(2))
    }

    fun writeScanLease(
        backend: FakeStorageBackend,
        ownerDeviceId: String = "pc-workstation-1",
        ownerName: String = "Desktop-PC",
        mode: String = "INCREMENTAL",
        progress: Float = 0.5f,
        heartbeatAtMs: Long = System.currentTimeMillis(),
        leaseExpiresAtMs: Long = heartbeatAtMs + 60_000L,
        currentStage: String = "semantic",
        processedCount: Int = 5,
        totalCount: Int = 10,
    ) {
        val payload = JSONObject().apply {
            put("ownerDeviceId", ownerDeviceId)
            put("ownerName", ownerName)
            put("mode", mode)
            put("progress", progress.toDouble())
            put("heartbeatAtMs", heartbeatAtMs)
            put("leaseExpiresAtMs", leaseExpiresAtMs)
            put("currentStage", currentStage)
            put("processedCount", processedCount)
            put("totalCount", totalCount)
        }
        backend.putText(PortableLibraryProbe.SCAN_LEASE_JSON_REL, payload.toString(2))
    }

    fun clearScanLease(backend: FakeStorageBackend) {
        backend.delete(PortableLibraryProbe.SCAN_LEASE_JSON_REL)
    }

    fun writePatchZip(
        backend: FakeStorageBackend,
        patchFilename: String,
        tables: Map<String, List<JSONObject>>,
        createdAtMs: Long = 2_000L,
    ): String {
        val normalizedFilename = patchFilename.substringAfterLast('/')
        val relPath = "${VolumeMountMonitor.PATCHES_DIR_REL}/$normalizedFilename"
        val entries = LinkedHashMap<String, ByteArray>()
        entries["manifest.json"] = JSONObject().apply {
            put("createdAtMs", createdAtMs)
            put("libraryId", backend.libraryId)
        }.toString().toByteArray(StandardCharsets.UTF_8)
        for ((tableName, rows) in tables) {
            val ndjson = rows.joinToString("") { it.toString() + "\n" }
                .toByteArray(StandardCharsets.UTF_8)
            entries["$tableName.ndjson"] = ndjson
        }
        backend.putBytes(relPath, buildZipBytes(entries))
        return relPath
    }

    fun writeDeviceDeltas(
        backend: FakeStorageBackend,
        deviceId: String,
        ops: List<PortableDeltaCodec.DeltaOp>,
    ): String {
        val relPath = "${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson"
        val ndjson = ops.joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" }
        backend.putText(relPath, ndjson)
        return relPath
    }

    fun appendDeviceDeltas(
        backend: FakeStorageBackend,
        deviceId: String,
        ops: List<PortableDeltaCodec.DeltaOp>,
    ): String {
        val relPath = "${VolumeMountMonitor.DELTAS_DIR_REL}/$deviceId.ndjson"
        val prev = backend.getText(relPath).orEmpty()
        val addition = ops.joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" }
        backend.putText(relPath, prev + addition)
        return relPath
    }

    /**
     * Populates `.localalbum/` with `library.json`, media files + `thumbs/{grid,preview,faces}/...`,
     * sharded snapshot NDJSONs, and `snapshots/manifest.current.json` with verified `sha256` & `byteSize`.
     */
    fun populateLibrary(
        backend: FakeStorageBackend,
        alias: String = backend.libraryId,
        snapshotVersion: String = "v_${System.currentTimeMillis()}_0001",
        createdAtMs: Long = 1_000L,
        media: List<MediaSeed> = emptyList(),
        faces: List<FaceSeed> = emptyList(),
        embeddings: List<EmbeddingSeed> = emptyList(),
        videoSegments: List<VideoSegmentSeed> = emptyList(),
        featureStore: List<FeatureStoreSeed> = emptyList(),
        albums: List<AlbumSeed> = emptyList(),
        tags: List<TagSeed> = emptyList(),
        compactedPatches: List<String> = emptyList(),
        compactedDeltaOffsets: Map<String, Long> = emptyMap(),
        maxShardBytes: Long = 64L * 1024L * 1024L,
    ): BuiltLibraryFixture {
        val libraryId = backend.libraryId
        writeLibraryJson(backend = backend, libraryId = libraryId, alias = alias, createdAtMs = createdAtMs)

        val mediaKeys = LinkedHashMap<String, String>()
        val mediaRows = ArrayList<JSONObject>(media.size)
        for (m in media) {
            val normRel = MediaLocator.normalizeRelativePath(m.relPath)
            val extPath = MediaLocator.toExternalPath(libraryId, normRel)
            val mk = m.mediaKey(libraryId)
            mediaKeys[normRel] = mk
            backend.putBytes(normRel, m.bytes, modifiedAtMs = m.modifiedAtMs)
            if (m.withGridAndPreviewThumbs) {
                backend.putBytes(MediaLocator.thumbRelPath("grid", mk), minimalPngBytes())
                backend.putBytes(MediaLocator.thumbRelPath("preview", mk), minimalPngBytes())
            }
            mediaRows += JSONObject().apply {
                put("filePath", extPath)
                put("relativePath", normRel)
                put("fileName", normRel.substringAfterLast('/'))
                put("mediaType", m.mediaType)
                put("mediaKey", mk)
                put("fileSize", m.bytes.size.toLong())
                put("fingerprintHead", m.fingerprintHead)
                put("capturedAtMs", m.capturedAtMs)
                put("modifiedAtMs", m.modifiedAtMs)
                put("durationMs", m.durationMs)
                put("syncTier", m.syncTier)
                put("isFavorite", m.isFavorite)
                put("isTrashed", m.isTrashed)
                if (m.deletedAtMs != null) put("deletedAtMs", m.deletedAtMs)
                if (!m.ocrText.isNullOrBlank()) put("ocrText", m.ocrText)
                if (m.aiLabels.isNotEmpty()) put("aiLabels", JSONArray(m.aiLabels))
                if (!m.sceneType.isNullOrBlank()) put("sceneType", m.sceneType)
                if (!m.mediaDomain.isNullOrBlank()) put("mediaDomain", m.mediaDomain)
                put("qualityScore", m.qualityScore.toDouble())
                val resolvedClusterId = m.faceClusterId
                    ?: faces.firstOrNull { MediaLocator.normalizeRelativePath(it.mediaRelPath) == normRel }?.clusterId
                if (!resolvedClusterId.isNullOrBlank()) put("faceClusterId", resolvedClusterId)
            }
        }

        val faceKeysByRel = LinkedHashMap<String, MutableList<String>>()
        val faceRows = ArrayList<JSONObject>(faces.size)
        val clusterMetaById = LinkedHashMap<String, FaceSeed>()
        val clusterTagRows = ArrayList<JSONObject>()
        val seenClusterTags = LinkedHashSet<Pair<String, String>>()

        for (f in faces) {
            val normRel = MediaLocator.normalizeRelativePath(f.mediaRelPath)
            val extPath = MediaLocator.toExternalPath(libraryId, normRel)
            val mk = mediaKeys[normRel] ?: MediaLocator.computeMediaKey(
                libraryId = libraryId,
                relativePath = normRel,
                fileSize = 0L,
                fingerprintHead = "0".repeat(64),
            )
            val fk = f.faceKeyOverride ?: MediaLocator.computeFaceKey(
                mediaKey = mk,
                boxLeft = f.boxLeft,
                boxTop = f.boxTop,
                boxRight = f.boxRight,
                boxBottom = f.boxBottom,
            )
            faceKeysByRel.getOrPut(normRel) { mutableListOf() }.add(fk)
            if (f.withFaceThumb) {
                backend.putBytes(MediaLocator.thumbRelPath("faces", fk), minimalPngBytes())
            }
            clusterMetaById.putIfAbsent(f.clusterId, f)
            for (tag in f.identityTags) {
                val normTag = tag.trim().lowercase(Locale.ROOT)
                if (normTag.isNotEmpty() && seenClusterTags.add(f.clusterUuid to normTag)) {
                    clusterTagRows += JSONObject().apply {
                        put("clusterUuid", f.clusterUuid)
                        put("normalizedTag", normTag)
                        put("tagName", tag.trim())
                        put("createdAtMs", createdAtMs)
                        put("updatedAtMs", createdAtMs)
                        put("isDeleted", false)
                    }
                }
            }
            faceRows += JSONObject().apply {
                put("filePath", extPath)
                put("faceKey", fk)
                put("clusterId", f.clusterId)
                put("clusterUuid", f.clusterUuid)
                if (!f.personName.isNullOrBlank()) put("personName", f.personName)
                put("boxLeft", f.boxLeft.toDouble())
                put("boxTop", f.boxTop.toDouble())
                put("boxRight", f.boxRight.toDouble())
                put("boxBottom", f.boxBottom.toDouble())
                put("embedding", JSONArray(f.embedding.map { it.toDouble() }))
                put("syncTier", f.syncTier)
            }
        }

        val clusterMetaRows = clusterMetaById.values.map { f ->
            JSONObject().apply {
                put("clusterId", f.clusterId)
                put("clusterUuid", f.clusterUuid)
                if (!f.personName.isNullOrBlank()) put("personName", f.personName)
                put("status", f.status)
                put("createdAtMs", createdAtMs)
                put("updatedAtMs", createdAtMs)
            }
        }

        val spaces = LinkedHashSet<String>()
        val embRows = embeddings.map { e ->
            val normRel = MediaLocator.normalizeRelativePath(e.mediaRelPath)
            val extPath = MediaLocator.toExternalPath(libraryId, normRel)
            spaces += e.spaceId
            val blob = if (e.quantized) EmbeddingCodec.encodeQuantized(e.vector) else EmbeddingCodec.encode(e.vector)
            JSONObject().apply {
                put("filePath", extPath)
                mediaKeys[normRel]?.let { put("mediaKey", it) }
                put("spaceId", e.spaceId)
                put("providerId", e.providerId)
                put("modelId", e.modelId)
                put("modelVersion", e.modelVersion)
                put("dimension", e.vector.size)
                put("codecId", if (e.quantized) EmbeddingCodec.CODEC_ID_SQ8 else "float32-le")
                put("formatVersion", 1)
                put("embeddingB64", Base64.getEncoder().encodeToString(blob))
                put("syncTier", e.syncTier)
            }
        }

        val videoSegRows = videoSegments.map { seg ->
            val normRel = MediaLocator.normalizeRelativePath(seg.mediaRelPath)
            val extPath = MediaLocator.toExternalPath(libraryId, normRel)
            spaces += seg.spaceId
            val blob = if (seg.quantized) EmbeddingCodec.encodeQuantized(seg.vector) else EmbeddingCodec.encode(seg.vector)
            JSONObject().apply {
                put("filePath", extPath)
                put("spaceId", seg.spaceId)
                put("segmentIndex", seg.segmentIndex)
                put("startMs", seg.startMs)
                put("endMs", seg.endMs)
                put("dimension", seg.vector.size)
                put("codecId", if (seg.quantized) EmbeddingCodec.CODEC_ID_SQ8 else "float32-le")
                put("formatVersion", 1)
                put("modelVersion", seg.modelVersion)
                put("embeddingB64", Base64.getEncoder().encodeToString(blob))
                put("syncTier", seg.syncTier)
            }
        }

        val featureRows = featureStore.map { fs ->
            val normRel = MediaLocator.normalizeRelativePath(fs.mediaRelPath)
            val extPath = MediaLocator.toExternalPath(libraryId, normRel)
            JSONObject().apply {
                put("filePath", extPath)
                put("pluginId", fs.pluginId)
                put("featureType", fs.featureType)
                put("dataJson", fs.dataJson)
                put("schemaJson", fs.schemaJson)
                put("modelVersion", fs.modelVersion)
            }
        }

        val albumRows = ArrayList<JSONObject>(albums.size)
        val albumMemberRows = ArrayList<JSONObject>()
        for (a in albums) {
            albumRows += JSONObject().apply {
                put("albumUuid", a.albumUuid)
                put("name", a.name)
                if (a.parentUuid != null) put("parentUuid", a.parentUuid)
                if (a.coverRelPath != null) {
                    put("coverPath", MediaLocator.toExternalPath(libraryId, a.coverRelPath))
                }
                put("sortOrder", a.sortOrder)
                put("createdAtMs", a.createdAtMs)
                put("updatedAtMs", a.updatedAtMs)
                put("isDeleted", a.isDeleted)
            }
            for (rel in a.memberRelPaths) {
                val normRel = MediaLocator.normalizeRelativePath(rel)
                albumMemberRows += JSONObject().apply {
                    put("albumUuid", a.albumUuid)
                    put("filePath", MediaLocator.toExternalPath(libraryId, normRel))
                    mediaKeys[normRel]?.let { put("mediaKey", it) }
                    put("addedAtMs", a.updatedAtMs)
                }
            }
        }

        val tagRows = ArrayList<JSONObject>(tags.size)
        val tagRefRows = ArrayList<JSONObject>()
        for (t in tags) {
            tagRows += JSONObject().apply {
                put("tagUuid", t.tagUuid)
                put("name", t.name)
                put("normalizedName", t.normalizedName)
                if (t.colorHex != null) put("colorHex", t.colorHex)
                put("pinned", t.pinned)
                put("createdAtMs", t.createdAtMs)
                put("updatedAtMs", t.updatedAtMs)
                put("isDeleted", t.isDeleted)
            }
            for (rel in t.taggedRelPaths) {
                val normRel = MediaLocator.normalizeRelativePath(rel)
                tagRefRows += JSONObject().apply {
                    put("tagUuid", t.tagUuid)
                    put("filePath", MediaLocator.toExternalPath(libraryId, normRel))
                    mediaKeys[normRel]?.let { put("mediaKey", it) }
                    put("createdAtMs", t.updatedAtMs)
                }
            }
        }

        val tables = linkedMapOf<String, List<JSONObject>>()
        if (mediaRows.isNotEmpty()) tables["media"] = mediaRows
        if (albumRows.isNotEmpty()) tables["custom_albums"] = albumRows
        if (albumMemberRows.isNotEmpty()) tables["custom_album_media"] = albumMemberRows
        if (tagRows.isNotEmpty()) tables["user_tags"] = tagRows
        if (tagRefRows.isNotEmpty()) tables["media_tag_refs"] = tagRefRows
        if (faceRows.isNotEmpty()) tables["faces"] = faceRows
        if (clusterMetaRows.isNotEmpty()) tables["face_cluster_meta"] = clusterMetaRows
        if (clusterTagRows.isNotEmpty()) tables["face_cluster_tags"] = clusterTagRows
        if (embRows.isNotEmpty()) tables["embeddings"] = embRows
        if (videoSegRows.isNotEmpty()) tables["video_segment_embeddings"] = videoSegRows
        if (featureRows.isNotEmpty()) tables["feature_store"] = featureRows

        val shardPaths = writeSnapshot(
            backend = backend,
            snapshotVersion = snapshotVersion,
            tables = tables,
            createdAtMs = createdAtMs,
            spaces = spaces.toList(),
            mediaCount = media.size,
            compactedPatches = compactedPatches,
            compactedDeltaOffsets = compactedDeltaOffsets,
            maxShardBytes = maxShardBytes,
        )

        return BuiltLibraryFixture(
            libraryId = libraryId,
            snapshotVersion = snapshotVersion,
            mediaKeysByRelPath = mediaKeys,
            faceKeysByMediaRelPath = faceKeysByRel,
            shardPaths = shardPaths,
        )
    }

    /**
     * Writes sharded NDJSON files under `.localalbum/snapshots/<snapshotVersion>/` and commits
     * `.localalbum/snapshots/manifest.current.json` with valid `sha256` and `byteSize`.
     *
     * Table key aliases `"albums"` -> `"custom_albums"` and `"tags"` -> `"user_tags"` are normalized.
     */
    fun writeSnapshot(
        backend: FakeStorageBackend,
        snapshotVersion: String,
        tables: Map<String, List<JSONObject>>,
        createdAtMs: Long = 1_000L,
        spaces: List<String> = emptyList(),
        mediaCount: Int? = null,
        compactedPatches: List<String> = emptyList(),
        compactedDeltaOffsets: Map<String, Long> = emptyMap(),
        maxShardBytes: Long = 64L * 1024L * 1024L,
    ): List<String> {
        val snapshotDir = ".localalbum/snapshots/$snapshotVersion"
        val shardEntries = JSONArray()
        val shardPaths = ArrayList<String>()

        for ((rawName, rows) in tables) {
            val tableName = when (rawName) {
                "albums" -> "custom_albums"
                "tags" -> "user_tags"
                else -> rawName
            }
            if (rows.isEmpty()) continue
            val chunks = chunkRowsByMaxBytes(rows, maxShardBytes)
            chunks.forEachIndexed { idx, chunkRows ->
                val relPath = if (chunks.size == 1) {
                    "$snapshotDir/$tableName.ndjson"
                } else {
                    "$snapshotDir/${tableName}_%03d.ndjson".format(Locale.ROOT, idx + 1)
                }
                val bytes = chunkRows.joinToString("") { it.toString() + "\n" }
                    .toByteArray(StandardCharsets.UTF_8)
                backend.putBytes(relPath, bytes, modifiedAtMs = createdAtMs)
                shardPaths += relPath
                shardEntries.put(
                    JSONObject().apply {
                        put("name", tableName)
                        put("relPath", relPath)
                        put("sha256", sha256Hex(bytes))
                        put("byteSize", bytes.size.toLong())
                        put("recordCount", chunkRows.size)
                    },
                )
            }
        }

        val resolvedMediaCount = mediaCount ?: tables["media"]?.size ?: 0
        val manifest = JSONObject().apply {
            put("libraryId", backend.libraryId)
            put("snapshotVersion", snapshotVersion)
            put("snapshotDir", snapshotDir)
            put("createdAtMs", createdAtMs)
            put("mediaCount", resolvedMediaCount)
            put("spaces", JSONArray(spaces))
            put("shards", shardEntries)
            if (compactedPatches.isNotEmpty()) {
                put("compactedPatches", JSONArray(compactedPatches))
            }
            if (compactedDeltaOffsets.isNotEmpty()) {
                put("compactedDeltaOffsets", JSONObject(compactedDeltaOffsets))
            }
        }
        backend.putText(VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL, manifest.toString(2), modifiedAtMs = createdAtMs)
        return shardPaths
    }

    fun minimalPngBytes(): ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
    )

    private fun chunkRowsByMaxBytes(
        rows: List<JSONObject>,
        maxShardBytes: Long,
    ): List<List<JSONObject>> {
        if (maxShardBytes <= 0L) return listOf(rows)
        val out = ArrayList<List<JSONObject>>()
        var current = ArrayList<JSONObject>()
        var currentBytes = 0L
        for (row in rows) {
            val rowBytes = (row.toString() + "\n").toByteArray(StandardCharsets.UTF_8).size.toLong()
            if (current.isNotEmpty() && currentBytes + rowBytes > maxShardBytes) {
                out += current
                current = ArrayList()
                currentBytes = 0L
            }
            current += row
            currentBytes += rowBytes
        }
        if (current.isNotEmpty()) {
            out += current
        }
        return out
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }
}
