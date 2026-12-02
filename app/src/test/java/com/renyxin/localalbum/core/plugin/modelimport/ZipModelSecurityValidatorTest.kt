package com.renyxin.localalbum.core.plugin.modelimport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipModelSecurityValidatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `extractAndValidateZipFile extracts valid scene package cleanly`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("valid_scene.zip"))
        val staging = tempFolder.newFolder("staging")
        val contentDir = File(staging, "content")

        val staged = ZipModelSecurityValidator().extractAndValidateZipFile(zipFile, contentDir)

        assertEquals("scene", staged.manifest.slotId)
        assertEquals("imported:scene:places_onnx_test", staged.manifest.providerId)
        assertTrue(File(staged.contentDir, "manifest.json").isFile)
        assertTrue(File(staged.contentDir, "scene.onnx").isFile)
        assertTrue(File(staged.contentDir, "labels.txt").isFile)
    }

    @Test
    fun `rejects zip slip relative traversal`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createZipSlipPackage(
            tempFolder.newFile("slip_rel.zip"),
            traversalEntry = "../../evil.onnx",
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects zip slip absolute path`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createZipSlipPackage(
            tempFolder.newFile("slip_abs.zip"),
            traversalEntry = "/etc/evil.onnx",
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects zip slip backslash traversal`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createZipSlipPackage(
            tempFolder.newFile("slip_backslash.zip"),
            traversalEntry = "a\\..\\..\\evil.onnx",
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects unix symlink entry mode 0xA000`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createSymlinkZipPackage(
            tempFolder.newFile("symlink.zip"),
            symlinkEntryName = "scene.onnx",
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects zip bomb exceeding compression ratio and size limit`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createZipBombPackage(
            tempFolder.newFile("bomb.zip"),
            uncompressedBytes = 64 * 1024 * 1024,
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects spoofed zip entry header size when real stream exceeds limit`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createZipBombPackage(
            tempFolder.newFile("spoofed_bomb.zip"),
            uncompressedBytes = 4 * 1024 * 1024,
        )
        val validator = ZipModelSecurityValidator(
            maxEntryBytes = 1024L * 1024L,
            maxTotalBytes = 1024L * 1024L,
            maxCompressionRatio = 10L,
            ratioCheckThresholdBytes = 256L * 1024L,
        )
        val staging = tempFolder.newFolder("staging_spoof")
        try {
            validator.extractAndValidateZipFile(zipFile, File(staging, "content"))
            fail("Expected ModelImportException for oversized deflated payload")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
        }
    }

    @Test
    fun `rejects archive exceeding max entry count 64`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createTooManyEntriesZipPackage(
            tempFolder.newFile("many_entries.zip"),
            entryCount = 65,
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects missing root manifest json`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createContractMismatchZipPackage(
            tempFolder.newFile("subdir_manifest.zip"),
            slotId = "scene",
            mismatchKind = ModelImportUnitTestFixtures.ContractMismatchKind.MANIFEST_IN_SUBDIR,
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects oversized manifest json`() = runBlocking {
        val zipFile = tempFolder.newFile("big_manifest.zip")
        val hugePad = "a".repeat(1_200_000)
        val json = """{"schemaVersion":1,"slotId":"scene","padding":"$hugePad"}"""
        ModelImportUnitTestFixtures.writeZipEntries(
            zipFile,
            linkedMapOf(
                "manifest.json" to json.toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to ModelImportUnitTestFixtures.buildSceneOnnxBytes(),
                "labels.txt" to ModelImportUnitTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects unexpected undeclared payload file in zip`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.writeZipEntries(
            tempFolder.newFile("stealth_extra.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportUnitTestFixtures.sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to ModelImportUnitTestFixtures.buildSceneOnnxBytes(),
                "labels.txt" to ModelImportUnitTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
                "payload.so" to byteArrayOf(0x7F, 0x45, 0x4C, 0x46),
            ),
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects corrupt non-zip file`() = runBlocking {
        val badFile = tempFolder.newFile("corrupt.zip").apply {
            writeBytes("NOT_A_ZIP_FILE_CONTENT".toByteArray(StandardCharsets.UTF_8))
        }
        assertRejectedWithNoEscape(badFile)
    }

    @Test
    fun `rejects duplicate zip entry names`() = runBlocking {
        val zipFile = tempFolder.newFile("dup_entry.zip")
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(ModelImportUnitTestFixtures.sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("labels.txt"))
            zos.write(ModelImportUnitTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("scene.onnx"))
            zos.write(ModelImportUnitTestFixtures.buildSceneOnnxBytes())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("scene.onxx"))
            zos.write(ModelImportUnitTestFixtures.buildSceneOnnxBytes())
            zos.closeEntry()
        }
        val raw = baos.toByteArray()
        val marker = "scene.onxx".toByteArray(StandardCharsets.UTF_8)
        val replacement = "scene.onnx".toByteArray(StandardCharsets.UTF_8)
        for (i in 0..(raw.size - marker.size)) {
            var match = true
            for (j in marker.indices) {
                if (raw[i + j] != marker[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                System.arraycopy(replacement, 0, raw, i, replacement.size)
            }
        }
        zipFile.writeBytes(raw)
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects zip bomb with spoofed central directory compressedSize larger than archive file`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createSpoofedCompressedSizeZipBombPackage(
            tempFolder.newFile("spoofed_csize_bomb.zip"),
            uncompressedBytes = 12 * 1024 * 1024,
            spoofedCompressedSize = 2_000_000,
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects split entry zip bomb exceeding archive level compression ratio`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createSplitEntryZipBombPackage(
            tempFolder.newFile("split_bomb.zip"),
            partCount = 16,
            partUncompressedBytes = 800 * 1024,
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects zip64 sentinel archive containing unix symlink entry`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createZip64SentinelSymlinkPackage(
            tempFolder.newFile("zip64_symlink.zip"),
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects symlink entry hidden behind fake EOCD signature in zip comment`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createCommentPaddedSymlinkPackage(
            tempFolder.newFile("comment_padded_symlink.zip"),
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects symlink entry hidden beyond truncated EOCD totalEntries count`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createTruncatedEocdEntriesSymlinkPackage(
            tempFolder.newFile("truncated_eocd_entries_symlink.zip"),
        )
        assertRejectedWithNoEscape(zipFile)
    }

    @Test
    fun `rejects split central directory polyglot hiding symlink at ZipFile cenpos`() = runBlocking {
        val zipFile = ModelImportUnitTestFixtures.createSplitCentralDirectorySymlinkPackage(
            tempFolder.newFile("split_cd_polyglot_symlink.zip"),
        )
        assertRejectedWithNoEscape(zipFile)
    }

    private suspend fun assertRejectedWithNoEscape(zipFile: File) {
        val parent = tempFolder.newFolder()
        val contentDir = File(parent, "staging/content")
        try {
            ZipModelSecurityValidator().extractAndValidateZipFile(zipFile, contentDir)
            fail("Expected ModelImportException for ${zipFile.name}")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
            assertFalse("No evil file should escape outside staging", File(parent, "evil.onnx").exists())
        }
    }
}
