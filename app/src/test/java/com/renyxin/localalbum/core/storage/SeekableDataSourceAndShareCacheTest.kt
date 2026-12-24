package com.renyxin.localalbum.core.storage

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import com.hierynomus.smbj.common.SMBRuntimeException
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import coil.ImageLoader
import coil.fetch.SourceResult
import coil.request.Options
import com.renyxin.localalbum.core.exif.AigcMetadataExtractor
import com.renyxin.localalbum.core.exif.ExifExtractor
import com.renyxin.localalbum.core.index.ScanRootPolicy
import com.renyxin.localalbum.core.portable.ExternalTrashPurgePort
import com.renyxin.localalbum.core.saf.SafTreeDelete
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.db.dao.DeletionTombstoneDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.DeletionFailurePolicy
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
import com.renyxin.localalbum.data.repo.PersistentDeletionService
import com.renyxin.localalbum.data.repo.PhysicalFileDeletion
import com.renyxin.localalbum.data.repo.SettingsRepository
import com.renyxin.localalbum.data.repo.SettingsState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SeekableDataSourceAndShareCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeSeekableBackend(
        override val libraryId: String = "lib1",
        override val channel: StorageChannel = StorageChannel.SMB,
        override val isWritable: Boolean = true,
        private val reportUnsetLength: Boolean = false,
    ) : StorageBackend {
        val files = LinkedHashMap<String, ByteArray>()
        val mtimes = LinkedHashMap<String, Long>()
        val readCalls = mutableListOf<Pair<Long, Int>>()
        val openedStreamPaths = mutableListOf<String>()
        val closedReaderCount = AtomicInteger(0)

        fun putFile(relPath: String, bytes: ByteArray, modifiedAtMs: Long = 1_000L) {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            files[norm] = bytes
            mtimes[norm] = modifiedAtMs
        }

        override suspend fun exists(relPath: String): Boolean =
            MediaLocator.normalizeRelativePath(relPath) in files

        override suspend fun stat(relPath: String): StorageFileStat? {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val bytes = files[norm] ?: return null
            return StorageFileStat(
                relPath = norm,
                isDirectory = false,
                byteSize = bytes.size.toLong(),
                modifiedAtMs = mtimes[norm] ?: 0L,
            )
        }

        override suspend fun listFiles(relDir: String): List<StorageEntry> = emptyList()

        override suspend fun openInputStream(relPath: String): InputStream {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            openedStreamPaths += norm
            val bytes = files[norm] ?: throw FileNotFoundException(norm)
            return ByteArrayInputStream(bytes)
        }

        override suspend fun openRandomAccess(relPath: String): SeekableMediaReader {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val bytes = files[norm] ?: throw FileNotFoundException(norm)
            return object : SeekableMediaReader {
                override val length: Long = if (reportUnsetLength) C.LENGTH_UNSET.toLong() else bytes.size.toLong()

                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    readCalls += offset to length
                    if (offset < 0L || offset >= bytes.size) return -1
                    val avail = minOf(length, bytes.size - offset.toInt())
                    System.arraycopy(bytes, offset.toInt(), buffer, destOffset, avail)
                    return avail
                }

                override fun close() {
                    closedReaderCount.incrementAndGet()
                }
            }
        }

        override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = Unit
        override suspend fun appendLine(relPath: String, line: String) = Unit
        override suspend fun deleteFile(relPath: String): Boolean = false
        override suspend fun probeWritable(): Boolean = isWritable
    }

    @Test
    fun seekableDataSource_reads256KiBBlocksWith1MiBLruAndRandomSeek() {
        val totalSize = 4 * 1024 * 1024 // 4 MiB = 8 blocks of 512 KiB
        val payload = ByteArray(totalSize) { i -> ((i * 31 + (i ushr 8)) and 0xFF).toByte() }
        val backend = FakeSeekableBackend(libraryId = "nas1")
        backend.putFile("videos/sample#1?v=2%20test.mp4", payload)
        val registry = StorageBackendRegistry().apply { register(backend) }

        val extPath = MediaLocator.toExternalPath("nas1", "videos/sample#1?v=2%20test.mp4")
        val media3Uri = SeekableStorageDataSource.toMedia3Uri(extPath)
        val spec = DataSpec.Builder()
            .setUri(media3Uri)
            .setKey(extPath)
            .setPosition(1_500_000L)
            .setLength(65_536L)
            .build()

        val ds = SeekableStorageDataSource(registry)
        val remaining = ds.open(spec)
        assertEquals(65_536L, remaining)

        // Read 64 KiB starting at 1_500_000 (inside block 5: 1_310_720 .. 1_572_864)
        val out = ByteArray(65_536)
        var totalRead = 0
        while (totalRead < out.size) {
            val n = ds.read(out, totalRead, out.size - totalRead)
            assertTrue(n > 0)
            totalRead += n
        }
        assertEquals(-1, ds.read(ByteArray(16), 0, 16))
        assertArrayEquals(payload.copyOfRange(1_500_000, 1_500_000 + 65_536), out)

        // Block 2 aligned fetch only (524_288 bytes at offset 2 * 524_288 = 1_048_576)
        assertEquals(1, backend.readCalls.size)
        assertEquals(2L * SeekableStorageDataSource.BLOCK_SIZE to SeekableStorageDataSource.BLOCK_SIZE, backend.readCalls.single())
        ds.close()
        assertEquals(1, backend.closedReaderCount.get())

        // Verify URI round-trip without customCacheKey (using percent-encoded path directly)
        val uriOnlySpec = DataSpec.Builder()
            .setUri(media3Uri)
            .setPosition(0L)
            .build()
        assertEquals(extPath, SeekableStorageDataSource.fromDataSpec(uriOnlySpec))

        // Verify LRU cap <= 4 blocks across 6 distinct blocks and Factory routing
        val factoryDs = SeekableStorageDataSource.Factory(registry).createDataSource()
        factoryDs.open(uriOnlySpec)
        val buf = ByteArray(1024)
        for (blockIdx in 0 until 6) {
            factoryDs.close()
            val seekSpec = DataSpec.Builder()
                .setUri(media3Uri)
                .setKey(extPath)
                .setPosition(blockIdx.toLong() * SeekableStorageDataSource.BLOCK_SIZE)
                .setLength(1024L)
                .build()
            ds.open(seekSpec)
            assertEquals(1024, ds.read(buf, 0, 1024))
            assertTrue(ds.cachedBlockCount <= SeekableStorageDataSource.MAX_CACHED_BLOCKS)
            ds.close()
        }

        // Verify C.LENGTH_UNSET support
        val unsetBackend = FakeSeekableBackend(libraryId = "unset1", reportUnsetLength = true)
        unsetBackend.putFile("stream.mp4", ByteArray(512 * 1024) { 7 })
        registry.register(unsetBackend)
        val unsetPath = MediaLocator.toExternalPath("unset1", "stream.mp4")
        val unsetSpec = DataSpec.Builder()
            .setUri(SeekableStorageDataSource.toMedia3Uri(unsetPath))
            .setKey(unsetPath)
            .setPosition(100L)
            .build()
        val unsetDs = SafSeekableDataSource(registry)
        assertEquals(C.LENGTH_UNSET.toLong(), unsetDs.open(unsetSpec))
        val unsetBuf = ByteArray(128)
        assertEquals(128, unsetDs.read(unsetBuf, 0, unsetBuf.size))
        assertTrue(unsetBuf.all { it == 7.toByte() })
        unsetDs.close()
        assertEquals(1, unsetBackend.closedReaderCount.get())
    }

    @Test
    fun storageMediaDataSource_reads256KiBBlocksAndClosesReader() = runTest {
        val payload = ByteArray(600_000) { i -> (i % 251).toByte() }
        val backend = FakeSeekableBackend(libraryId = "vid1")
        backend.putFile("clip.mp4", payload)
        val reader = backend.openRandomAccess("clip.mp4")
        val mediaDs = StorageMediaDataSource(reader)

        assertEquals(payload.size.toLong(), mediaDs.size)
        val sample = ByteArray(1024)
        val n = mediaDs.readAt(300_000L, sample, 0, sample.size)
        assertEquals(1024, n)
        assertArrayEquals(payload.copyOfRange(300_000, 301_024), sample)
        // Aligned block 0 read (0 .. 524_288)
        assertEquals(0L to SeekableStorageDataSource.BLOCK_SIZE, backend.readCalls.single())

        mediaDs.close()
        assertEquals(1, backend.closedReaderCount.get())
    }

    @Test
    fun externalShareCache_evictsLruWithinBudget_andFileProviderPathsDeclaresExtShare() = runTest {
        val backend = FakeSeekableBackend(libraryId = "share1")
        val pathA = "ext://share1/photos/a.jpg"
        val pathB = "ext://share1/photos/b.jpg"
        val pathC = "ext://share1/photos/c.jpg"
        backend.putFile("photos/a.jpg", ByteArray(400) { 1 })
        backend.putFile("photos/b.jpg", ByteArray(400) { 2 })
        backend.putFile("photos/c.jpg", ByteArray(400) { 3 })
        val registry = StorageBackendRegistry().apply { register(backend) }

        val cacheDir = tempFolder.newFolder("ext_share")
        val cache = ExternalShareCache(cacheDir = cacheDir, backendRegistry = registry, maxBytes = 900L)

        val fileA = cache.getOrFetch(pathA)
        val fileB = cache.getOrFetch(pathB)
        assertNotNull(fileA)
        assertNotNull(fileB)
        assertEquals(800L, cache.currentTotalBytes())

        // Touch A so B becomes least-recently-used
        val hitA = cache.getOrFetch(pathA)
        assertNotNull(hitA)
        assertEquals(fileA!!.absolutePath, hitA!!.absolutePath)
        assertEquals(2, backend.openedStreamPaths.size) // A, B, no re-open on hit A

        // Fetch C -> budget 900 -> B must be evicted, A and C remain (800 bytes <= 900)
        val fileC = cache.getOrFetch(pathC)
        assertNotNull(fileC)
        assertTrue(cache.currentTotalBytes() <= 900L)
        assertEquals(2, cache.cachedFileCount())
        assertTrue(fileA.exists())
        assertFalse(fileB!!.exists())
        assertTrue(fileC!!.exists())

        // Verify FileProvider paths XML declares <cache-path name="ext_share" path="ext_share/" />
        val projectRoot = locateProjectRoot()
        val fileProviderXml = File(projectRoot, "app/src/main/res/xml/file_provider_paths.xml").readText()
        assertTrue(fileProviderXml.contains("""<cache-path name="ext_share" path="ext_share/" />"""))

        // Verify ExternalShareCache never calls filesystem mtime APIs
        val cacheSource = File(
            projectRoot,
            "app/src/main/java/com/renyxin/localalbum/core/storage/ExternalShareCache.kt",
        ).readText()
        assertFalse(cacheSource.contains(".lastModified("))
        assertFalse(cacheSource.contains(".setLastModified("))
    }

    @Test
    fun physicalFileDeletion_neverMarksExtPathAsMissing_andFailsClosed() = runTest {
        val extPath = "ext://lib1/DCIM/photo.jpg"
        val res = PhysicalFileDeletion.delete(listOf(extPath))
        assertTrue(res.deletedOrMissing.isEmpty())
        assertEquals(listOf(extPath), res.failed)
        val item = res.items.single()
        assertEquals(PhysicalFileDeletion.Outcome.FAILED, item.outcome)
        assertEquals("ExternalPathRequiresSyncEngine", item.errorType)
        assertEquals("EXTERNAL_UNSUPPORTED", item.errorCode)

        // SafTreeDelete must never claim or delete ext:// paths
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(SafTreeDelete.covers(context, android.net.Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM"), extPath))
        assertNull(SafTreeDelete.parseStorageFilePath(extPath))

        // PersistentDeletionService must never purge Room on ext:// paths
        val tombstoneDao = InMemoryTombstoneDao()
        val coordinator = mock(MediaDeletionCoordinator::class.java)
        val service = PersistentDeletionService(tombstoneDao, coordinator)
        val completed = service.delete(listOf(extPath), operation = DeletionTombstoneEntity.OP_USER_PERMANENT)
        assertTrue(completed.isEmpty())
        verifyNoInteractions(coordinator)
        val saved = tombstoneDao.getByKey(DeletionFailurePolicy.pathKey(extPath))
        assertNotNull(saved)
        assertEquals("EXTERNAL_UNSUPPORTED", saved!!.lastErrorCode)
    }

    @Test
    fun thumbnailIdentity_and_scanRootPolicy_preserveExtAndSmbUrisVerbatim() {
        val extUri = "ext://lib1/2026/Summer/a b#1%20.jpg"
        assertEquals(extUri, ThumbnailIdentity.canonicalizePath(extUri))

        val roots = listOf(
            "  ext://lib1  ",
            "smb://192.168.1.10/photos",
            "content://com.android.externalstorage.documents/tree/primary%3ADCIM",
            "ext://lib1",
        )
        val normalized = ScanRootPolicy.normalize(roots)
        assertEquals(
            listOf(
                "ext://lib1",
                "smb://192.168.1.10/photos",
                "content://com.android.externalstorage.documents/tree/primary%3ADCIM",
            ),
            normalized,
        )
    }

    @Test
    fun albumRepository_permanentlyDelete_and_clearTrash_partitionExtPathsAndFailClosedWhenUnwired() = runTest {
        val extPath = "ext://nas1/DCIM/ext_item.jpg"
        val missingLocal = "/nonexistent/localalbum_test_partition/local_gone.jpg"
        val tombstoneDao = InMemoryTombstoneDao()
        val coordinator = mock(MediaDeletionCoordinator::class.java)
        val deletionService = PersistentDeletionService(tombstoneDao, coordinator)
        val fakeMediaDao = FakeTrashMediaDao(listOf(extPath, missingLocal))
        val settingsRepo = mock(SettingsRepository::class.java)
        Mockito.`when`(settingsRepo.state).thenReturn(
            flowOf(SettingsState(scanRoots = emptyList(), ignoreDirNames = emptyList())),
        )

        // 1. Unwired ExternalTrashPurgePort: local purges, ext fails closed
        val repoUnwired = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = fakeMediaDao,
            deletionService = deletionService,
            mediaDeletionCoordinator = coordinator,
            externalTrashPurgePort = null,
        )
        try {
            val permResult = repoUnwired.permanentlyDelete(listOf(extPath, missingLocal))
            assertEquals(2, permResult.requested)
            assertEquals(1, permResult.completed)

            val clearUnwiredResult = repoUnwired.clearTrash()
            assertEquals(2, clearUnwiredResult.requested)
            assertEquals(1, clearUnwiredResult.completed)
        } finally {
            repoUnwired.dispose()
        }

        // 2. ReadOnlyDenied from ExternalTrashPurgePort: ext fails closed
        val readOnlyPort = object : ExternalTrashPurgePort {
            override suspend fun purgeExternalTrashItems(extPaths: List<String>) =
                ExternalTrashPurgePort.PurgeOutcome.ReadOnlyDenied(extPaths)
        }
        val repoReadOnly = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = fakeMediaDao,
            deletionService = deletionService,
            mediaDeletionCoordinator = coordinator,
            externalTrashPurgePort = readOnlyPort,
        )
        try {
            val readOnlyRes = repoReadOnly.permanentlyDelete(listOf(extPath))
            assertEquals(1, readOnlyRes.requested)
            assertEquals(0, readOnlyRes.completed)
        } finally {
            repoReadOnly.dispose()
        }

        // 3. Completed from ExternalTrashPurgePort: ext succeeds
        val seenExt = mutableListOf<String>()
        val writablePort = object : ExternalTrashPurgePort {
            override suspend fun purgeExternalTrashItems(extPaths: List<String>): ExternalTrashPurgePort.PurgeOutcome {
                seenExt += extPaths
                return ExternalTrashPurgePort.PurgeOutcome.Completed(purgedPaths = extPaths)
            }
        }
        val repoWritable = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = fakeMediaDao,
            deletionService = deletionService,
            mediaDeletionCoordinator = coordinator,
            externalTrashPurgePort = writablePort,
        )
        try {
            val writableRes = repoWritable.clearTrash()
            assertEquals(listOf(extPath), seenExt)
            assertEquals(2, writableRes.requested)
            assertEquals(2, writableRes.completed)
        } finally {
            repoWritable.dispose()
        }
    }

    @Test
    fun exifAndAigc_extractFromStream_forExternalMedia() = runTest {
        val backend = FakeSeekableBackend(libraryId = "meta1")
        val pngBytes = buildComfyPng("a portrait of a cat in studio lighting")
        backend.putFile("ai/comfy.png", pngBytes)
        // Minimal valid JPEG header bytes so ExifInterface parses stream cleanly
        val jpegBytes = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
            0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
            0xFF.toByte(), 0xD9.toByte(),
        )
        backend.putFile("photos/pic.jpg", jpegBytes)

        val registry = StorageBackendRegistry().apply { register(backend) }

        val aigc = AigcMetadataExtractor.extractFromPath("ext://meta1/ai/comfy.png", registry)
        assertNotNull(aigc)
        assertEquals("a portrait of a cat in studio lighting", aigc!!.prompt)

        val exif = ExifExtractor.extractFromPath("ext://meta1/photos/pic.jpg", registry)
        assertNotNull(exif)
        assertEquals("pic.jpg", exif!!.fileName)
        assertEquals(jpegBytes.size.toLong(), exif.fileSize)
    }

    @Test
    fun portableMediaCoilFetcher_prefersPortableWebpThumbnailBeforeOriginal() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = FakeSeekableBackend(libraryId = "coil1")
        val mediaKey = "a1b2c3d4" + "0".repeat(56)
        val thumbRel = MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, mediaKey)
        val thumbBytes = "WEBP_STUB_DATA".toByteArray()
        backend.putFile(thumbRel, thumbBytes)
        backend.putFile("DCIM/huge_original.jpg", ByteArray(4096) { 9 })
        val registry = StorageBackendRegistry().apply { register(backend) }

        val factory = PortableMediaCoilFetcher.Factory(
            context = context,
            backendRegistry = registry,
            mediaKeyLookup = { mediaKey },
        )
        val req = PortableMediaRequest(
            filePath = "ext://coil1/DCIM/huge_original.jpg",
            sizeClass = ThumbnailIdentity.SIZE_GRID,
        )
        val fetcher = factory.create(req, Options(context), ImageLoader.Builder(context).build())
        assertNotNull(fetcher)
        val result = fetcher!!.fetch() as SourceResult
        assertEquals("image/webp", result.mimeType)
        assertEquals(listOf(thumbRel), backend.openedStreamPaths)
        result.source.close()
    }

    @Test
    fun portableMediaCoilFetcher_cachesWebpThumbnailInDiskCacheAndAvoidsRepeatSmbAndDbLookups() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backend = FakeSeekableBackend(libraryId = "coilcache1")
        val mediaKey = "b2c3d4e5" + "0".repeat(56)
        val thumbRel = MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, mediaKey)
        val thumbBytes = "CACHED_WEBP_PAYLOAD".toByteArray()
        backend.putFile(thumbRel, thumbBytes)
        val registry = StorageBackendRegistry().apply { register(backend) }

        val lookupCalls = AtomicInteger(0)
        val factory = PortableMediaCoilFetcher.Factory(
            context = context,
            backendRegistry = registry,
            enableDiskCache = true,
            mediaKeyLookup = {
                lookupCalls.incrementAndGet()
                mediaKey
            },
        )
        val diskCacheDir = tempFolder.newFolder("coil_disk_cache")
        val imageLoader = ImageLoader.Builder(context)
            .diskCache {
                coil.disk.DiskCache.Builder()
                    .directory(diskCacheDir)
                    .maxSizeBytes(4L * 1024L * 1024L)
                    .build()
            }
            .build()
        try {
            val req = PortableMediaRequest(
                filePath = "ext://coilcache1/2026/cached.jpg",
                sizeClass = ThumbnailIdentity.SIZE_GRID,
            )
            // First fetch reads from backend and populates Coil DiskCache
            val fetcher1 = factory.create(req, Options(context), imageLoader)!!
            val res1 = fetcher1.fetch() as SourceResult
            assertEquals(coil.decode.DataSource.NETWORK, res1.dataSource)
            assertEquals(1, backend.openedStreamPaths.size)
            assertEquals(1, lookupCalls.get())
            res1.source.close()

            // Second fetch hits Coil DiskCache with ZERO additional SMB or DB lookups
            val fetcher2 = factory.create(req, Options(context), imageLoader)!!
            val res2 = fetcher2.fetch() as SourceResult
            assertEquals(coil.decode.DataSource.DISK, res2.dataSource)
            assertEquals("image/webp", res2.mimeType)
            assertEquals(1, backend.openedStreamPaths.size)
            assertEquals(1, lookupCalls.get())
            res2.source.close()
        } finally {
            imageLoader.shutdown()
        }
    }

    @Test
    fun portableSubSamplingImageSource_close_invokesOnCloseAtMostOnce() = runTest {
        val backend = FakeSeekableBackend(libraryId = "sub1")
        val pngBytes = ByteArrayOutputStream().use { baos ->
            val bmp = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
            bmp.recycle()
            baos.toByteArray()
        }
        backend.putFile("photos/hi.png", pngBytes)
        val registry = StorageBackendRegistry().apply { register(backend) }
        val shareCache = ExternalShareCache(tempFolder.newFolder("sub_share"), registry)

        val closeCountWithDecoder = AtomicInteger(0)
        val srcWithDecoder = PortableSubSamplingImageSource(
            extPath = "ext://sub1/photos/hi.png",
            backendRegistry = registry,
            shareCache = shareCache,
            onClose = Closeable { closeCountWithDecoder.incrementAndGet() },
        )
        runCatching { srcWithDecoder.decoder() }
        srcWithDecoder.close()
        srcWithDecoder.close()
        assertEquals(1, closeCountWithDecoder.get())

        val closeCountWithoutDecoder = AtomicInteger(0)
        val srcWithoutDecoder = PortableSubSamplingImageSource(
            extPath = "ext://sub1/photos/hi.png",
            backendRegistry = registry,
            shareCache = null,
            onClose = Closeable { closeCountWithoutDecoder.incrementAndGet() },
        )
        srcWithoutDecoder.close()
        srcWithoutDecoder.close()
        assertEquals(1, closeCountWithoutDecoder.get())
    }

    @Test
    fun seekableDataSource_read_wrapsRuntimeExceptionInIoException() {
        val throwingBackend = object : StorageBackend {
            override val libraryId: String = "rt1"
            override val channel: StorageChannel = StorageChannel.SMB
            override val isWritable: Boolean = false

            override suspend fun exists(relPath: String): Boolean = true
            override suspend fun stat(relPath: String): StorageFileStat? = null
            override suspend fun listFiles(relDir: String): List<StorageEntry> = emptyList()
            override suspend fun openInputStream(relPath: String): InputStream = ByteArrayInputStream(ByteArray(0))
            override suspend fun openRandomAccess(relPath: String): SeekableMediaReader = object : SeekableMediaReader {
                override val length: Long = 1024L
                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    throw SMBRuntimeException("Simulated SMB transport drop")
                }
                override fun close() = Unit
            }
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = Unit
            override suspend fun appendLine(relPath: String, line: String) = Unit
            override suspend fun deleteFile(relPath: String): Boolean = false
            override suspend fun probeWritable(): Boolean = false
        }
        val registry = StorageBackendRegistry().apply { register(throwingBackend) }
        val extPath = "ext://rt1/video.mp4"
        val ds = SeekableStorageDataSource(registry)
        ds.open(
            DataSpec.Builder()
                .setUri(SeekableStorageDataSource.toMedia3Uri(extPath))
                .setKey(extPath)
                .build(),
        )
        var caught: IOException? = null
        try {
            ds.read(ByteArray(64), 0, 64)
        } catch (io: IOException) {
            caught = io
        } finally {
            ds.close()
        }
        assertNotNull("Expected RuntimeException from readAt to be wrapped in IOException", caught)
        assertTrue(caught!!.cause is SMBRuntimeException)
    }

    private fun buildComfyPng(promptText: String): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val promptJson = """{"6":{"class_type":"CLIPTextEncode","inputs":{"text":"$promptText"}}}"""
        val textData = "prompt\u0000$promptJson".toByteArray(StandardCharsets.UTF_8)
        writePngChunk(dos, "tEXt", textData)
        writePngChunk(dos, "IEND", ByteArray(0))
        dos.flush()
        return baos.toByteArray()
    }

    private fun writePngChunk(dos: DataOutputStream, type: String, data: ByteArray) {
        dos.writeInt(data.size)
        val typeBytes = type.toByteArray(StandardCharsets.ISO_8859_1)
        dos.write(typeBytes)
        dos.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }
        dos.writeInt(crc.value.toInt())
    }

    private fun locateProjectRoot(): File =
        generateSequence(File(requireNotNull(System.getProperty("user.dir"))).absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main/res/xml/file_provider_paths.xml").isFile }
            ?: error("Unable to locate project root")

    private class InMemoryTombstoneDao : DeletionTombstoneDao() {
        private val store = LinkedHashMap<String, DeletionTombstoneEntity>()

        override suspend fun upsert(item: DeletionTombstoneEntity) {
            store[item.pathKey] = item
        }

        override suspend fun upsertAll(items: List<DeletionTombstoneEntity>) {
            items.forEach { store[it.pathKey] = it }
        }

        override suspend fun getByPathsChunk(paths: List<String>): List<DeletionTombstoneEntity> {
            val set = paths.toHashSet()
            return store.values.filter { it.filePath in set }
        }

        override suspend fun getByKey(pathKey: String): DeletionTombstoneEntity? = store[pathKey]
        override suspend fun deleteByKeys(pathKeys: List<String>): Int = 0
        override suspend fun clearForRestoreChunk(paths: List<String>): Int = 0
        override suspend fun markCompleted(pathKey: String, now: Long): Int = 1

        override suspend fun markFailed(
            pathKey: String,
            state: String,
            nextRetryAt: Long,
            errorType: String,
            errorCode: String?,
            errorMessage: String,
            now: Long,
        ): Int {
            store[pathKey]?.let {
                store[pathKey] = it.copy(
                    state = state,
                    attemptCount = it.attemptCount + 1,
                    nextRetryAt = nextRetryAt,
                    lastErrorType = errorType,
                    lastErrorCode = errorCode,
                    lastErrorMessage = errorMessage,
                    updatedAt = now,
                )
            }
            return 1
        }

        override suspend fun releaseExpiredLeases(now: Long): Int = 0
        override suspend fun dueKeys(now: Long, limit: Int): List<String> = emptyList()
        override suspend fun leaseKeys(keys: List<String>, now: Long, leaseUntil: Long, leaseToken: String): Int = 0
        override suspend fun leasedByToken(leaseToken: String): List<DeletionTombstoneEntity> = emptyList()
    }

    private class FakeTrashMediaDao(
        private val trashedPaths: List<String>,
    ) : MediaDao by mock(MediaDao::class.java) {
        override suspend fun getTrashedPathsAfter(afterPath: String, limit: Int): List<String> =
            trashedPaths.sorted().filter { it > afterPath }.take(limit)

        override suspend fun getSceneTypeStats(): List<com.renyxin.localalbum.data.db.dao.SceneTypeStat> = emptyList()
        override suspend fun getCount(): Int = 0
        override suspend fun getFavoriteCount(): Int = 0
        override suspend fun getTrashedCount(): Int = trashedPaths.size
        override suspend fun getDirectorySummaries(): List<com.renyxin.localalbum.data.db.dao.DirectorySummary> = emptyList()
    }

    @Test
    fun portableMediaCoilFetcher_rethrowsTransportErrorInsteadOfFallingBackToOriginal() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val requestedPaths = mutableListOf<String>()
        val backend = object : StorageBackend {
            override val libraryId: String = "lib-coil-err"
            override val channel: StorageChannel = StorageChannel.SMB
            override val isWritable: Boolean = false
            override suspend fun exists(relPath: String): Boolean = false
            override suspend fun stat(relPath: String): StorageFileStat? = null
            override suspend fun listFiles(relDir: String): List<StorageEntry> = emptyList()
            override suspend fun openInputStream(relPath: String): InputStream {
                requestedPaths.add(relPath)
                throw IOException("SMB read timed out")
            }
            override suspend fun openRandomAccess(relPath: String): SeekableMediaReader {
                throw UnsupportedOperationException()
            }
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = Unit
            override suspend fun writeStreamAtomic(relPath: String, inputProvider: suspend () -> InputStream) = Unit
            override suspend fun appendLine(relPath: String, line: String) = Unit
            override suspend fun deleteFile(relPath: String): Boolean = false
            override suspend fun probeWritable(): Boolean = false
        }
        val registry = StorageBackendRegistry().apply { register(backend) }
        val loader = ImageLoader.Builder(ctx).build()
        val factory = PortableMediaCoilFetcher.Factory(ctx, registry) { "0123456789abcdef0123456789abcdef" }
        val fetcher = factory.create(
            PortableMediaRequest(
                filePath = "ext://lib-coil-err/DCIM/large_photo.jpg",
                sizeClass = ThumbnailIdentity.SIZE_GRID,
                mediaKey = "0123456789abcdef0123456789abcdef",
            ),
            Options(ctx),
            loader,
        )!!

        val thrown = runCatching { fetcher.fetch() }.exceptionOrNull()
        assertTrue("Expected transport IOException to propagate", thrown is IOException)
        assertEquals(listOf(".localalbum/thumbs/grid/01/23/0123456789abcdef0123456789abcdef.webp"), requestedPaths)
    }
}
