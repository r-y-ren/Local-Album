package com.renyxin.localalbum.core.storage

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.disk.DiskCache
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.MediaDataSourceFetcher
import coil.fetch.SourceResult
import coil.key.Keyer
import coil.request.Options
import com.renyxin.localalbum.core.image.RobustImageDecode
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.core.thumbnail.ThumbnailSpec
import com.renyxin.localalbum.data.source.MediaSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.source

/**
 * Coil model representing an `ext://` remote/portable media item with thumbnail-tier hint.
 */
data class PortableMediaRequest(
    val filePath: String,
    val sizeClass: String = ThumbnailIdentity.SIZE_GRID,
    val mediaKey: String? = null,
    val faceKey: String? = null,
)

/**
 * Routes `ext://` paths to [PortableMediaRequest] for [PortableMediaCoilFetcher] while keeping
 * local paths as [File] (safe for `#`/`?`/`%` filenames in Coil).
 */
object MediaCoilModel {
    const val SIZE_FACES = "faces"
    const val SIZE_ORIGINAL = "original"

    fun forPath(
        path: String,
        sizeClass: String = ThumbnailIdentity.SIZE_GRID,
        mediaKey: String? = null,
        faceKey: String? = null,
    ): Any = if (MediaLocator.isExternalPath(path)) {
        PortableMediaRequest(
            filePath = path,
            sizeClass = sizeClass,
            mediaKey = mediaKey,
            faceKey = faceKey,
        )
    } else {
        File(path)
    }
}

class PortableMediaKeyer : Keyer<PortableMediaRequest> {
    override fun key(data: PortableMediaRequest, options: Options): String =
        "portable:${data.sizeClass}:${data.faceKey.orEmpty()}:${data.filePath}"
}

/**
 * Coil [Fetcher] for [PortableMediaRequest] (`ext://...`):
 * 1. **L2-First** lookup in [RemoteCacheManager] (`filesDir/remote_cache/`) BEFORE checking
 *    [StorageBackendRegistry] — works 100% offline and returns a real local [File] handle so
 *    Telephoto `BitmapRegionDecoder` can subsample `SIZE_ORIGINAL` images.
 * 2. When offline and L2 misses, throws [RemoteMediaOfflineUncachedException].
 * 3. When online and L2 misses:
 *    - Direct `.localalbum/...` meta assets (e.g. face avatars) persist in Way 1 (`faces`).
 *    - `SIZE_ORIGINAL` fetches via single-flight `RemoteCacheManager.getOrFetchOriginalOrThrow` (Way 2).
 *    - Thumbnails check the in-memory Negative Thumb TTL Cache before querying remote
 *      `.localalbum/thumbs/...webp`; fallbacks decode locally, persist WebP to Way 1, and
 *      promote eligible image originals (`<= 64 MiB`) into Way 2.
 */
@OptIn(coil.annotation.ExperimentalCoilApi::class)
class PortableMediaCoilFetcher(
    private val context: Context,
    private val data: PortableMediaRequest,
    private val backendRegistryProvider: () -> StorageBackendRegistry,
    private val mediaKeyLookup: suspend (String) -> String?,
    private val options: Options? = null,
    private val diskCacheProvider: () -> DiskCache? = { null },
    private val remoteCacheManagerProvider: () -> RemoteCacheManager? = { null },
    private val thumbPackStoreProvider: () -> ThumbPackStore? = { null },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val parts = MediaLocator.parseExternalPath(data.filePath) ?: return null
        val isDirectMetaPath = parts.relativePath.startsWith(".localalbum/")
        val isOriginal = !isDirectMetaPath && data.sizeClass == MediaCoilModel.SIZE_ORIGINAL
        val isThumbnailTier = !isOriginal
        val remoteCache = remoteCacheManagerProvider()
        val thumbPackStore = thumbPackStoreProvider()
        val effectiveThumbClass = if (isDirectMetaPath) MediaCoilModel.SIZE_FACES else data.sizeClass
        val extLower = parts.relativePath.substringAfterLast('/', "")
            .substringAfterLast('.', "")
            .lowercase(Locale.ROOT)
        val isVideo = extLower in MediaSource.VIDEO_EXTS

        if (isThumbnailTier && thumbPackStore != null) {
            thumbPackStore.awaitInitialized()
        }

        // 0. Zero-unpack LSM packfile hit (`pread`, < 0.1 ms, 100% offline, zero temp files).
        //    Deliberately runs BEFORE `remoteCache.awaitInitialized()` so packfile reads never stall on SQLite.
        //    For non-video SIZE_PREVIEW requests, check higher-res Way 1 cache first (Step 1),
        //    then fall back to the local packfile `grid` entry before touching the network.
        val allowPackStep0 = isThumbnailTier && thumbPackStore != null &&
            options?.diskCachePolicy?.readEnabled != false &&
            (data.sizeClass != ThumbnailIdentity.SIZE_PREVIEW || isVideo)
        val packTarget = if (isThumbnailTier && thumbPackStore != null && options?.diskCachePolicy?.readEnabled != false) {
            resolvePackTarget(isDirectMetaPath, parts.relativePath, allowPreviewFallback = true)
        } else {
            null
        }
        if (allowPackStep0 && packTarget != null && thumbPackStore != null) {
            val packBytes = thumbPackStore.readLocalThumbBytes(parts.libraryId, packTarget.first, packTarget.second)
            if (isValidPackedImageBytes(packBytes)) {
                return SourceResult(
                    source = ImageSource(Buffer().apply { write(packBytes!!) }, context),
                    mimeType = "image/webp",
                    dataSource = DataSource.DISK,
                )
            }
        }

        if (remoteCache != null) {
            remoteCache.awaitInitialized()
        }

        // 1. L2-First persistent cache lookup (works completely offline, zero backend check).
        if (remoteCache != null && options?.diskCachePolicy?.readEnabled != false) {
            val l2Hit = if (isOriginal) {
                remoteCache.getCachedOriginal(data.filePath, interactive = true)
            } else {
                remoteCache.getCachedThumb(data.filePath, effectiveThumbClass, data.faceKey)
            }
            if (l2Hit != null && l2Hit.isFile && l2Hit.length() > 0L) {
                val mime = if (isOriginal || isDirectMetaPath) {
                    guessMimeType(parts.relativePath)
                } else {
                    "image/webp"
                }
                return fileSourceResult(l2Hit, mime, DataSource.DISK)
            }
        }

        // 1.5. Image SIZE_PREVIEW fallback to local LSM `grid` packfile (works 100% offline).
        if (!allowPackStep0 && packTarget != null && thumbPackStore != null) {
            val packBytes = thumbPackStore.readLocalThumbBytes(parts.libraryId, packTarget.first, packTarget.second)
            if (isValidPackedImageBytes(packBytes)) {
                return SourceResult(
                    source = ImageSource(Buffer().apply { write(packBytes!!) }, context),
                    mimeType = "image/webp",
                    dataSource = DataSource.DISK,
                )
            }
        }

        // Legacy Coil diskCache fallback (used only when RemoteCacheManager is not wired).
        val legacyDiskKey =
            "portable_thumb:${data.sizeClass}:${data.faceKey.orEmpty()}:${data.mediaKey.orEmpty()}:${data.filePath}"
        if (remoteCache == null && isThumbnailTier && options?.diskCachePolicy?.readEnabled != false) {
            val diskCache = diskCacheProvider()
            val snapshot = diskCache?.let { runCatching { it.openSnapshot(legacyDiskKey) }.getOrNull() }
            if (snapshot != null) {
                val mime = if (isDirectMetaPath) guessMimeType(parts.relativePath) else "image/webp"
                return SourceResult(
                    source = ImageSource(
                        file = snapshot.data,
                        fileSystem = diskCache.fileSystem,
                        diskCacheKey = legacyDiskKey,
                        closeable = snapshot,
                    ),
                    mimeType = mime,
                    dataSource = DataSource.DISK,
                )
            }
        }

        // 2. Check online backend; if offline, throw typed RemoteMediaOfflineUncachedException.
        val backend = backendRegistryProvider().getBackend(parts.libraryId)
            ?: throw RemoteMediaOfflineUncachedException(
                extPath = data.filePath,
                libraryId = parts.libraryId,
                sizeClass = data.sizeClass,
            )

        // 2.5. O(1) remote packfile range-read (`readAt`) when `.tidx` is cached locally even if `.tpack` was evicted.
        if (packTarget != null && thumbPackStore != null) {
            val remotePackBytes = runCatching {
                thumbPackStore.readRemoteThumbBytes(backend, parts.libraryId, packTarget.first, packTarget.second)
            }.getOrNull()
            if (isValidPackedImageBytes(remotePackBytes)) {
                return persistThumbAndWrap(remoteCache, remotePackBytes!!, legacyDiskKey)
            }
        }

        // 3. Direct `.localalbum/...` path (e.g., face avatar webp) -> Way 1 (`faces`)
        if (isDirectMetaPath) {
            val bytes = backend.openInputStream(parts.relativePath).use { it.readBytes() }
            val mime = guessMimeType(parts.relativePath)
            if (bytes.isNotEmpty()) {
                if (remoteCache != null && options?.diskCachePolicy?.writeEnabled != false) {
                    val saved = remoteCache.putThumbBytes(
                        extPath = data.filePath,
                        sizeClass = MediaCoilModel.SIZE_FACES,
                        bytes = bytes,
                        faceKey = data.faceKey,
                    )
                    if (saved != null) return fileSourceResult(saved, mime, DataSource.NETWORK)
                }
                return cacheAndWrapSmallBytes(bytes, mime, legacyDiskKey)
            }
            return SourceResult(
                source = ImageSource(Buffer(), context),
                mimeType = mime,
                dataSource = DataSource.NETWORK,
            )
        }

        // 4. SIZE_ORIGINAL -> single-flight Way 2 (`originals/`) returning File-backed ImageSource
        if (isOriginal) {
            if (remoteCache != null) {
                val fetched = remoteCache.getOrFetchOriginalOrThrow(
                    extPath = data.filePath,
                    interactive = true,
                    priority = SmbIoPriority.INTERACTIVE,
                )
                return fileSourceResult(fetched, guessMimeType(parts.relativePath), DataSource.NETWORK)
            }
            val stream = backend.openInputStream(parts.relativePath)
            return SourceResult(
                source = ImageSource(stream.source().buffer(), context),
                mimeType = guessMimeType(parts.relativePath),
                dataSource = DataSource.NETWORK,
            )
        }

        // 5. Thumbnail-first lookup with Negative Thumb TTL Cache
        val faceKey = data.faceKey
        if (data.sizeClass == MediaCoilModel.SIZE_FACES && !faceKey.isNullOrBlank()) {
            val negKey = negativeKey(parts.libraryId, MediaCoilModel.SIZE_FACES, faceKey)
            if (!isNegativeCached(negKey, clockMs())) {
                val faceThumbRel = runCatching { MediaLocator.thumbRelPath("faces", faceKey) }.getOrNull()
                if (faceThumbRel != null) {
                    val result = readOptionalThumbnailBytes(backend, faceThumbRel)
                    when (result) {
                        is OptionalRead.Found -> {
                            return persistThumbAndWrap(remoteCache, result.bytes, legacyDiskKey)
                        }
                        OptionalRead.Missing -> recordNegative(negKey, clockMs())
                        OptionalRead.OtherError -> Unit
                    }
                }
            }
        }

        if (data.sizeClass == ThumbnailIdentity.SIZE_GRID ||
            data.sizeClass == ThumbnailIdentity.SIZE_PREVIEW ||
            data.sizeClass == MediaCoilModel.SIZE_FACES
        ) {
            val resolvedKey = data.mediaKey?.takeIf { it.isNotBlank() }
                ?: runCatching { mediaKeyLookup(data.filePath) }.getOrNull()
            if (!resolvedKey.isNullOrBlank()) {
                val thumbKind = if (data.sizeClass == ThumbnailIdentity.SIZE_PREVIEW) {
                    ThumbnailIdentity.SIZE_PREVIEW
                } else {
                    ThumbnailIdentity.SIZE_GRID
                }
                val negKey = negativeKey(parts.libraryId, thumbKind, resolvedKey)
                if (!isNegativeCached(negKey, clockMs())) {
                    val thumbRel = runCatching { MediaLocator.thumbRelPath(thumbKind, resolvedKey) }.getOrNull()
                    if (thumbRel != null) {
                        val result = readOptionalThumbnailBytes(backend, thumbRel)
                        when (result) {
                            is OptionalRead.Found -> {
                                return persistThumbAndWrap(remoteCache, result.bytes, legacyDiskKey)
                            }
                            OptionalRead.Missing -> recordNegative(negKey, clockMs())
                            OptionalRead.OtherError -> Unit
                        }
                    }
                }
            }
        }

        // 6. Original fallback with persistent Way 1 WebP caching + Way 2 original promotion
        val ext = parts.relativePath.substringAfterLast('/', "").substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext in MediaSource.VIDEO_EXTS) {
            if (remoteCache != null && options?.diskCachePolicy?.writeEnabled != false) {
                val cachedPoster = extractAndCacheVideoPoster(backend, parts.relativePath, remoteCache)
                if (cachedPoster != null) {
                    return fileSourceResult(cachedPoster, "image/webp", DataSource.NETWORK)
                }
            }
            val reader = backend.openRandomAccess(parts.relativePath)
            val mediaDataSource = StorageMediaDataSource(reader)
            return SourceResult(
                source = ImageSource(
                    source = Buffer(),
                    context = context,
                    metadata = MediaDataSourceFetcher.MediaSourceMetadata(mediaDataSource),
                ),
                mimeType = guessVideoMimeType(ext),
                dataSource = DataSource.NETWORK,
            )
        }

        if (remoteCache != null && options?.diskCachePolicy?.writeEnabled != false) {
            val cachedThumb = fetchDecodeAndCacheImageThumb(backend, parts.relativePath, remoteCache)
            if (cachedThumb != null) {
                return fileSourceResult(cachedThumb, "image/webp", DataSource.NETWORK)
            }
            // Do not pass an unverified raw SMB stream into Coil's decoder (can render solid gray).
            throw IOException("Failed to fetch or decode remote thumbnail: ${data.filePath}")
        }

        val stream = backend.openInputStream(parts.relativePath)
        return SourceResult(
            source = ImageSource(stream.source().buffer(), context),
            mimeType = guessMimeType(parts.relativePath),
            dataSource = DataSource.NETWORK,
        )
    }

    private suspend fun resolvePackTarget(
        isDirectMetaPath: Boolean,
        relPath: String,
        allowPreviewFallback: Boolean = false,
    ): Pair<String, String>? {
        if (isDirectMetaPath) {
            if (!relPath.startsWith(".localalbum/thumbs/faces/")) return null
            val fk = ThumbPackStore.extractHexKeyFromRelPath(relPath) ?: return null
            return "faces" to fk
        }
        if (data.sizeClass == MediaCoilModel.SIZE_FACES) {
            val fk = data.faceKey?.takeIf { it.isNotBlank() } ?: return null
            return "faces" to fk
        }
        if (data.sizeClass == ThumbnailIdentity.SIZE_GRID ||
            (allowPreviewFallback && data.sizeClass == ThumbnailIdentity.SIZE_PREVIEW)
        ) {
            val mk = data.mediaKey?.takeIf { it.isNotBlank() }
                ?: runCatching { mediaKeyLookup(data.filePath) }.getOrNull()
                ?: return null
            return "grid" to mk
        }
        return null
    }

    private suspend fun persistThumbAndWrap(
        remoteCache: RemoteCacheManager?,
        bytes: ByteArray,
        legacyDiskKey: String,
    ): SourceResult {
        if (remoteCache != null && options?.diskCachePolicy?.writeEnabled != false) {
            val saved = remoteCache.putThumbBytes(
                extPath = data.filePath,
                sizeClass = data.sizeClass,
                bytes = bytes,
                faceKey = data.faceKey,
            )
            if (saved != null) return fileSourceResult(saved, "image/webp", DataSource.NETWORK)
        }
        return cacheAndWrapSmallBytes(bytes, "image/webp", legacyDiskKey)
    }

    private suspend fun extractAndCacheVideoPoster(
        backend: StorageBackend,
        relPath: String,
        remoteCache: RemoteCacheManager,
    ): File? {
        val targetPx = if (data.sizeClass == ThumbnailIdentity.SIZE_PREVIEW) {
            ThumbnailSpec.PREVIEW_PX
        } else {
            ThumbnailSpec.GRID_PX
        }
        val bitmap = withTimeoutOrNull(VIDEO_POSTER_TIMEOUT_MS) {
            runCatching {
                val reader = backend.openRandomAccess(relPath)
                StorageMediaDataSource(reader).use { ds ->
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(ds)
                        val frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: retriever.frameAtTime
                            ?: return@runCatching null
                        if (frame.width <= 0 || frame.height <= 0) return@runCatching null
                        RemoteThumbExtractor.scaleBitmapToTarget(frame, targetPx, cropSquare = data.sizeClass == ThumbnailIdentity.SIZE_GRID)
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
            }.getOrNull()
        } ?: return null
        val bytes = try {
            RemoteThumbExtractor.encodeWebpBytes(bitmap)
        } finally {
            bitmap.recycle()
        }
        if (bytes.isEmpty()) return null
        return remoteCache.putThumbBytes(
            extPath = data.filePath,
            sizeClass = data.sizeClass,
            bytes = bytes,
            faceKey = data.faceKey,
        )
    }

    private suspend fun fetchDecodeAndCacheImageThumb(
        backend: StorageBackend,
        relPath: String,
        remoteCache: RemoteCacheManager,
    ): File? {
        val targetPx = if (data.sizeClass == ThumbnailIdentity.SIZE_PREVIEW) {
            ThumbnailSpec.PREVIEW_PX
        } else {
            ThumbnailSpec.GRID_PX
        }
        // Reuse already-cached Way 2 original if present (0 network RTT).
        val existingOrig = remoteCache.getCachedOriginal(data.filePath, interactive = false)
        val sourceFile = if (existingOrig != null && existingOrig.isFile) {
            existingOrig
        } else {
            // Fast path for grid thumbnails on JPEGs: read only <=128 KiB EXIF thumbnail instead of full original.
            if (data.sizeClass == ThumbnailIdentity.SIZE_GRID && RemoteThumbExtractor.isJpegPath(relPath)) {
                val exifWebp = RemoteThumbExtractor.tryExtractExifThumbWebp(
                    backend = backend,
                    relPath = relPath,
                    targetPx = targetPx,
                    cropSquare = true,
                )
                if (exifWebp != null && exifWebp.isNotEmpty()) {
                    return remoteCache.putThumbBytes(
                        extPath = data.filePath,
                        sizeClass = data.sizeClass,
                        bytes = exifWebp,
                        faceKey = data.faceKey,
                    )
                }
            }
            remoteCache.thumbsDir.mkdirs()
            val tmp = File(remoteCache.thumbsDir, ".coil_src_${UUID.randomUUID()}.tmp")
            val remoteStat = runCatching { backend.stat(relPath) }.getOrNull()
            val ok = try {
                backend.openInputStream(relPath).use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                val actualLen = tmp.length()
                if (remoteStat != null && remoteStat.byteSize > 0L && actualLen != remoteStat.byteSize) {
                    throw IOException(
                        "Truncated remote image transfer: expected=${remoteStat.byteSize} actual=$actualLen for ${data.filePath}",
                    )
                }
                tmp.isFile && actualLen > 0L
            } catch (c: CancellationException) {
                tmp.delete()
                throw c
            } catch (t: Throwable) {
                tmp.delete()
                if (SmbConnectionPool.isTransportOrSessionError(t) || t is IOException) throw t
                false
            }
            if (!ok) return null
            // Decode thumb first, then promote original temp file into Way 2 only if below 85% watermark.
            val decoded = runCatching {
                if (data.sizeClass == ThumbnailIdentity.SIZE_GRID) {
                    RobustImageDecode.decodeFileWithExifForCover(tmp, targetPx)
                } else {
                    RobustImageDecode.decodeFileWithExif(tmp, targetPx)
                }
            }.getOrNull()
            runCatching {
                remoteCache.promoteOriginalFile(
                    extPath = data.filePath,
                    sourceFile = tmp,
                    remoteSize = remoteStat?.byteSize ?: tmp.length(),
                    remoteModifiedAtMs = remoteStat?.modifiedAtMs ?: -1L,
                    respectWatermark = true,
                )
            }
            tmp.delete()
            if (decoded == null) return null
            val scaled = RemoteThumbExtractor.scaleBitmapToTarget(decoded, targetPx, cropSquare = data.sizeClass == ThumbnailIdentity.SIZE_GRID)
            val bytes = try {
                RemoteThumbExtractor.encodeWebpBytes(scaled)
            } finally {
                if (scaled !== decoded) decoded.recycle()
                scaled.recycle()
            }
            if (bytes.isEmpty()) return null
            return remoteCache.putThumbBytes(
                extPath = data.filePath,
                sizeClass = data.sizeClass,
                bytes = bytes,
                faceKey = data.faceKey,
                remoteSize = remoteStat?.byteSize ?: -1L,
                remoteModifiedAtMs = remoteStat?.modifiedAtMs ?: -1L,
            )
        }

        val decoded = runCatching {
            if (data.sizeClass == ThumbnailIdentity.SIZE_GRID) {
                RobustImageDecode.decodeFileWithExifForCover(sourceFile, targetPx)
            } else {
                RobustImageDecode.decodeFileWithExif(sourceFile, targetPx)
            }
        }.getOrNull()
            ?: return null
        val scaled = RemoteThumbExtractor.scaleBitmapToTarget(decoded, targetPx, cropSquare = data.sizeClass == ThumbnailIdentity.SIZE_GRID)
        val bytes = try {
            RemoteThumbExtractor.encodeWebpBytes(scaled)
        } finally {
            if (scaled !== decoded) decoded.recycle()
            scaled.recycle()
        }
        if (bytes.isEmpty()) return null
        return remoteCache.putThumbBytes(
            extPath = data.filePath,
            sizeClass = data.sizeClass,
            bytes = bytes,
            faceKey = data.faceKey,
        )
    }

    private fun scaleBitmapToTarget(src: Bitmap, targetPx: Int, cropSquare: Boolean): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        if (cropSquare) {
            val side = minOf(w, h)
            val x = (w - side) / 2
            val y = (h - side) / 2
            val cropped = Bitmap.createBitmap(src, x, y, side, side)
            if (side <= targetPx) return cropped
            return Bitmap.createScaledBitmap(cropped, targetPx, targetPx, true).also {
                if (it !== cropped) cropped.recycle()
            }
        }
        val maxDim = maxOf(w, h)
        if (maxDim <= targetPx) return src
        val scale = targetPx.toFloat() / maxDim.toFloat()
        val dstW = maxOf(1, (w * scale).toInt())
        val dstH = maxOf(1, (h * scale).toInt())
        return Bitmap.createScaledBitmap(src, dstW, dstH, true)
    }

    @Suppress("DEPRECATION")
    private fun encodeWebpBytes(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, 80, out)
        return out.toByteArray()
    }

    private sealed interface OptionalRead {
        data class Found(val bytes: ByteArray) : OptionalRead
        data object Missing : OptionalRead
        data object OtherError : OptionalRead
    }

    private suspend fun readOptionalThumbnailBytes(
        backend: StorageBackend,
        relPath: String,
    ): OptionalRead = try {
        val bytes = backend.openInputStream(relPath).use { it.readBytes() }
        if (bytes.isNotEmpty()) OptionalRead.Found(bytes) else OptionalRead.Missing
    } catch (c: CancellationException) {
        throw c
    } catch (_: FileNotFoundException) {
        OptionalRead.Missing
    } catch (t: Throwable) {
        if (SmbConnectionPool.isTransportOrSessionError(t)) {
            throw t
        }
        OptionalRead.OtherError
    }

    private fun fileSourceResult(file: File, mimeType: String, dataSource: DataSource): SourceResult =
        SourceResult(
            source = ImageSource(
                file = file.toOkioPath(),
                fileSystem = FileSystem.SYSTEM,
                diskCacheKey = null,
            ),
            mimeType = mimeType,
            dataSource = dataSource,
        )

    private fun cacheAndWrapSmallBytes(
        bytes: ByteArray,
        mimeType: String,
        diskKey: String,
    ): SourceResult {
        if (options?.diskCachePolicy?.writeEnabled != false) {
            val diskCache = diskCacheProvider()
            val editor = diskCache?.let { runCatching { it.openEditor(diskKey) }.getOrNull() }
            if (editor != null) {
                try {
                    diskCache.fileSystem.write(editor.data) {
                        write(bytes)
                    }
                    val snapshot = editor.commitAndOpenSnapshot()
                    if (snapshot != null) {
                        return SourceResult(
                            source = ImageSource(
                                file = snapshot.data,
                                fileSystem = diskCache.fileSystem,
                                diskCacheKey = diskKey,
                                closeable = snapshot,
                            ),
                            mimeType = mimeType,
                            dataSource = DataSource.NETWORK,
                        )
                    }
                } catch (_: Throwable) {
                    runCatching { editor.abort() }
                }
            }
        }
        return SourceResult(
            source = ImageSource(Buffer().write(bytes), context),
            mimeType = mimeType,
            dataSource = DataSource.NETWORK,
        )
    }

    private fun guessMimeType(path: String): String {
        val ext = path.substringAfterLast('/', "").substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "jpg", "jpeg", "jfif" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            else -> "image/*"
        }
    }

    private fun guessVideoMimeType(ext: String): String = when (ext) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "3gp" -> "video/3gpp"
        "avi" -> "video/x-msvideo"
        else -> "video/*"
    }

    companion object {
        const val NEGATIVE_CACHE_TTL_MS = 5L * 60_000L
        private const val VIDEO_POSTER_TIMEOUT_MS = 10_000L
        private const val NEGATIVE_CACHE_MAX_ENTRIES = 16_384
        private val negativeThumbCache = ConcurrentHashMap<String, Long>()
        private val sharedMediaKeyCache = LruCache<String, String>(32_768)

        fun getCachedMediaKey(path: String): String? = sharedMediaKeyCache.get(path)

        fun putCachedMediaKeys(entries: Map<String, String>) {
            for ((path, key) in entries) {
                if (path.isNotBlank() && key.isNotBlank()) {
                    sharedMediaKeyCache.put(path, key)
                }
            }
        }

        fun clearMediaKeyCache() {
            sharedMediaKeyCache.evictAll()
        }

        /** Rejects corrupt/misaligned packfile slices before handing them to Coil's decoder. */
        internal fun isValidPackedImageBytes(bytes: ByteArray?): Boolean {
            if (bytes == null || bytes.size < 12) return false
            val isWebp = bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() &&
                bytes[11] == 'P'.code.toByte()
            if (isWebp) return true
            val isJpeg = bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xD8.toByte() &&
                bytes[2] == 0xFF.toByte()
            if (isJpeg) return true
            return bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
        }

        private fun negativeKey(libraryId: String, sizeClass: String, key: String): String =
            "$libraryId|$sizeClass|$key"

        internal fun isNegativeCached(key: String, nowMs: Long): Boolean {
            val recorded = negativeThumbCache[key] ?: return false
            return if ((nowMs - recorded) < NEGATIVE_CACHE_TTL_MS) {
                true
            } else {
                negativeThumbCache.remove(key, recorded)
                false
            }
        }

        internal fun recordNegative(key: String, nowMs: Long) {
            if (negativeThumbCache.size >= NEGATIVE_CACHE_MAX_ENTRIES) {
                negativeThumbCache.clear()
            }
            negativeThumbCache[key] = nowMs
        }

        fun clearNegativeCacheForLibrary(libraryId: String) {
            val prefix = "$libraryId|"
            negativeThumbCache.keys.removeIf { it.startsWith(prefix) }
        }

        fun clearAllNegativeCache() {
            negativeThumbCache.clear()
        }
    }

    class Factory private constructor(
        private val context: Context,
        private val backendRegistryProvider: () -> StorageBackendRegistry,
        private val enableDiskCache: Boolean,
        private val mediaKeyLookup: suspend (String) -> String?,
        private val remoteCacheManagerProvider: () -> RemoteCacheManager?,
        private val thumbPackStoreProvider: () -> ThumbPackStore?,
    ) : Fetcher.Factory<PortableMediaRequest> {

        private val cachedMediaKeyLookup: suspend (String) -> String? = { path ->
            sharedMediaKeyCache.get(path) ?: mediaKeyLookup(path)?.takeIf { it.isNotBlank() }?.also { resolved ->
                sharedMediaKeyCache.put(path, resolved)
            }
        }

        constructor(
            context: Context,
            backendRegistryProvider: () -> StorageBackendRegistry,
            mediaKeyLookup: suspend (String) -> String? = { null },
        ) : this(context, backendRegistryProvider, enableDiskCache = false, mediaKeyLookup = mediaKeyLookup, remoteCacheManagerProvider = { null }, thumbPackStoreProvider = { null })

        constructor(
            context: Context,
            backendRegistry: StorageBackendRegistry,
            mediaKeyLookup: suspend (String) -> String? = { null },
        ) : this(context, { backendRegistry }, enableDiskCache = false, mediaKeyLookup = mediaKeyLookup, remoteCacheManagerProvider = { null }, thumbPackStoreProvider = { null })

        constructor(
            context: Context,
            backendRegistryProvider: () -> StorageBackendRegistry,
            enableDiskCache: Boolean,
            mediaKeyLookup: suspend (String) -> String? = { null },
            remoteCacheManagerProvider: () -> RemoteCacheManager? = { null },
            thumbPackStoreProvider: () -> ThumbPackStore? = { null },
            @Suppress("UNUSED_PARAMETER") dummy: Unit = Unit,
        ) : this(
            context,
            backendRegistryProvider,
            enableDiskCache = enableDiskCache,
            mediaKeyLookup = mediaKeyLookup,
            remoteCacheManagerProvider = remoteCacheManagerProvider,
            thumbPackStoreProvider = thumbPackStoreProvider,
        )

        constructor(
            context: Context,
            backendRegistry: StorageBackendRegistry,
            enableDiskCache: Boolean,
            mediaKeyLookup: suspend (String) -> String? = { null },
        ) : this(context, { backendRegistry }, enableDiskCache = enableDiskCache, mediaKeyLookup = mediaKeyLookup, remoteCacheManagerProvider = { null }, thumbPackStoreProvider = { null })

        override fun create(
            data: PortableMediaRequest,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher? {
            if (!MediaLocator.isExternalPath(data.filePath)) return null
            return PortableMediaCoilFetcher(
                context = context,
                data = data,
                backendRegistryProvider = backendRegistryProvider,
                mediaKeyLookup = cachedMediaKeyLookup,
                options = options,
                diskCacheProvider = { if (enableDiskCache) imageLoader.diskCache else null },
                remoteCacheManagerProvider = remoteCacheManagerProvider,
                thumbPackStoreProvider = thumbPackStoreProvider,
            )
        }
    }
}
