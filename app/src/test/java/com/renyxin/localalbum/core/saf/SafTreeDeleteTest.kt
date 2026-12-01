package com.renyxin.localalbum.core.saf

import androidx.documentfile.provider.DocumentFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class SafTreeDeleteTest {

    @Test
    fun `primary root grant matches direct and deeply nested files`() {
        assertEquals(
            listOf("a.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("primary:", "/storage/emulated/0/a.jpg"),
        )
        assertEquals(
            listOf("DCIM", "Camera", "a.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("primary:", "/storage/emulated/0/DCIM/Camera/a.jpg"),
        )
    }

    @Test
    fun `nested subfolder grant matches direct and deeper descendants`() {
        assertEquals(
            listOf("a.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("primary:Pictures/Secret", "/storage/emulated/0/Pictures/Secret/a.jpg"),
        )
        assertEquals(
            listOf("Sub", "Deep", "b.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("primary:Pictures/Secret", "/storage/emulated/0/Pictures/Secret/Sub/Deep/b.jpg"),
        )
    }

    @Test
    fun `handles trailing slash and decoded special characters`() {
        assertEquals(
            listOf("a.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("primary:Pictures/Secret/", "/storage/emulated/0/Pictures/Secret/a.jpg"),
        )
        assertEquals(
            listOf("photo #2.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree(
                "primary:Pictures/My Folder/café #1",
                "/storage/emulated/0/Pictures/My Folder/café #1/photo #2.jpg",
            ),
        )
    }

    @Test
    fun `rejects sibling prefix and ancestor name collisions preventing wrong-file deletion`() {
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("primary:DCIM", "/storage/emulated/0/DCIM2/a.jpg"))
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("primary:Backup/DCIM", "/storage/emulated/0/DCIM/a.jpg"))
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("primary:Pictures/Secret", "/storage/emulated/0/Pictures/Secret"))
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("primary:Pictures/Secret", "/storage/emulated/0/Pictures/a.jpg"))
    }

    @Test
    fun `supports removable SD card multi-user sdcard and home Documents grants`() {
        assertEquals(
            listOf("a.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("1234-5678:DCIM/Sub", "/storage/1234-5678/DCIM/Sub/a.jpg"),
        )
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("1234-5678:DCIM/Sub", "/storage/emulated/0/DCIM/Sub/a.jpg"))
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("1234-5678:DCIM/Sub", "/storage/9999-8888/DCIM/Sub/a.jpg"))

        assertEquals(
            listOf("a.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("primary:DCIM", "/sdcard/DCIM/a.jpg"),
        )
        assertEquals(
            listOf("a.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("primary:DCIM", "/storage/emulated/10/DCIM/a.jpg"),
        )
        assertEquals(
            listOf("a.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("primary:DCIM", "/storage/self/primary/DCIM/a.jpg"),
        )
        assertEquals(
            listOf("a.jpg"),
            SafTreeDelete.relativeSegmentsUnderTree("home:Private", "/storage/emulated/0/Documents/Private/a.jpg"),
        )
    }

    @Test
    fun `rejects path traversal non-external paths and malformed tree ids`() {
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("primary:Pictures/Secret", "/storage/emulated/0/Pictures/Secret/../Other/a.jpg"))
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("primary:Pictures/..", "/storage/emulated/0/Pictures/a.jpg"))
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("primary:", "/data/user/0/com.renyxin.localalbum/databases/local_album_db"))
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("primary:", "relative/path.jpg"))
        assertNull(SafTreeDelete.relativeSegmentsUnderTree("primary_without_colon", "/storage/emulated/0/a.jpg"))
    }

    @Test
    fun `deleteUnderTree caches listFiles per directory and deletes only regular files`() {
        val root = mock(DocumentFile::class.java)
        val subDir = mock(DocumentFile::class.java)
        val fileA = mock(DocumentFile::class.java)
        val fileB = mock(DocumentFile::class.java)
        val dirNamedLikeFile = mock(DocumentFile::class.java)

        `when`(subDir.name).thenReturn("Sub")
        `when`(subDir.isDirectory).thenReturn(true)
        `when`(subDir.isFile).thenReturn(false)

        `when`(fileA.name).thenReturn("a.jpg")
        `when`(fileA.isFile).thenReturn(true)
        `when`(fileA.delete()).thenReturn(true)

        `when`(fileB.name).thenReturn("b.jpg")
        `when`(fileB.isFile).thenReturn(true)
        `when`(fileB.delete()).thenReturn(true)

        `when`(dirNamedLikeFile.name).thenReturn("folder.jpg")
        `when`(dirNamedLikeFile.isDirectory).thenReturn(true)
        `when`(dirNamedLikeFile.isFile).thenReturn(false)

        `when`(root.listFiles()).thenReturn(arrayOf(subDir))
        `when`(subDir.listFiles()).thenReturn(arrayOf(fileA, fileB, dirNamedLikeFile))

        val pathA = "/storage/emulated/0/Pictures/Secret/Sub/a.jpg"
        val pathB = "/storage/emulated/0/Pictures/Secret/Sub/b.jpg"
        val pathDir = "/storage/emulated/0/Pictures/Secret/Sub/folder.jpg"
        val pathMissing = "/storage/emulated/0/Pictures/Secret/Sub/missing.jpg"
        val pathOutside = "/storage/emulated/0/DCIM/other.jpg"

        val outcome = SafTreeDelete.deleteUnderTree(
            treeDocumentId = "primary:Pictures/Secret",
            root = root,
            paths = listOf(pathA, pathB, pathDir, pathMissing, pathOutside, pathA),
        )

        assertEquals(listOf(pathA, pathB), outcome.deleted)
        assertEquals(listOf(pathDir, pathMissing, pathOutside), outcome.notFound)
        verify(root, times(1)).listFiles()
        verify(subDir, times(1)).listFiles()
        verify(fileA, times(1)).delete()
        verify(fileB, times(1)).delete()
        verify(dirNamedLikeFile, never()).delete()
    }
}
