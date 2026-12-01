package com.renyxin.localalbum.core.index

import com.renyxin.localalbum.data.source.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MediaSourceFilterPolicyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val mediaSource = MediaSource(context = null)

    @Test
    fun `allows normal file directly under root and in ordinary subdir`() {
        val root = tempFolder.newFolder("library")
        val directFile = File(root, "photo.jpg").apply { createNewFile() }
        val nestedDir = File(root, "DCIM/Camera").apply { mkdirs() }
        val nestedFile = File(nestedDir, "IMG_001.jpg").apply { createNewFile() }
        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath))

        assertTrue(mediaSource.isAllowedMediaFile(directFile, roots, allowNomedia = false, compiledIgnore = emptyList()))
        assertTrue(mediaSource.isAllowedMediaFile(nestedFile, roots, allowNomedia = false, compiledIgnore = emptyList()))
    }

    @Test
    fun `rejects file inside dot-prefixed hidden ancestor directory below root`() {
        val root = tempFolder.newFolder("library_hidden")
        val hiddenDir = File(root, ".secret/sub").apply { mkdirs() }
        val file = File(hiddenDir, "a.jpg").apply { createNewFile() }
        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath))

        assertFalse(mediaSource.isAllowedMediaFile(file, roots, allowNomedia = true, compiledIgnore = emptyList()))
    }

    @Test
    fun `does not reject root or ancestor above root when root lives under dot-prefixed path`() {
        val hiddenParent = tempFolder.newFolder(".hidden_parent")
        val root = File(hiddenParent, "root").apply { mkdirs() }
        val dcim = File(root, "DCIM").apply { mkdirs() }
        val file = File(dcim, "a.jpg").apply { createNewFile() }
        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath))

        assertTrue(mediaSource.isAllowedMediaFile(file, roots, allowNomedia = false, compiledIgnore = emptyList()))
    }

    @Test
    fun `rejects file inside DefaultIgnoreDirs case-insensitively`() {
        val root = tempFolder.newFolder("library_defaults")
        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath))
        val dirs = listOf(".thumbnails", "Thumbnails", ".GIT", "Thumbnails/sub")
        dirs.forEach { rel ->
            val dir = File(root, rel).apply { mkdirs() }
            val file = File(dir, "a.jpg").apply { createNewFile() }
            assertFalse(
                "Expected $rel to be ignored",
                mediaSource.isAllowedMediaFile(file, roots, allowNomedia = true, compiledIgnore = emptyList()),
            )
        }
    }

    @Test
    fun `rejects file matching user ignore pattern on filename or ancestor dir while allowing dot-prefixed filename`() {
        val root = tempFolder.newFolder("library_patterns")
        val screenshots = File(root, "Screenshots/2026").apply { mkdirs() }
        val screenshotFile = File(screenshots, "cap.png").apply { createNewFile() }
        val normalDir = File(root, "Camera").apply { mkdirs() }
        val tmpFile = File(normalDir, "draft.tmp").apply { createNewFile() }
        val dotFile = File(normalDir, ".visible_dot.jpg").apply { createNewFile() }

        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath))
        val patterns = IgnorePatternMatcher.compile(listOf("^Screenshots$", "\\.tmp$"))

        assertFalse(mediaSource.isAllowedMediaFile(screenshotFile, roots, allowNomedia = false, compiledIgnore = patterns))
        assertFalse(mediaSource.isAllowedMediaFile(tmpFile, roots, allowNomedia = false, compiledIgnore = patterns))
        assertTrue(mediaSource.isAllowedMediaFile(dotFile, roots, allowNomedia = false, compiledIgnore = patterns))
    }

    @Test
    fun `respects allowNomedia on direct parent and higher ancestor below root`() {
        val root = tempFolder.newFolder("library_nomedia")
        val noMediaDir = File(root, "Private").apply { mkdirs() }
        File(noMediaDir, ".nomedia").createNewFile()
        val directChild = File(noMediaDir, "a.jpg").apply { createNewFile() }
        val deepChildDir = File(noMediaDir, "2026/Trips").apply { mkdirs() }
        val deepChild = File(deepChildDir, "b.jpg").apply { createNewFile() }
        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath))

        assertFalse(mediaSource.isAllowedMediaFile(directChild, roots, allowNomedia = false, compiledIgnore = emptyList()))
        assertFalse(mediaSource.isAllowedMediaFile(deepChild, roots, allowNomedia = false, compiledIgnore = emptyList()))
        assertTrue(mediaSource.isAllowedMediaFile(directChild, roots, allowNomedia = true, compiledIgnore = emptyList()))
        assertTrue(mediaSource.isAllowedMediaFile(deepChild, roots, allowNomedia = true, compiledIgnore = emptyList()))
    }

    @Test
    fun `nested explicit scan root takes longest-root precedence over blocked outer root`() {
        val root = tempFolder.newFolder("library_nested")
        val vault = File(root, ".vault").apply { mkdirs() }
        val vaultPic = File(vault, "pic.jpg").apply { createNewFile() }
        val otherHidden = File(root, ".other").apply { mkdirs() }
        val otherPic = File(otherHidden, "pic.jpg").apply { createNewFile() }
        val secretNomedia = File(root, "Secret").apply { mkdirs() }
        File(secretNomedia, ".nomedia").createNewFile()
        val secretPic = File(secretNomedia, "s.jpg").apply { createNewFile() }

        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath, vault.absolutePath, secretNomedia.absolutePath))
        val cache = HashMap<String, Boolean>()

        assertTrue(mediaSource.isAllowedMediaFile(vaultPic, roots, allowNomedia = false, compiledIgnore = emptyList(), directoryDecisionCache = cache))
        assertFalse(mediaSource.isAllowedMediaFile(otherPic, roots, allowNomedia = false, compiledIgnore = emptyList(), directoryDecisionCache = cache))
        assertTrue(mediaSource.isAllowedMediaFile(secretPic, roots, allowNomedia = false, compiledIgnore = emptyList(), directoryDecisionCache = cache))
    }

    @Test
    fun `directoryDecisionCache memoizes decisions while filename patterns still filter individually`() {
        val root = tempFolder.newFolder("library_cache")
        val dir = File(root, "DCIM/Trip").apply { mkdirs() }
        val good = File(dir, "good.jpg").apply { createNewFile() }
        val ignored = File(dir, "skip_me.jpg").apply { createNewFile() }
        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath))
        val patterns = IgnorePatternMatcher.compile(listOf("^skip_"))
        val cache = HashMap<String, Boolean>()

        assertTrue(mediaSource.isAllowedMediaFile(good, roots, allowNomedia = false, compiledIgnore = patterns, directoryDecisionCache = cache))
        assertEquals(true, cache[dir.canonicalPath])
        assertFalse(mediaSource.isAllowedMediaFile(ignored, roots, allowNomedia = false, compiledIgnore = patterns, directoryDecisionCache = cache))
        assertTrue(mediaSource.isAllowedMediaFile(good, roots, allowNomedia = false, compiledIgnore = patterns, directoryDecisionCache = cache))
    }

    @Test
    fun `rejects sibling prefix path not under root`() {
        val root = tempFolder.newFolder("root")
        val sibling = tempFolder.newFolder("root2")
        val siblingFile = File(sibling, "a.jpg").apply { createNewFile() }
        val roots = ScanRootPolicy.normalize(listOf(root.absolutePath))

        assertFalse(mediaSource.isAllowedMediaFile(siblingFile, roots, allowNomedia = true, compiledIgnore = emptyList()))
    }
}
