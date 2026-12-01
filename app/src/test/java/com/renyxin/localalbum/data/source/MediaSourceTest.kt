package com.renyxin.localalbum.data.source

import android.content.Context
import com.renyxin.localalbum.core.index.HybridIndexer
import com.renyxin.localalbum.core.index.IgnorePatternMatcher
import com.renyxin.localalbum.core.index.ScanRootPolicy
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.thumbnail.ThumbnailSpec
import com.renyxin.localalbum.data.db.dao.MediaDao
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant

class MediaSourceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val mediaSource = MediaSource(context = null)

    @Test
    fun `parseVideoMetadataDate parses ISO basic extended and EXIF formats and rejects epoch sentinels`() {
        assertEquals(
            Instant.parse("2026-04-20T15:30:45Z"),
            mediaSource.parseVideoMetadataDate("20260420T153045Z"),
        )
        assertEquals(
            Instant.parse("2026-04-20T15:30:45.123Z"),
            mediaSource.parseVideoMetadataDate("20260420T153045.123Z"),
        )
        assertEquals(
            Instant.parse("2026-04-20T15:30:45Z"),
            mediaSource.parseVideoMetadataDate("20260420T153045"),
        )
        assertEquals(
            Instant.parse("2026-04-20T07:30:45Z"),
            mediaSource.parseVideoMetadataDate("20260420T153045+0800"),
        )
        assertEquals(
            Instant.parse("2026-04-20T07:30:45Z"),
            mediaSource.parseVideoMetadataDate("2026-04-20T15:30:45+08:00"),
        )
        assertEquals(
            Instant.parse("2026-04-20T15:30:45Z"),
            mediaSource.parseVideoMetadataDate("2026-04-20T15:30:45Z\u0000"),
        )
        assertTrue(mediaSource.parseVideoMetadataDate("2026:04:20 15:30:45") != null)

        // Sentinels and invalid values rejected -> caller falls back to file.lastModified()
        assertNull(mediaSource.parseVideoMetadataDate("19040101T000000.000Z"))
        assertNull(mediaSource.parseVideoMetadataDate("19700101T000000.000Z"))
        assertNull(mediaSource.parseVideoMetadataDate("0000:00:00 00:00:00"))
        assertNull(mediaSource.parseVideoMetadataDate("invalid"))
        assertNull(mediaSource.parseVideoMetadataDate(""))
    }

    @Test
    fun `isFileCorrupted returns false for readable media and true for missing empty unreadable or throwing probes`() {
        val missing = File(tempFolder.root, "missing.jpg")
        val dir = tempFolder.newFolder("not_a_file")
        val emptyFile = tempFolder.newFile("empty.jpg")
        val txtFile = tempFolder.newFile("notes.txt").apply { writeText("hello") }
        val imgFile = tempFolder.newFile("photo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val vidFile = tempFolder.newFile("clip.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        assertTrue(mediaSource.isFileCorrupted(missing, probeImageReadable = { true }, probeVideoReadable = { true }))
        assertTrue(mediaSource.isFileCorrupted(dir, probeImageReadable = { true }, probeVideoReadable = { true }))
        assertTrue(mediaSource.isFileCorrupted(emptyFile, probeImageReadable = { true }, probeVideoReadable = { true }))
        assertFalse(mediaSource.isFileCorrupted(txtFile, type = null, probeImageReadable = { false }, probeVideoReadable = { false }))

        assertFalse(mediaSource.isFileCorrupted(imgFile, MediaType.IMAGE, probeImageReadable = { true }, probeVideoReadable = { false }))
        assertTrue(mediaSource.isFileCorrupted(imgFile, MediaType.IMAGE, probeImageReadable = { false }, probeVideoReadable = { true }))
        assertTrue(mediaSource.isFileCorrupted(imgFile, MediaType.IMAGE, probeImageReadable = { error("boom") }, probeVideoReadable = { true }))

        assertFalse(mediaSource.isFileCorrupted(vidFile, MediaType.VIDEO, probeImageReadable = { false }, probeVideoReadable = { true }))
        assertTrue(mediaSource.isFileCorrupted(vidFile, MediaType.VIDEO, probeImageReadable = { true }, probeVideoReadable = { false }))
        assertTrue(mediaSource.isFileCorrupted(vidFile, MediaType.VIDEO, probeImageReadable = { true }, probeVideoReadable = { error("boom") }))
    }

    @Test
    fun `isAllowedMediaFile applies ignore rules nomedia nested roots and populates cache`() {
        val root = tempFolder.newFolder("scan_root")
        val hiddenFile = File(File(root, ".hidden").apply { mkdirs() }, "a.jpg").apply { createNewFile() }
        val thumbFile = File(File(root, "THUMBNAILS").apply { mkdirs() }, "b.jpg").apply { createNewFile() }
        val cacheDirFile = File(File(root, "cache_tmp").apply { mkdirs() }, "c.jpg").apply { createNewFile() }
        val noMediaDir = File(root, "Secret").apply { mkdirs() }
        File(noMediaDir, ".nomedia").createNewFile()
        val secretFile = File(noMediaDir, "d.jpg").apply { createNewFile() }
        val normalDir = File(root, "Camera").apply { mkdirs() }
        val ok1 = File(normalDir, "1.jpg").apply { createNewFile() }
        val ok2 = File(normalDir, "2.jpg").apply { createNewFile() }

        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath))
        val patterns = IgnorePatternMatcher.compile(listOf("^cache_"))
        val cache = HashMap<String, Boolean>()

        assertFalse(mediaSource.isAllowedMediaFile(hiddenFile, roots, false, patterns, cache))
        assertFalse(mediaSource.isAllowedMediaFile(thumbFile, roots, false, patterns, cache))
        assertFalse(mediaSource.isAllowedMediaFile(cacheDirFile, roots, false, patterns, cache))
        assertFalse(mediaSource.isAllowedMediaFile(secretFile, roots, false, patterns, cache))
        assertTrue(mediaSource.isAllowedMediaFile(secretFile, roots, true, patterns))
        assertTrue(mediaSource.isAllowedMediaFile(ok1, roots, false, patterns, cache))
        assertTrue(mediaSource.isAllowedMediaFile(ok2, roots, false, patterns, cache))
        assertEquals(true, cache[normalDir.canonicalPath])

        val nestedRoots = ScanRootPolicy.normalize(listOf(root.absolutePath, noMediaDir.absolutePath))
        assertTrue(mediaSource.isAllowedMediaFile(secretFile, nestedRoots, false, patterns))
    }

    @Test
    fun `pre-1970 negative lastModified clamps to zero across buildMediaItem thumbnailCacheFileName and toEntity`() {
        val cacheDir = tempFolder.newFolder("cache")
        val mockContext = mock(Context::class.java)
        `when`(mockContext.cacheDir).thenReturn(cacheDir)
        val sourceWithCache = MediaSource(context = mockContext)

        val pre1970File = tempFolder.newFile("pre1970.gif").apply {
            writeBytes(byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61))
        }
        Files.setLastModifiedTime(pre1970File.toPath(), FileTime.fromMillis(-86_400_000L))
        assertTrue("Expected negative POSIX mtime on disk", pre1970File.lastModified() < 0L)

        val cacheFileName = sourceWithCache.thumbnailCacheFileName(pre1970File, ThumbnailSpec.SIZE_GRID)
        assertTrue(cacheFileName.endsWith("_grid_v${ThumbnailSpec.CACHE_FORMAT_VERSION}.webp"))

        val item = sourceWithCache.buildMediaItem(pre1970File, MediaType.IMAGE, cache = null)
        assertEquals(0L, item.modifiedAt.toEpochMilli())
        assertEquals(6L, item.fileSize)

        // MediaItem.toEntity also clamps negative modifiedAt and fileSize to 0L
        val indexer = HybridIndexer(
            context = mockContext,
            profileId = "full",
            mediaDao = mock(MediaDao::class.java),
        )
        val negativeItem = MediaItem(
            id = "neg-1",
            filePath = pre1970File.absolutePath,
            fileName = pre1970File.name,
            type = MediaType.IMAGE,
            capturedAt = Instant.ofEpochMilli(1_000L),
            modifiedAt = Instant.ofEpochMilli(-86_400_000L),
            fileSize = -128L,
        )
        val entity = with(indexer) { negativeItem.toEntity() }
        assertEquals(0L, entity.modifiedAtMs)
        assertEquals(0L, entity.fileSize)
    }

    @Test
    fun `parseVideoMetadataDate and parseExifDateTime strictly reject impossible calendar dates while allowing leap days`() {
        // Impossible calendar dates must return null instead of clamping under ResolverStyle.SMART
        assertNull(mediaSource.parseVideoMetadataDate("20260230T000000Z"))
        assertNull(mediaSource.parseVideoMetadataDate("20260230T000000"))
        assertNull(mediaSource.parseVideoMetadataDate("2026-02-30T00:00:00Z"))
        assertNull(mediaSource.parseVideoMetadataDate("2026-02-30T00:00:00"))
        assertNull(mediaSource.parseVideoMetadataDate("2026:02:30 00:00:00"))
        assertNull(mediaSource.parseVideoMetadataDate("20260431T120000Z"))
        assertNull(mediaSource.parseVideoMetadataDate("20260229T120000Z"))
        assertNull(mediaSource.parseExifDateTime("2026:02:30 00:00:00"))
        assertNull(mediaSource.parseExifDateTime("2026-04-31 12:00:00"))
        assertNull(mediaSource.parseExifDateTime("2026:02:29 12:00:00"))

        // Valid leap day (2024) still parses cleanly
        assertEquals(
            Instant.parse("2024-02-29T12:00:00Z"),
            mediaSource.parseVideoMetadataDate("20240229T120000Z"),
        )
        assertEquals(
            Instant.parse("2024-02-29T12:00:00Z"),
            mediaSource.parseVideoMetadataDate("2024-02-29T12:00:00Z"),
        )
        assertNotNull(mediaSource.parseExifDateTime("2024:02:29 12:00:00"))
    }
}
