package com.renyxin.localalbum.core.storage

import android.content.Context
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
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.source.MediaSource
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import okio.Buffer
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
        "portable:${data.sizeClass}:${data.mediaKey.orEmpty()}:${data.faceKey.orEmpty()}:${data.filePath}"
}

/**
 * Coil [Fetcher] for [PortableMediaRequest] (`ext://...`):
 * 1. Direct `.localalbum/...` paths (e.g. face avatar `.webp`) stream directly from [StorageBackend].
 * 2. When [PortableMediaRequest.sizeClass] is `"grid"`, `"preview"`, or `"faces"`, attempts
 *    `.localalbum/thumbs/{faces,grid,preview}/ab/cd/<key>.webp` first.
 * 3. Falls back to the original stream on [StorageBackend] — videos stream keyframes via
 *    [StorageMediaDataSource] + [MediaDataSourceFetcher.MediaSourceMetadata] without full download.
 */
@OptIn(coil.annotation.ExperimentalCoilApi::class)
class PortableMediaCoilFetcher(
    private val context: Context,
    private val data: PortableMediaRequest,
    private val backendRegistryProvider: () -> StorageBackendRegistry,
    private val mediaKeyLookup: suspend (String) -> String?,
    private val options: Options? = null,
    private val diskCacheProvider: () -> DiskCache? = { null },
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val parts = MediaLocator.parseExternalPath(data.filePath) ?: return null
        val backend = backendRegistryProvider().getBackend(parts.libraryId)
            ?: throw IOException("External volume '${parts.libraryId}' is offline")

        val isDirectMetaPath = parts.relativePath.startsWith(".localalbum/")
        val isThumbnailTier = isDirectMetaPath ||
            data.sizeClass == ThumbnailIdentity.SIZE_GRID ||
            data.sizeClass == ThumbnailIdentity.SIZE_PREVIEW ||
            data.sizeClass == MediaCoilModel.SIZE_FACES
        val diskKey =
            "portable_thumb:${data.sizeClass}:${data.faceKey.orEmpty()}:${data.mediaKey.orEmpty()}:${data.filePath}"

        if (isThumbnailTier && options?.diskCachePolicy?.readEnabled != false) {
            val diskCache = diskCacheProvider()
            val snapshot = diskCache?.let { runCatching { it.openSnapshot(diskKey) }.getOrNull() }
            if (snapshot != null) {
                val mime = if (isDirectMetaPath) guessMimeType(parts.relativePath) else "image/webp"
                return SourceResult(
                    source = ImageSource(
                        file = snapshot.data,
                        fileSystem = diskCache.fileSystem,
                        diskCacheKey = diskKey,
                        closeable = snapshot,
                    ),
                    mimeType = mime,
                    dataSource = DataSource.DISK,
                )
            }
        }

        // 1. Direct `.localalbum/...` path (e.g., face avatar webp)
        if (isDirectMetaPath) {
            val bytes = backend.openInputStream(parts.relativePath).use { it.readBytes() }
            if (bytes.isNotEmpty()) {
                return cacheAndWrapSmallBytes(bytes, guessMimeType(parts.relativePath), diskKey)
            }
            return SourceResult(
                source = ImageSource(Buffer(), context),
                mimeType = guessMimeType(parts.relativePath),
                dataSource = DataSource.NETWORK,
            )
        }

        // 2. Thumbnail-first lookup
        val faceKey = data.faceKey
        if (data.sizeClass == MediaCoilModel.SIZE_FACES && !faceKey.isNullOrBlank()) {
            val faceThumbRel = runCatching { MediaLocator.thumbRelPath("faces", faceKey) }.getOrNull()
            if (faceThumbRel != null) {
                val bytes = readOptionalThumbnailBytes(backend, faceThumbRel)
                if (bytes != null && bytes.isNotEmpty()) {
                    return cacheAndWrapSmallBytes(bytes, "image/webp", diskKey)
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
                val thumbRel = runCatching { MediaLocator.thumbRelPath(thumbKind, resolvedKey) }.getOrNull()
                if (thumbRel != null) {
                    val bytes = readOptionalThumbnailBytes(backend, thumbRel)
                    if (bytes != null && bytes.isNotEmpty()) {
                        return cacheAndWrapSmallBytes(bytes, "image/webp", diskKey)
                    }
                }
            }
        }

        // 3. Original stream fallback
        val ext = parts.relativePath.substringAfterLast('/', "").substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext in MediaSource.VIDEO_EXTS) {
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

        val stream = backend.openInputStream(parts.relativePath)
        return SourceResult(
            source = ImageSource(stream.source().buffer(), context),
            mimeType = guessMimeType(parts.relativePath),
            dataSource = DataSource.NETWORK,
        )
    }

    private suspend fun readOptionalThumbnailBytes(
        backend: StorageBackend,
        relPath: String,
    ): ByteArray? = try {
        backend.openInputStream(relPath).use { it.readBytes() }
    } catch (c: CancellationException) {
        throw c
    } catch (_: FileNotFoundException) {
        null
    } catch (t: Throwable) {
        if (SmbConnectionPool.isTransportOrSessionError(t)) {
            throw t
        }
        null
    }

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

    class Factory private constructor(
        private val context: Context,
        private val backendRegistryProvider: () -> StorageBackendRegistry,
        private val enableDiskCache: Boolean,
        private val mediaKeyLookup: suspend (String) -> String?,
    ) : Fetcher.Factory<PortableMediaRequest> {

        private val mediaKeyCache = LruCache<String, String>(8192)

        private val cachedMediaKeyLookup: suspend (String) -> String? = { path ->
            mediaKeyCache.get(path) ?: mediaKeyLookup(path)?.takeIf { it.isNotBlank() }?.also { resolved ->
                mediaKeyCache.put(path, resolved)
            }
        }

        constructor(
            context: Context,
            backendRegistryProvider: () -> StorageBackendRegistry,
            mediaKeyLookup: suspend (String) -> String? = { null },
        ) : this(context, backendRegistryProvider, enableDiskCache = false, mediaKeyLookup = mediaKeyLookup)

        constructor(
            context: Context,
            backendRegistry: StorageBackendRegistry,
            mediaKeyLookup: suspend (String) -> String? = { null },
        ) : this(context, { backendRegistry }, enableDiskCache = false, mediaKeyLookup = mediaKeyLookup)

        constructor(
            context: Context,
            backendRegistryProvider: () -> StorageBackendRegistry,
            enableDiskCache: Boolean,
            mediaKeyLookup: suspend (String) -> String? = { null },
            @Suppress("UNUSED_PARAMETER") dummy: Unit = Unit,
        ) : this(context, backendRegistryProvider, enableDiskCache = enableDiskCache, mediaKeyLookup = mediaKeyLookup)

        constructor(
            context: Context,
            backendRegistry: StorageBackendRegistry,
            enableDiskCache: Boolean,
            mediaKeyLookup: suspend (String) -> String? = { null },
        ) : this(context, { backendRegistry }, enableDiskCache = enableDiskCache, mediaKeyLookup = mediaKeyLookup)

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
            )
        }
    }
}
