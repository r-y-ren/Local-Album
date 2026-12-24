package com.renyxin.localalbum.core.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import coil.decode.DataSource
import coil.fetch.SourceResult
import coil.request.Options
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class ThumbPackStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun syncAndConcurrentPread_secondSyncIsZeroBytes() = runBlocking {
        val libId = "lib-pack"
        val key1 = "1".repeat(64)
        val key2 = "2".repeat(64)
        val fk1 = "a".repeat(64)
        val blob1 = ByteArray(1_200) { (it % 251).toByte() }
        val blob2 = ByteArray(2_400) { ((it * 3) % 251).toByte() }
        val faceBlob = ByteArray(600) { ((it + 17) % 251).toByte() }

        val (faceSpec, faceFiles) = buildPack(
            packId = "faces_l1_0001",
            kind = "faces",
            entries = listOf(fk1 to faceBlob),
            newestCapturedAtMs = 0L,
        )
        val (gridSpec, gridFiles) = buildPack(
            packId = "grid_l1_0001",
            kind = "grid",
            entries = listOf(key2 to blob2, key1 to blob1),
            newestCapturedAtMs = 2_000L,
        )
        val manifest = ThumbPackManifest(
            libraryId = libId,
            packVersion = "p_1_0001",
            createdAtMs = 1L,
            packs = listOf(faceSpec, gridSpec),
        )
        val allFiles = LinkedHashMap<String, ByteArray>().apply {
            putAll(faceFiles)
            putAll(gridFiles)
            put(ThumbPackStore.MANIFEST_REL, manifest.toJson().toByteArray(StandardCharsets.UTF_8))
        }
        val reads = AtomicInteger(0)
        val backend = FakeBackend(libId, allFiles, onStreamRead = { rel ->
            if (rel.endsWith(".tpack")) reads.incrementAndGet()
        })

        val store = ThumbPackStore(tempFolder.newFolder("packs_root"))
        store.initialize()

        val first = store.syncLibraryPacks(libId, backend, maxWay1Bytes = 64L * 1024L * 1024L)
        assertTrue(first.hasRemotePacks)
        assertEquals(2, first.downloadedPacks)
        assertEquals(3, first.readyEntries)
        assertEquals(2, reads.get())

        // Verify zero-unpack concurrent FileChannel.read (`pread`).
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..32).map { i ->
                pool.submit(
                    Callable {
                        when (i % 3) {
                            0 -> store.readLocalThumbBytes(libId, "faces", fk1) to faceBlob
                            1 -> store.readLocalThumbBytes(libId, "grid", key1) to blob1
                            else -> store.readLocalThumbBytes(libId, "grid", key2) to blob2
                        }
                    },
                )
            }
            for (f in futures) {
                val (actual, expected) = f.get()
                assertNotNull(actual)
                assertArrayEquals(expected, actual)
            }
        } finally {
            pool.shutdownNow()
        }

        // Second sync with unchanged manifest transfers ZERO .tpack bytes.
        val second = store.syncLibraryPacks(libId, backend, maxWay1Bytes = 64L * 1024L * 1024L)
        assertEquals(0, second.downloadedPacks)
        assertEquals(2, reads.get())
    }

    @Test
    fun waitForInitialize_blocksUntilInitializeCompletes_andFastPathSkipsTidxReads() = runBlocking {
        val libId = "lib-fastpath"
        val key = "7".repeat(64)
        val blob = ByteArray(512) { 42 }
        val (spec, files) = buildPack("grid_l1_0001", "grid", listOf(key to blob), 1_000L)
        val manifest = ThumbPackManifest(
            libraryId = libId,
            packVersion = "p_fast_0001",
            createdAtMs = 1L,
            packs = listOf(spec),
        )
        val allFiles = LinkedHashMap<String, ByteArray>().apply {
            putAll(files)
            put(ThumbPackStore.MANIFEST_REL, manifest.toJson().toByteArray(StandardCharsets.UTF_8))
        }
        val idxReads = AtomicInteger(0)
        val packReads = AtomicInteger(0)
        val backend = FakeBackend(libId, allFiles, onStreamRead = { rel ->
            if (rel.endsWith(".tidx")) idxReads.incrementAndGet()
            if (rel.endsWith(".tpack")) packReads.incrementAndGet()
        })

        val store = ThumbPackStore(tempFolder.newFolder("packs_wait"), waitForInitialize = true)
        val waited = java.util.concurrent.atomic.AtomicBoolean(false)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit {
                runBlocking {
                    store.awaitInitialized()
                    waited.set(true)
                }
            }
            Thread.sleep(60L)
            assertFalse("awaitInitialized must block before initialize()", waited.get())
            store.initialize()
            future.get()
            assertTrue(waited.get())
        } finally {
            pool.shutdownNow()
        }

        val revBefore = store.revision.value
        val first = store.syncLibraryPacks(libId, backend, maxWay1Bytes = 10L * 1024L * 1024L)
        assertEquals(1, first.downloadedPacks)
        assertEquals("p_fast_0001", first.packVersion)
        assertTrue("revision must bump after pack download", store.revision.value > revBefore)
        assertEquals(1, idxReads.get())
        assertEquals(1, packReads.get())

        // Second sync with identical packVersion takes the fast path: zero .tidx and zero .tpack reads!
        val second = store.syncLibraryPacks(libId, backend, maxWay1Bytes = 10L * 1024L * 1024L)
        assertEquals(0, second.downloadedPacks)
        assertEquals(1, second.localPacks)
        assertEquals("p_fast_0001", second.packVersion)
        assertEquals(1, idxReads.get())
        assertEquals(1, packReads.get())
    }

    @Test
    fun incrementalL0_shadowsOlderL1Entry_onDuplicateKey() = runBlocking {
        val libId = "lib-lsm"
        val key = "4".repeat(64)
        val oldBlob = ByteArray(400) { 1 }
        val newBlob = ByteArray(450) { 9 }

        val (l1Spec, l1Files) = buildPack("grid_l1_0001", "grid", listOf(key to oldBlob), 1_000L)
        val (l0Spec, l0Files) = buildPack("grid_inc_0002", "grid", listOf(key to newBlob), 2_000L)
        val manifest = ThumbPackManifest(
            libraryId = libId,
            packVersion = "p_2_0001",
            createdAtMs = 2L,
            packs = listOf(l0Spec, l1Spec),
        )
        val files = LinkedHashMap<String, ByteArray>().apply {
            putAll(l0Files)
            putAll(l1Files)
            put(ThumbPackStore.MANIFEST_REL, manifest.toJson().toByteArray(StandardCharsets.UTF_8))
        }
        val store = ThumbPackStore(tempFolder.newFolder("packs_lsm"))
        store.initialize()
        store.syncLibraryPacks(libId, FakeBackend(libId, files), maxWay1Bytes = 10L * 1024L * 1024L)

        assertArrayEquals(newBlob, store.readLocalThumbBytes(libId, "grid", key))
    }

    @Test
    fun trimToBudget_evictsOldestGridPack_preservesTidxAndFaces_andRemoteReadAtWorks() = runBlocking {
        val libId = "lib-trim"
        val clock = AtomicLong(1_000L)
        val faceKey = "f".repeat(64)
        val oldKey = "1".repeat(64)
        val newKey = "2".repeat(64)
        val faceBlob = validWebpPayload(500, 7)
        val oldBlob = validWebpPayload(2_000, 3)
        val newBlob = validWebpPayload(2_000, 5)

        val (faceSpec, faceFiles) = buildPack("faces_l1_0001", "faces", listOf(faceKey to faceBlob), 0L)
        val (newSpec, newFiles) = buildPack("grid_l1_0002", "grid", listOf(newKey to newBlob), 5_000L)
        val (oldSpec, oldFiles) = buildPack("grid_l1_0001", "grid", listOf(oldKey to oldBlob), 1_000L)
        val manifest = ThumbPackManifest(
            libraryId = libId,
            packVersion = "p_3_0001",
            createdAtMs = 3L,
            packs = listOf(faceSpec, newSpec, oldSpec),
        )
        val files = LinkedHashMap<String, ByteArray>().apply {
            putAll(faceFiles)
            putAll(newFiles)
            putAll(oldFiles)
            put(ThumbPackStore.MANIFEST_REL, manifest.toJson().toByteArray(StandardCharsets.UTF_8))
        }
        val rangeReads = AtomicInteger(0)
        val backend = FakeBackend(libId, files, onRangeRead = { rangeReads.incrementAndGet() })
        val store = ThumbPackStore(tempFolder.newFolder("packs_trim"), clockMs = { clock.incrementAndGet() })
        store.initialize()
        store.syncLibraryPacks(libId, backend, maxWay1Bytes = 10L * 1024L * 1024L)

        // Touch newKey so oldSpec has older lastAccessMs.
        assertNotNull(store.readLocalThumbBytes(libId, "grid", newKey))

        // Trim so only faces + one grid pack fit.
        val target = faceSpec.packBytes + newSpec.packBytes
        store.trimToBudget(target)

        assertTrue(store.hasLocalThumb(libId, "faces", faceKey))
        assertTrue(store.hasLocalThumb(libId, "grid", newKey))
        assertFalse(store.hasLocalThumb(libId, "grid", oldKey))
        assertNull(store.readLocalThumbBytes(libId, "grid", oldKey))

        // Evicted oldKey still readable in ONE remote SMB readAt() using retained .tidx!
        val remoteFetched = store.readRemoteThumbBytes(backend, libId, "grid", oldKey)
        assertArrayEquals(oldBlob, remoteFetched)
        assertEquals(1, rangeReads.get())

        // Verify PortableMediaCoilFetcher serves local offline AND remote readAt when evicted.
        val context = ApplicationProvider.getApplicationContext<Context>()
        val emptyRegistry = StorageBackendRegistry()
        val offlineFetcher = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest(
                filePath = "ext://$libId/new.jpg",
                sizeClass = ThumbnailIdentity.SIZE_GRID,
                mediaKey = newKey,
            ),
            backendRegistryProvider = { emptyRegistry },
            mediaKeyLookup = { null },
            options = Options(context),
            thumbPackStoreProvider = { store },
        )
        val offlineResult = offlineFetcher.fetch() as SourceResult
        assertEquals(DataSource.DISK, offlineResult.dataSource)
        assertArrayEquals(newBlob, offlineResult.source.source().readByteArray())

        val onlineRegistry = StorageBackendRegistry().apply { register(backend) }
        val onlineEvictedFetcher = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest(
                filePath = "ext://$libId/old.jpg",
                sizeClass = ThumbnailIdentity.SIZE_GRID,
                mediaKey = oldKey,
            ),
            backendRegistryProvider = { onlineRegistry },
            mediaKeyLookup = { null },
            options = Options(context),
            thumbPackStoreProvider = { store },
        )
        val onlineResult = onlineEvictedFetcher.fetch() as SourceResult
        assertEquals(DataSource.NETWORK, onlineResult.dataSource)
        assertArrayEquals(oldBlob, onlineResult.source.source().readByteArray())
        assertEquals(2, rangeReads.get())
    }

    @Test
    fun syncLibraryPacks_rejectsCorruptSha256FailClosed() = runBlocking {
        val libId = "lib-corrupt"
        val key = "9".repeat(64)
        val blob = ByteArray(256) { 2 }
        val (spec, files) = buildPack("grid_l1_0001", "grid", listOf(key to blob), 1_000L)
        val corruptPack = files.getValue(spec.packRelPath).copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
        val manifest = ThumbPackManifest(
            libraryId = libId,
            packVersion = "p_9_0001",
            createdAtMs = 9L,
            packs = listOf(spec),
        )
        val allFiles = LinkedHashMap<String, ByteArray>().apply {
            putAll(files)
            put(spec.packRelPath, corruptPack)
            put(ThumbPackStore.MANIFEST_REL, manifest.toJson().toByteArray(StandardCharsets.UTF_8))
        }
        val root = tempFolder.newFolder("packs_corrupt")
        val store = ThumbPackStore(root)
        store.initialize()
        val res = store.syncLibraryPacks(libId, FakeBackend(libId, allFiles), maxWay1Bytes = 10L * 1024L * 1024L)
        assertEquals(0, res.downloadedPacks)
        assertEquals(0, res.localPacks)
        assertFalse(store.hasLocalThumb(libId, "grid", key))
        assertFalse(File(root, "$libId/.tmp_${spec.packId}.tpack").exists())
    }

    private fun validWebpPayload(size: Int, fill: Byte): ByteArray {
        val out = ByteArray(size.coerceAtLeast(16)) { fill }
        val header = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(header, 0, out, 0, header.size)
        return out
    }

    private fun buildPack(
        packId: String,
        kind: String,
        entries: List<Pair<String, ByteArray>>,
        newestCapturedAtMs: Long,
    ): Pair<ThumbPackSpec, Map<String, ByteArray>> {
        val packOut = java.io.ByteArrayOutputStream()
        packOut.write(ThumbPackStore.PACK_MAGIC)
        val idxSb = StringBuilder("# LATI 1\n")
        var offset = ThumbPackStore.PACK_MAGIC.size.toLong()
        for ((k, data) in entries) {
            packOut.write(data)
            idxSb.append(k).append('\t').append(offset).append('\t').append(data.size).append('\n')
            offset += data.size
        }
        val packBytes = packOut.toByteArray()
        val idxBytes = idxSb.toString().toByteArray(StandardCharsets.UTF_8)
        val packRel = ".localalbum/thumbs/packs/$packId.tpack"
        val idxRel = ".localalbum/thumbs/packs/$packId.tidx"
        val spec = ThumbPackSpec(
            packId = packId,
            kind = kind,
            packRelPath = packRel,
            packSha256 = sha256(packBytes),
            packBytes = packBytes.size.toLong(),
            idxRelPath = idxRel,
            idxSha256 = sha256(idxBytes),
            idxBytes = idxBytes.size.toLong(),
            entryCount = entries.size,
            newestCapturedAtMs = newestCapturedAtMs,
        )
        return spec to mapOf(packRel to packBytes, idxRel to idxBytes)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class FakeBackend(
        override val libraryId: String,
        private val files: Map<String, ByteArray>,
        private val onStreamRead: (String) -> Unit = {},
        private val onRangeRead: (String) -> Unit = {},
    ) : StorageBackend {
        override val channel: StorageChannel = StorageChannel.SMB
        override val isWritable: Boolean = false
        override suspend fun exists(relPath: String): Boolean = relPath in files || files.keys.any { it.startsWith("$relPath/") }
        override suspend fun stat(relPath: String): StorageFileStat? =
            files[relPath]?.let { StorageFileStat(relPath, false, it.size.toLong(), 100L) }
        override suspend fun listFiles(relDir: String): List<StorageEntry> = emptyList()
        override suspend fun openInputStream(relPath: String): InputStream {
            val bytes = files[relPath] ?: throw java.io.FileNotFoundException(relPath)
            onStreamRead(relPath)
            return ByteArrayInputStream(bytes)
        }
        override suspend fun openRandomAccess(relPath: String): SeekableMediaReader {
            val bytes = files[relPath] ?: throw java.io.FileNotFoundException(relPath)
            onRangeRead(relPath)
            return object : SeekableMediaReader {
                override val length: Long = bytes.size.toLong()
                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    if (offset >= bytes.size) return -1
                    val n = minOf(length, bytes.size - offset.toInt())
                    System.arraycopy(bytes, offset.toInt(), buffer, destOffset, n)
                    return n
                }
                override fun close() = Unit
            }
        }
        override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = error("unused")
        override suspend fun appendLine(relPath: String, line: String) = error("unused")
        override suspend fun deleteFile(relPath: String): Boolean = false
        override suspend fun probeWritable(): Boolean = false
    }
}
