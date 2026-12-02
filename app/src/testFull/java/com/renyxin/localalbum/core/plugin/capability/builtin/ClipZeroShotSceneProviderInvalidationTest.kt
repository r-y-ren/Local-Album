package com.renyxin.localalbum.core.plugin.capability.builtin

import android.content.Context
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ClipZeroShotSceneProviderInvalidationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeSemanticProvider(
        override val providerId: String,
        override val embeddingDim: Int,
        private val embedTextCounter: AtomicInteger,
    ) : SemanticEmbedProvider {
        override val displayName: String = providerId
        override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray? = FloatArray(embeddingDim) { 0.1f }
        override suspend fun embedText(query: String): FloatArray {
            embedTextCounter.incrementAndGet()
            return FloatArray(embeddingDim) { idx -> if (idx == 0) 1f else 0.01f }
        }
        override suspend fun release() = Unit
    }

    private val fallbackScene = object : SceneProvider {
        override val providerId: String = "builtin:fallback"
        override val displayName: String = "Fallback"
        override val labels: List<String> = emptyList()
        override suspend fun classify(file: File): SceneProvider.SceneResult =
            SceneProvider.SceneResult("other", 0.5f)
        override suspend fun release() = Unit
    }

    @Test
    fun `invalidateAnchors clears in-memory cache and deletes clip_anchors bin and tmp files`() = runBlocking {
        val filesDir = tempFolder.newFolder("clip_files")
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.filesDir).thenReturn(filesDir)
        val embeddingDao = Mockito.mock(EmbeddingDao::class.java)

        val counter = AtomicInteger(0)
        val providerA = FakeSemanticProvider("builtin:eva02_clip", 512, counter)
        val providerB = FakeSemanticProvider("imported:semantic:alt_b16", 512, counter)
        val currentSemantic = AtomicReference<SemanticEmbedProvider>(providerA)

        val sceneProvider = ClipZeroShotSceneProvider(
            context = context,
            embeddingDao = embeddingDao,
            semanticProviderFactory = { currentSemantic.get() },
            fallbackProvider = fallbackScene,
        )

        val spaceA = SemanticVectorSpace.from(providerA)
        val firstBundle = sceneProvider.getOrComputeAnchors()
        assertNotNull(firstBundle)
        assertEquals(spaceA.spaceId, firstBundle!!.first.spaceId)
        val expectedPrompts = ClipZeroShotTaxonomy.orderedPrompts().size
        assertEquals(expectedPrompts, counter.get())

        val modelsDir = File(filesDir, "models")
        val binFilesAfterFirst = modelsDir.listFiles { f ->
            f.name.startsWith("clip_anchors_v") && f.name.endsWith(".bin")
        }.orEmpty()
        assertEquals(1, binFilesAfterFirst.size)
        val tmpFile = File(modelsDir, "${binFilesAfterFirst.single().name}.tmp").apply { writeText("stale") }

        // Second call uses in-memory cache (0 additional embedText calls)
        assertNotNull(sceneProvider.getOrComputeAnchors())
        assertEquals(expectedPrompts, counter.get())

        // Targeted invalidation for spaceA clears memory & deletes spaceA .bin + .tmp
        sceneProvider.invalidateAnchors(spaceA.spaceId)
        assertFalse(binFilesAfterFirst.single().exists())
        assertFalse(tmpFile.exists())

        // Next call recomputes for providerA
        assertNotNull(sceneProvider.getOrComputeAnchors())
        assertEquals(expectedPrompts * 2, counter.get())

        // Switch semantic provider to B, compute B anchors, then invalidateAnchors(null)
        currentSemantic.set(providerB)
        val secondBundle = sceneProvider.getOrComputeAnchors()
        assertNotNull(secondBundle)
        assertEquals(SemanticVectorSpace.from(providerB).spaceId, secondBundle!!.first.spaceId)
        assertEquals(expectedPrompts * 3, counter.get())

        sceneProvider.invalidateAnchors(null)
        val remainingBins = modelsDir.listFiles { f ->
            f.name.startsWith("clip_anchors_v") && (f.name.endsWith(".bin") || f.name.endsWith(".bin.tmp"))
        }.orEmpty()
        assertTrue("Expected all clip_anchors_v*.bin files to be deleted: $remainingBins", remainingBins.isEmpty())

        // Recomputing proves in-memory cache was also cleared
        assertNotNull(sceneProvider.getOrComputeAnchors())
        assertEquals(expectedPrompts * 4, counter.get())
    }

    @Test
    fun `release only releases fallbackProvider and does not release active semanticProvider`() = runBlocking {
        val filesDir = tempFolder.newFolder("clip_release_files")
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.filesDir).thenReturn(filesDir)
        val embeddingDao = Mockito.mock(EmbeddingDao::class.java)

        var semanticReleaseCount = 0
        var fallbackReleaseCount = 0

        val semanticProvider = object : SemanticEmbedProvider {
            override val providerId: String = "builtin:eva02_clip"
            override val displayName: String = "EVA02"
            override val embeddingDim: Int = 512
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = FloatArray(512)
            override suspend fun embedText(query: String) = FloatArray(512)
            override suspend fun release() {
                semanticReleaseCount++
            }
        }
        val fallback = object : SceneProvider {
            override val providerId: String = "builtin:fallback"
            override val displayName: String = "Fallback"
            override val labels: List<String> = emptyList()
            override suspend fun classify(file: File) = SceneProvider.SceneResult("other", 0.5f)
            override suspend fun release() {
                fallbackReleaseCount++
            }
        }

        val sceneProvider = ClipZeroShotSceneProvider(
            context = context,
            embeddingDao = embeddingDao,
            semanticProviderFactory = { semanticProvider },
            fallbackProvider = fallback,
        )

        sceneProvider.release()

        assertEquals(1, fallbackReleaseCount)
        assertEquals(0, semanticReleaseCount)
    }
}
