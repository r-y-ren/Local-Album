package com.renyxin.localalbum.data.repo

import androidx.room.withTransaction
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailCacheEntryEntity
import java.io.File
import java.nio.file.Files
import java.util.Locale

/**
 * Room 级媒体关联一致性唯一入口。
 *
 * Repository、扫描孤儿与删除重试都复用本服务，禁止直接删除 media_items。
 * 全局 generation/meta 表不会因单路径删除；仅清理成员并将受影响结果标为失效。
 */
class MediaDeletionCoordinator(
    private val database: AppDatabase,
    private val profileId: String,
    private val faceThumbDir: File? = null,
    private val deleteFaceThumbFile: (File) -> Boolean = { it.delete() },
) {
    companion object {
        const val CHUNK_SIZE = 300
        private val FACE_THUMB_NAME_REGEX = Regex("^face_[0-9a-f]{16}_\\d+\\.(?:jpg|jpeg|webp|png)$")
        private val FORBIDDEN_EXTERNAL_PREFIXES = listOf("/storage/", "/sdcard/", "/mnt/")

        /**
         * 校验人脸裁剪头像路径是否可安全物理删除：
         * 严格拒绝原图路径、符号链接、路径穿越、共享外部存储目录及非 `face_<16hex>_<idx>.<ext>` 文件名。
         */
        internal fun isSafeDeletableFaceThumb(
            thumbPath: String?,
            faceFilePath: String,
            allowedFaceThumbDir: File? = null,
        ): Boolean {
            if (thumbPath.isNullOrBlank()) return false
            if (thumbPath == faceFilePath) return false
            if (thumbPath.split('/', '\\').any { it == ".." }) return false

            val file = File(thumbPath)
            if (!file.isAbsolute) return false
            if (!FACE_THUMB_NAME_REGEX.matches(file.name)) return false
            if (runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)) return false

            val canonicalThumb = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
            if (!FACE_THUMB_NAME_REGEX.matches(canonicalThumb.name)) return false
            if (faceFilePath.isNotBlank()) {
                val canonicalFace = runCatching { File(faceFilePath).canonicalFile }.getOrNull()
                if (canonicalFace != null && canonicalThumb.path == canonicalFace.path) return false
            }

            val rawLower = thumbPath.lowercase(Locale.ROOT)
            val canonicalLower = canonicalThumb.path.lowercase(Locale.ROOT)
            if (FORBIDDEN_EXTERNAL_PREFIXES.any { prefix ->
                    rawLower.startsWith(prefix) || canonicalLower.startsWith(prefix)
                }
            ) {
                return false
            }

            if (allowedFaceThumbDir != null) {
                val canonicalAllowed = runCatching { allowedFaceThumbDir.canonicalFile }
                    .getOrElse { allowedFaceThumbDir.absoluteFile }
                val canonicalParent = canonicalThumb.parentFile ?: return false
                val rawParentCanonical = runCatching { file.parentFile?.canonicalFile }.getOrNull()
                    ?: return false
                return canonicalParent.path == canonicalAllowed.path &&
                    rawParentCanonical.path == canonicalAllowed.path
            }

            val rawParent = file.parentFile ?: return false
            val canonicalParent = canonicalThumb.parentFile ?: return false
            return rawParent.name == "face_thumbs" &&
                rawParent.parentFile?.name == "cache" &&
                canonicalParent.name == "face_thumbs" &&
                canonicalParent.parentFile?.name == "cache"
        }
    }

    private data class PreparedChunk(
        val paths: List<String>,
        val removableCacheEntries: List<ThumbnailCacheEntryEntity>,
    )

    private data class MigratedCover(
        val albumId: Long,
        val newCoverPath: String,
        val updatedAtMs: Long,
    )

    private data class UserOrgSnapshot(
        val members: List<CustomAlbumMediaEntity>,
        val tagRefs: List<MediaTagRefEntity>,
        val covers: List<MigratedCover>,
    )

    /**
     * Canonical scan cleanup preserves the currently published home read model by default.
     * Explicit user deletion opts into removing the same paths from that read model atomically.
     */
    suspend fun purge(
        paths: Collection<String>,
        removeFromHomeSnapshot: Boolean = false,
    ) {
        prepare(paths, preservePublishedGrid = !removeFromHomeSnapshot).forEach { prepared ->
            val faceThumbsToDelete = database.withTransaction {
                purgePrepared(
                    prepared = prepared,
                    deleteSourceReferences = true,
                    removeFromHomeSnapshot = removeFromHomeSnapshot,
                )
            }
            deleteFaceThumbFiles(faceThumbsToDelete)
        }
    }

    /**
     * Removes old path-keyed rows and commits their replacement in one Room transaction.
     * Preserves and migrates user organization (`custom_album_media`, `media_tag_refs`,
     * `custom_albums.coverPath`) for paths listed in [pathMigrations] before invoking [writeReplacement].
     */
    suspend fun <T> replacePaths(
        oldPaths: Collection<String>,
        deleteSourceReferences: Boolean = true,
        pathMigrations: Map<String, String> = emptyMap(),
        writeReplacement: suspend () -> T,
    ): T {
        val prepared = prepare(oldPaths, preservePublishedGrid = true)
        val purgedSet = prepared.asSequence().flatMap { it.paths.asSequence() }.toHashSet()
        val effectiveMigrations = pathMigrations
            .filterKeys { it in purgedSet && it.isNotBlank() }
            .filterValues { it.isNotBlank() }
        val faceThumbsToDelete = LinkedHashSet<String>()
        val result = database.withTransaction {
            val now = System.currentTimeMillis()
            val snapshot = if (effectiveMigrations.isNotEmpty()) {
                snapshotUserOrganization(effectiveMigrations, now)
            } else {
                null
            }
            prepared.forEach { chunk ->
                faceThumbsToDelete += purgePrepared(
                    prepared = chunk,
                    deleteSourceReferences = deleteSourceReferences,
                    removeFromHomeSnapshot = false,
                )
            }
            if (snapshot != null) {
                restoreUserOrganization(snapshot)
            }
            writeReplacement()
        }
        deleteFaceThumbFiles(faceThumbsToDelete)
        return result
    }

    private suspend fun prepare(
        paths: Collection<String>,
        preservePublishedGrid: Boolean,
    ): List<PreparedChunk> = paths.distinct().chunked(CHUNK_SIZE).map { chunk ->
        // A scan may remove canonical rows before the next publication. Keep the old published Grid
        // file and cache metadata alive so the visible snapshot remains complete during that window.
        val protectedPaths = if (preservePublishedGrid) {
            database.homeMediaSnapshotDao().readyThumbnailPaths(chunk).toHashSet()
        } else {
            emptySet()
        }
        // Other derived files are handled before the DB transaction; failed deletion keeps metadata.
        // Delete metadata by the full cache key: one removable Preview must never erase a protected Grid row.
        val now = System.currentTimeMillis()
        val cacheEntries = database.thumbnailCacheDao().getByPaths(chunk)
        val removableCacheEntries = cacheEntries.filter { entry ->
            entry.path !in protectedPaths &&
                entry.leaseUntil <= now &&
                (entry.state == ThumbnailCacheEntryEntity.STATE_READY ||
                    entry.state == ThumbnailCacheEntryEntity.STATE_DELETE_RETRY) && run {
                    val cacheFile = File(entry.path)
                    !cacheFile.exists() ||
                        (cacheFile.isFile && runCatching { cacheFile.delete() }.getOrDefault(false))
                }
        }
        PreparedChunk(chunk, removableCacheEntries)
    }

    private suspend fun purgePrepared(
        prepared: PreparedChunk,
        deleteSourceReferences: Boolean,
        removeFromHomeSnapshot: Boolean,
    ): List<String> {
        val chunk = prepared.paths
        val now = System.currentTimeMillis()
        val removableFaceThumbs = collectRemovableFaceThumbs(chunk)
        database.duplicateMaintenanceDao().invalidateGroupsContaining(chunk)
        database.duplicateMaintenanceDao().deleteMembersByPaths(chunk)
        database.duplicateMaintenanceDao().deleteStagingByPaths(chunk)
        database.semanticDao().invalidateClustersContaining(chunk)
        database.semanticDao().deleteClusterMembersByPaths(chunk)

        database.mediaDao().deleteFtsEntries(chunk)
        database.customAlbumDao().deleteMembersByFilePaths(chunk)
        clearStaleCustomAlbumCovers(
            pathsToClear = chunk + prepared.removableCacheEntries.map { it.path },
            now = now,
        )
        database.userTagDao().deleteRefsByFilePaths(chunk)
        database.faceDao().deleteByFilePaths(chunk)
        database.embeddingDao().deleteByFilePaths(chunk)
        database.videoSegmentEmbeddingDao().deleteByFilePaths(chunk)
        database.lanUpgradeCheckpointDao().deleteByFilePaths(chunk)
        com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
        database.analysisStateDao().deleteByPaths(chunk)
        database.featureStoreDao().deleteByFilePaths(chunk)
        database.thumbnailTaskDao().deleteByPaths(chunk)
        database.enhancementOutboxDao().deleteByPaths(chunk)
        // Delete only metadata whose private file was actually removed. Snapshot-protected Grid rows
        // remain addressable until the next home publication releases them.
        prepared.removableCacheEntries.forEach { entry ->
            database.thumbnailCacheDao().deleteExact(
                entry.filePath,entry.mediaType,entry.sourceVersion,entry.sizeClass,
                entry.formatVersion,entry.path,
            )
        }
        database.analysisTaskDao().deleteByPaths(chunk)
        if (deleteSourceReferences) {
            database.mediaChangeDao().deleteReferencesByPaths(profileId, chunk)
        }
        if (removeFromHomeSnapshot) {
            database.homeMediaSnapshotDao().deleteByPaths(chunk)
        }
        // The primary rows are last so this order remains valid if foreign keys are introduced.
        database.mediaDao().deleteByPaths(chunk)
        return removableFaceThumbs
    }

    internal suspend fun clearStaleCustomAlbumCovers(
        pathsToClear: Collection<String>,
        now: Long = System.currentTimeMillis(),
    ) {
        val distinct = pathsToClear.filter { it.isNotBlank() }.distinct()
        if (distinct.isEmpty()) return
        val db = runCatching { database.openHelper?.writableDatabase }.getOrNull()
        val affectedAlbumIds = LinkedHashSet<Long>()
        if (db != null) {
            distinct.chunked(CHUNK_SIZE).forEach { subChunk ->
                val placeholders = subChunk.joinToString(",") { "?" }
                db.query(
                    "SELECT albumId FROM custom_albums WHERE coverPath IN ($placeholders)",
                    subChunk.toTypedArray(),
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        affectedAlbumIds += cursor.getLong(0)
                    }
                }
            }
        } else {
            val pathSet = distinct.toHashSet()
            database.customAlbumDao().getAllAlbums()
                .asSequence()
                .filter { it.coverPath != null && it.coverPath in pathSet }
                .forEach { affectedAlbumIds += it.albumId }
        }
        affectedAlbumIds.forEach { albumId ->
            database.customAlbumDao().updateCover(albumId, null, now)
        }
    }

    private fun collectRemovableFaceThumbs(chunk: List<String>): List<String> {
        if (chunk.isEmpty()) return emptyList()
        val db = runCatching { database.openHelper?.writableDatabase }.getOrNull() ?: return emptyList()
        val placeholders = chunk.joinToString(",") { "?" }
        val result = LinkedHashSet<String>()
        db.query(
            "SELECT filePath, thumbnailPath FROM faces " +
                "WHERE filePath IN ($placeholders) AND thumbnailPath IS NOT NULL AND thumbnailPath != filePath",
            chunk.toTypedArray(),
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val filePath = cursor.getString(0) ?: continue
                val thumbPath = cursor.getString(1)
                if (isSafeDeletableFaceThumb(thumbPath, filePath, faceThumbDir)) {
                    result += thumbPath!!
                }
            }
        }
        return result.toList()
    }

    internal fun deleteFaceThumbFiles(paths: Collection<String>) {
        paths.forEach { thumbPath ->
            if (!isSafeDeletableFaceThumb(thumbPath, faceFilePath = "", allowedFaceThumbDir = faceThumbDir)) {
                return@forEach
            }
            val file = File(thumbPath)
            val isSymlink = runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)
            if (!isSymlink && file.isFile) {
                runCatching { deleteFaceThumbFile(file) }
            }
        }
    }

    private suspend fun snapshotUserOrganization(
        effectiveMigrations: Map<String, String>,
        now: Long,
    ): UserOrgSnapshot {
        val oldKeys = effectiveMigrations.keys.toList()
        val members = mutableListOf<CustomAlbumMediaEntity>()
        val tagRefs = mutableListOf<MediaTagRefEntity>()
        val covers = mutableListOf<MigratedCover>()
        val db = runCatching { database.openHelper?.writableDatabase }.getOrNull()
        if (db != null) {
            oldKeys.chunked(CHUNK_SIZE).forEach { subChunk ->
                val placeholders = subChunk.joinToString(",") { "?" }
                val args = subChunk.toTypedArray()
                db.query(
                    "SELECT albumId, filePath, addedAtMs FROM custom_album_media WHERE filePath IN ($placeholders)",
                    args,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val albumId = cursor.getLong(0)
                        val oldPath = cursor.getString(1) ?: continue
                        val addedAtMs = cursor.getLong(2)
                        val newPath = effectiveMigrations[oldPath] ?: continue
                        members += CustomAlbumMediaEntity(
                            albumId = albumId,
                            filePath = newPath,
                            addedAtMs = addedAtMs,
                        )
                    }
                }
                db.query(
                    "SELECT filePath, tagId, createdAtMs FROM media_tag_refs WHERE filePath IN ($placeholders)",
                    args,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val oldPath = cursor.getString(0) ?: continue
                        val tagId = cursor.getLong(1)
                        val createdAtMs = cursor.getLong(2)
                        val newPath = effectiveMigrations[oldPath] ?: continue
                        tagRefs += MediaTagRefEntity(
                            filePath = newPath,
                            tagId = tagId,
                            createdAtMs = createdAtMs,
                        )
                    }
                }
                db.query(
                    "SELECT albumId, coverPath, updatedAtMs FROM custom_albums WHERE coverPath IN ($placeholders)",
                    args,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val albumId = cursor.getLong(0)
                        val oldCover = cursor.getString(1) ?: continue
                        val oldUpdatedAtMs = cursor.getLong(2)
                        val newCover = effectiveMigrations[oldCover] ?: continue
                        covers += MigratedCover(
                            albumId = albumId,
                            newCoverPath = newCover,
                            updatedAtMs = if (newCover == oldCover) oldUpdatedAtMs else now,
                        )
                    }
                }
            }
        } else {
            oldKeys.chunked(CHUNK_SIZE).forEach { subChunk ->
                database.customAlbumDao().getMembershipsForFiles(subChunk).forEach { membership ->
                    val newPath = effectiveMigrations[membership.filePath] ?: return@forEach
                    members += CustomAlbumMediaEntity(
                        albumId = membership.albumId,
                        filePath = newPath,
                        addedAtMs = now,
                    )
                }
                database.userTagDao().getTagPairsForFiles(subChunk).forEach { pair ->
                    val newPath = effectiveMigrations[pair.filePath] ?: return@forEach
                    tagRefs += MediaTagRefEntity(
                        filePath = newPath,
                        tagId = pair.tagId,
                        createdAtMs = now,
                    )
                }
            }
            database.customAlbumDao().getAllAlbums().forEach { album ->
                val oldCover = album.coverPath ?: return@forEach
                val newCover = effectiveMigrations[oldCover] ?: return@forEach
                covers += MigratedCover(
                    albumId = album.albumId,
                    newCoverPath = newCover,
                    updatedAtMs = if (newCover == oldCover) album.updatedAtMs else now,
                )
            }
        }
        return UserOrgSnapshot(
            members = members.sortedBy { it.addedAtMs },
            tagRefs = tagRefs.sortedBy { it.createdAtMs },
            covers = covers,
        )
    }

    private suspend fun restoreUserOrganization(snapshot: UserOrgSnapshot) {
        if (snapshot.members.isNotEmpty()) {
            snapshot.members.chunked(CHUNK_SIZE).forEach { chunk ->
                database.customAlbumDao().insertMembers(chunk)
            }
        }
        if (snapshot.tagRefs.isNotEmpty()) {
            snapshot.tagRefs.chunked(CHUNK_SIZE).forEach { chunk ->
                database.userTagDao().insertRefs(chunk)
            }
        }
        snapshot.covers.forEach { cover ->
            database.customAlbumDao().updateCover(cover.albumId, cover.newCoverPath, cover.updatedAtMs)
        }
    }
}
