package com.renyxin.localalbum.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PhysicalFileDeletionTest {
    @Test
    fun `missing file is safe to purge`() {
        val missing = File.createTempFile("localalbum-missing", ".jpg")
        assertTrue(missing.delete())

        val result = PhysicalFileDeletion.delete(listOf(missing.absolutePath))

        assertEquals(listOf(missing.absolutePath), result.deletedOrMissing)
        assertTrue(result.failed.isEmpty())
    }

    @Test
    fun `failed physical deletion is retained`() {
        val existing = File.createTempFile("localalbum-retained", ".jpg").apply { deleteOnExit() }

        val result = PhysicalFileDeletion.delete(listOf(existing.absolutePath)) { false }

        assertTrue(result.deletedOrMissing.isEmpty())
        assertEquals(listOf(existing.absolutePath), result.failed)
        assertTrue(existing.exists())
    }

    @Test
    fun `successful deletion and duplicate input produce one purge path`() {
        val existing = File.createTempFile("localalbum-deleted", ".jpg")

        val result = PhysicalFileDeletion.delete(
            listOf(existing.absolutePath, existing.absolutePath),
        ) { file -> file.delete() }

        assertEquals(listOf(existing.absolutePath), result.deletedOrMissing)
        assertTrue(result.failed.isEmpty())
        assertTrue(!existing.exists())
    }

    @Test
    fun `deletion exception is retained instead of purged`() {
        val existing = File.createTempFile("localalbum-exception", ".jpg").apply { deleteOnExit() }

        val result = PhysicalFileDeletion.delete(listOf(existing.absolutePath)) {
            error("permission denied")
        }

        assertTrue(result.deletedOrMissing.isEmpty())
        assertEquals(listOf(existing.absolutePath), result.failed)
    }

    @Test
    fun `directory path fails with NOT_FILE and remains intact`() {
        val dir = java.nio.file.Files.createTempDirectory("localalbum-dir-test").toFile()
        try {
            val result = PhysicalFileDeletion.delete(listOf(dir.absolutePath))

            assertTrue(result.deletedOrMissing.isEmpty())
            assertEquals(listOf(dir.absolutePath), result.failed)
            assertEquals("NOT_FILE", result.items.single().errorCode)
            assertTrue(dir.exists() && dir.isDirectory)
        } finally {
            dir.delete()
        }
    }

    @Test
    fun `anonymous exception falls back to non-blank errorType`() {
        val existing = File.createTempFile("localalbum-anon-ex", ".jpg").apply { deleteOnExit() }

        val result = PhysicalFileDeletion.delete(listOf(existing.absolutePath)) {
            throw object : RuntimeException("boom") {}
        }

        assertEquals(listOf(existing.absolutePath), result.failed)
        assertEquals("Exception", result.items.single().errorType)
    }
}
