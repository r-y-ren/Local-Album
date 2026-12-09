package com.renyxin.localalbum.core.album

import com.renyxin.localalbum.core.model.DirectoryNode
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.data.db.dao.DirectorySummary
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class AlbumBuilderTest {
    @Test
    fun `only leaf directories become albums`() {
        val media = listOf(
            MediaItem(
                id = "1",
                filePath = "/root/a/b/1.jpg",
                fileName = "1.jpg",
                type = MediaType.IMAGE,
                capturedAt = Instant.parse("2026-01-01T00:00:00Z"),
                modifiedAt = Instant.parse("2026-01-01T00:00:00Z"),
            ),
        )

        val root = DirectoryNode(
            path = "/root",
            name = "root",
            parentPath = null,
            children = listOf(
                DirectoryNode(
                    path = "/root/a",
                    name = "a",
                    parentPath = "/root",
                    children = listOf(
                        DirectoryNode(
                            path = "/root/a/b",
                            name = "b",
                            parentPath = "/root/a",
                            children = emptyList(),
                            mediaItems = media,
                        ),
                    ),
                    mediaItems = emptyList(),
                ),
            ),
            mediaItems = emptyList(),
        )

        val albums = AlbumBuilder().buildFromDirectoryTree(listOf(root))

        assertEquals(1, albums.size)
        assertEquals("b", albums.first().name)
        assertEquals("/root/a/b", albums.first().directoryPath)
    }
    @Test
    fun `directory summaries build lightweight hierarchy without media entities`() {
        val summaries = listOf(
            DirectorySummary(
                parentPath = "/storage/DCIM/Camera",
                mediaCount = 120_000,
                latestCapturedAtMs = 1_700_000_000_000L,
                coverThumbnailPath = "/cache/camera.webp",
                coverFilePath = "/storage/DCIM/Camera/latest.jpg",
            ),
            DirectorySummary(
                parentPath = "/storage/DCIM/Screenshots",
                mediaCount = 42,
                latestCapturedAtMs = 1_600_000_000_000L,
                coverThumbnailPath = null,
                coverFilePath = "/storage/DCIM/Screenshots/latest.png",
            ),
        )

        val (tree, leaves) = AlbumBuilder().buildFromDirectorySummaries(
            summaries = summaries,
            roots = listOf("/storage/DCIM"),
        )

        assertEquals(1, tree.size)
        assertEquals("/storage/DCIM", tree.single().directoryPath)
        assertEquals(120_042, tree.single().totalMediaCount)
        assertEquals(2, leaves.size)
        assertEquals(120_000, leaves.first { it.name == "Camera" }.mediaCount)
        assertEquals(emptyList<MediaItem>(), leaves.first().mediaItems)
        assertEquals("/cache/camera.webp", leaves.first { it.name == "Camera" }.coverPath)
        assertEquals(
            mapOf("/cache/camera.webp" to "/storage/DCIM/Camera/latest.jpg"),
            leaves.first { it.name == "Camera" }.summaryCoverFallbackPaths,
        )
        assertEquals(emptyMap<String, String>(), leaves.first { it.name == "Screenshots" }.summaryCoverFallbackPaths)
    }

    @Test
    fun `buildFromDirectorySummaries keeps external roots alongside local scanRoots and applies volume alias`() {
        val summaries = listOf(
            DirectorySummary(
                parentPath = "/storage/DCIM/Camera",
                mediaCount = 6,
                latestCapturedAtMs = 1_700_000_000_000L,
                coverThumbnailPath = null,
                coverFilePath = "/storage/DCIM/Camera/local.jpg",
            ),
            DirectorySummary(
                parentPath = "ext://lib-5ee294fc47384d1e",
                mediaCount = 19,
                latestCapturedAtMs = 1_710_000_000_000L,
                coverThumbnailPath = null,
                coverFilePath = "ext://lib-5ee294fc47384d1e/a.jpg",
            ),
            DirectorySummary(
                parentPath = "ext://lib-5ee294fc47384d1e/archived",
                mediaCount = 6,
                latestCapturedAtMs = 1_720_000_000_000L,
                coverThumbnailPath = null,
                coverFilePath = "ext://lib-5ee294fc47384d1e/archived/b.jpg",
            ),
            DirectorySummary(
                parentPath = "ext://lib-nested/2026/trip",
                mediaCount = 3,
                latestCapturedAtMs = 1_705_000_000_000L,
                coverThumbnailPath = null,
                coverFilePath = "ext://lib-nested/2026/trip/c.jpg",
            ),
        )

        val (tree, _) = AlbumBuilder().buildFromDirectorySummaries(
            summaries = summaries,
            roots = listOf("/storage/DCIM"),
            sortMode = 0,
            volumeAliases = mapOf(
                "lib-5ee294fc47384d1e" to "Samsung T7",
                "lib-nested" to "Travel SSD",
            ),
        )

        assertEquals(3, tree.size)
        val t7 = tree.first { it.directoryPath == "ext://lib-5ee294fc47384d1e" }
        assertEquals("Samsung T7", t7.name)
        assertEquals(19, t7.directMediaCount)
        assertEquals(25, t7.totalMediaCount)
        assertEquals(listOf("archived"), t7.children.map { it.name })

        val nested = tree.first { it.directoryPath == "ext://lib-nested" }
        assertEquals("Travel SSD", nested.name)
        assertEquals(0, nested.directMediaCount)
        assertEquals(3, nested.totalMediaCount)
        assertEquals("2026", nested.children.single().name)
        assertEquals("trip", nested.children.single().children.single().name)
    }
}
