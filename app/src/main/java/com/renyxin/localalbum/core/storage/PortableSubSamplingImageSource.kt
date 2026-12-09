package com.renyxin.localalbum.core.storage

import androidx.compose.ui.graphics.ImageBitmap
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.saket.telephoto.subsamplingimage.SubSamplingImageSource
import me.saket.telephoto.subsamplingimage.internal.ImageRegionDecoder
import okio.Path.Companion.toOkioPath
import okio.source

/**
 * Telephoto [SubSamplingImageSource] backed by [ExternalShareCache] / [StorageBackend]
 * for ultra-high-resolution `ext://` images.
 */
class PortableSubSamplingImageSource(
    private val extPath: String,
    private val backendRegistry: StorageBackendRegistry,
    private val shareCache: ExternalShareCache? = null,
    override val preview: ImageBitmap? = null,
    private val onClose: Closeable? = null,
) : SubSamplingImageSource {

    @Volatile
    private var delegate: SubSamplingImageSource? = null
    private val onCloseInvoked = AtomicBoolean(false)

    override suspend fun decoder(): ImageRegionDecoder.Factory {
        val cachedFile = shareCache?.let { runCatching { it.getOrFetch(extPath) }.getOrNull() }
        val safeOnClose = onClose?.let { closeable ->
            Closeable {
                if (onCloseInvoked.compareAndSet(false, true)) {
                    closeable.close()
                }
            }
        }
        val resolved = if (cachedFile != null && cachedFile.isFile) {
            SubSamplingImageSource.file(
                path = cachedFile.toOkioPath(),
                preview = preview,
                onClose = safeOnClose,
            )
        } else {
            SubSamplingImageSource.rawSource(
                source = {
                    val (backend, relPath) = backendRegistry.getForExternalPath(extPath)
                        ?: throw IOException("StorageBackend unavailable for $extPath")
                    runBlocking(Dispatchers.IO) { backend.openInputStream(relPath) }.source()
                },
                preview = preview,
                onClose = safeOnClose,
            )
        }
        delegate = resolved
        return resolved.decoder()
    }

    override fun close() {
        runCatching { delegate?.close() }
        delegate = null
        if (onCloseInvoked.compareAndSet(false, true)) {
            runCatching { onClose?.close() }
        }
    }
}
