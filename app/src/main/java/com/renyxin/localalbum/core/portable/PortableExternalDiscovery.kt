package com.renyxin.localalbum.core.portable

import androidx.room.withTransaction
import com.renyxin.localalbum.core.exif.ExifExtractor
import com.renyxin.localalbum.core.index.IgnorePatternMatcher
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SmbIoPriority
import com.renyxin.localalbum.core.storage.SmbPriorityContext
import com.renyxin.localalbum.core.storage.StorageBackend
import kotlinx.coroutines.withContext
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageEntry
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.source.MediaSource
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.ArrayDeque
import java.util.Locale
import java.util.regex.Pattern

/**
 * Bounded traversal of a mounted [StorageBackend] to discover external image/video files
 * for unindexed directories or newly added files not yet indexed by `pc_scanner`.
 *
 * Strictly skips `.localalbum/`, hidden directories (`.thumbnails`, `.git`, etc.),
 * [MediaSource.DefaultIgnoreDirs], `.nomedia` directories (unless [allowNomedia] is true),
 * and [IgnorePatternMatcher] rules. Performs zero AI inference; populates only basic
 * file metadata, `fileSize`, `fingerprintHead`, `mediaKey`, and basic EXIF fields.
 */
object PortableExternalDiscovery {
    const val DEFAULT_MAX_DISCOVERED_ITEMS = 500
    private const val MAX_DIRS_VISITED = 2_000
    private const val DB_CHUNK_SIZE = 200

    private val EXIF_DATE_TIME_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)

    suspend fun discoverExternalMedia(
        libraryId: String,
        backend: StorageBackend,
        database: AppDatabase,
        maxItems: Int = DEFAULT_MAX_DISCOVERED_ITEMS,
        ignorePatterns: List<String> = emptyList(),
        allowNomedia: Boolean = false,
        skipIfAlreadyInRoom: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): List<MediaEntity> = withContext(SmbPriorityContext(SmbIoPriority.BACKGROUND)) {
        if (maxItems <= 0) return@withContext emptyList()
        val compiledIgnore = IgnorePatternMatcher.compile(ignorePatterns)
        val visitedDirs = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue.addLast("")
        visitedDirs.add("")

        val discovered = ArrayList<MediaEntity>()
        var dirsVisited = 0

        while (queue.isNotEmpty() && discovered.size < maxItems && dirsVisited < MAX_DIRS_VISITED) {
            val relDir = queue.removeFirst()
            dirsVisited++
            val entries = runCatching { backend.listFiles(relDir) }.getOrDefault(emptyList())
            if (entries.isEmpty()) continue

            if (!allowNomedia && entries.any { it.name == ".nomedia" }) {
                continue
            }

            val mediaCandidates = ArrayList<Pair<StorageEntry, MediaType>>()
            for (entry in entries) {
                if (entry.isDirectory) {
                    if (shouldIgnoreDirectory(entry.name, compiledIgnore)) continue
                    val normSub = runCatching {
                        StorageBackendRegistry.normalizeOptionalRelPath(entry.relPath)
                    }.getOrNull() ?: continue
                    if (normSub.isNotEmpty() && visitedDirs.add(normSub)) {
                        queue.addLast(normSub)
                    }
                } else {
                    if (IgnorePatternMatcher.matchesAny(entry.name, compiledIgnore)) continue
                    val mediaType = detectMediaType(entry.name) ?: continue
                    mediaCandidates += entry to mediaType
                }
            }

            if (mediaCandidates.isEmpty()) continue

            val candidateRecords = mediaCandidates.mapNotNull { (entry, type) ->
                val normRel = runCatching { MediaLocator.normalizeRelativePath(entry.relPath) }.getOrNull()
                    ?: return@mapNotNull null
                val extPath = runCatching { MediaLocator.toExternalPath(libraryId, normRel) }.getOrNull()
                    ?: return@mapNotNull null
                CandidateRecord(entry = entry, mediaType = type, normRel = normRel, extPath = extPath)
            }

            val existingPaths = if (skipIfAlreadyInRoom && candidateRecords.isNotEmpty()) {
                val found = HashSet<String>()
                candidateRecords.map { it.extPath }.chunked(DB_CHUNK_SIZE).forEach { chunk ->
                    database.mediaDao().getByFilePathsLight(chunk).forEach { found += it.filePath }
                }
                found
            } else {
                emptySet()
            }

            for (rec in candidateRecords) {
                if (discovered.size >= maxItems) break
                if (rec.extPath in existingPaths) continue

                val entry = rec.entry
                val normRel = rec.normRel
                val extPath = rec.extPath
                val stat = if (entry.byteSize > 0L) null else runCatching { backend.stat(normRel) }.getOrNull()
                val fileSize = entry.byteSize.takeIf { it > 0L } ?: stat?.byteSize ?: 0L
                val fpHead = runCatching {
                    backend.openInputStream(normRel).use { MediaLocator.computeFingerprintHead(it) }
                }.getOrNull() ?: continue
                val mediaKey = runCatching {
                    MediaLocator.computeMediaKey(libraryId, normRel, fileSize, fpHead)
                }.getOrNull() ?: continue

                val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val exif = if (rec.mediaType == MediaType.IMAGE && ext !in MediaSource.NO_EXIF_EXTENSIONS) {
                    runCatching {
                        backend.openInputStream(normRel).buffered().use { stream ->
                            ExifExtractor.extract(stream, fileName = entry.name, fileSize = fileSize)
                        }
                    }.getOrNull()
                } else {
                    null
                }

                val modifiedAtMs = entry.modifiedAtMs.takeIf { it > 0L }
                    ?: stat?.modifiedAtMs?.takeIf { it > 0L }
                    ?: nowMs
                val capturedAtMs = exif?.dateTimeOriginal?.let(::parseExifDateTimeMs) ?: modifiedAtMs
                val parentPath = extPath.substringBeforeLast('/', "ext://$libraryId")

                discovered += MediaEntity(
                    filePath = extPath,
                    fileName = entry.name,
                    mediaType = rec.mediaType,
                    capturedAtMs = capturedAtMs,
                    modifiedAtMs = modifiedAtMs,
                    indexedAtMs = nowMs,
                    parentPath = parentPath,
                    fileSize = fileSize,
                    width = exif?.imageWidth ?: 0,
                    height = exif?.imageHeight ?: 0,
                    mimeType = mimeTypeFor(ext, rec.mediaType),
                    latitude = exif?.gpsLatitude?.toDoubleOrNull(),
                    longitude = exif?.gpsLongitude?.toDoubleOrNull(),
                    make = exif?.make,
                    model = exif?.model,
                    aperture = exif?.aperture,
                    focalLength = exif?.focalLength,
                    iso = exif?.iso,
                    exposureTime = exif?.exposureTime,
                    orientation = exif?.orientation?.toIntOrNull() ?: 0,
                    fingerprintHead = fpHead,
                    libraryId = libraryId,
                    relativePath = normRel,
                    mediaKey = mediaKey,
                    isOnline = true,
                    syncTier = "LOCAL",
                )
            }
        }
        return@withContext discovered
    }

    suspend fun discoverAndInsertUnindexed(
        libraryId: String,
        backend: StorageBackend,
        database: AppDatabase,
        maxItems: Int = DEFAULT_MAX_DISCOVERED_ITEMS,
        ignorePatterns: List<String> = emptyList(),
        allowNomedia: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val discovered = discoverExternalMedia(
            libraryId = libraryId,
            backend = backend,
            database = database,
            maxItems = maxItems,
            ignorePatterns = ignorePatterns,
            allowNomedia = allowNomedia,
            skipIfAlreadyInRoom = true,
            nowMs = nowMs,
        )
        if (discovered.isEmpty()) return 0

        val paths = discovered.map { it.filePath }
        database.withTransaction {
            discovered.chunked(DB_CHUNK_SIZE).forEach { chunk ->
                database.mediaDao().insertAll(chunk)
            }
            paths.chunked(DB_CHUNK_SIZE).forEach { chunk ->
                database.mediaDao().syncFtsRowsFromMainTable(chunk)
                database.homeMediaSnapshotDao().upsertExternalFromCanonical(chunk)
            }
            val summaries = database.mediaDao().getDirectorySummaries()
            database.albumSnapshotDao().rebuildFromDirectorySummaries(
                summaries = summaries,
                version = nowMs,
                updatedAtMs = nowMs,
            )
        }
        return discovered.size
    }

    private data class CandidateRecord(
        val entry: StorageEntry,
        val mediaType: MediaType,
        val normRel: String,
        val extPath: String,
    )

    private fun shouldIgnoreDirectory(name: String, compiledIgnore: List<Pattern>): Boolean {
        if (name == ".localalbum" || name.startsWith('.')) return true
        if (MediaSource.DefaultIgnoreDirs.any { it.equals(name, ignoreCase = true) }) return true
        return IgnorePatternMatcher.matchesAny(name, compiledIgnore)
    }

    private fun detectMediaType(fileName: String): MediaType? {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            in MediaSource.IMAGE_EXTS -> MediaType.IMAGE
            in MediaSource.VIDEO_EXTS -> MediaType.VIDEO
            else -> null
        }
    }

    private fun mimeTypeFor(ext: String, mediaType: MediaType): String = when (ext) {
        "jpg", "jpeg", "jfif" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "avif" -> "image/avif"
        "tif", "tiff" -> "image/tiff"
        "jxl" -> "image/jxl"
        "dng" -> "image/x-adobe-dng"
        "raw" -> "image/x-raw"
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        else -> if (mediaType == MediaType.VIDEO) "video/*" else "image/*"
    }

    private fun parseExifDateTimeMs(value: String): Long? {
        val cleaned = value.replace("\u0000", "").trim()
        if (cleaned.isEmpty()) return null
        val first = cleaned.indexOf(':')
        val second = if (first >= 0) cleaned.indexOf(':', first + 1) else -1
        val normalized = if (first == 4 && second == 7) {
            cleaned.substring(0, first) + '-' +
                cleaned.substring(first + 1, second) + '-' +
                cleaned.substring(second + 1)
        } else {
            cleaned
        }
        return runCatching {
            val ldt = LocalDateTime.parse(normalized, EXIF_DATE_TIME_FMT)
            ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli().takeIf { it > 0L }
        }.getOrNull()
    }
}
