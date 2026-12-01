package com.renyxin.localalbum.core.plugin.capability.builtin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.renyxin.localalbum.core.analysis.FaceDetector
import com.renyxin.localalbum.core.plugin.demo.DemoFaceProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.math.sqrt

class MlKitFaceEmbedderTest {

    private fun mockCrop(
        width: Int = 100,
        height: Int = 100,
        recycled: Boolean = false,
        compressHandler: () -> Boolean = { true },
    ): Bitmap = Mockito.mock(Bitmap::class.java) { inv ->
        when (inv.method.name) {
            "getWidth" -> width
            "getHeight" -> height
            "isRecycled" -> recycled
            "compress" -> compressHandler()
            else -> null
        }
    }

    private fun mockContextWithCache(cacheDir: File): Context = Mockito.mock(Context::class.java) { inv ->
        when (inv.method.name) {
            "getCacheDir" -> cacheDir
            else -> null
        }
    }

    private fun listTempEmbedFiles(cacheDir: File): List<File> =
        cacheDir.listFiles()?.filter { it.name.startsWith("mlkit_face_embed_") } ?: emptyList()

    @Test
    fun `temp JPEG is deleted in finally when compress throws IOException`() = runBlocking {
        val cacheDir = Files.createTempDirectory("mlkit_embed_ioe").toFile()
        try {
            var detectCalls = 0
            val crop = mockCrop(compressHandler = { throw IOException("disk full") })
            val embedder = MlKitFaceEmbedder(
                context = mockContextWithCache(cacheDir),
                detectFile = {
                    detectCalls++
                    FaceDetector.DetectionResult(it.absolutePath, emptyList())
                },
                closeDetector = {},
            )

            val result = embedder.embed(crop)

            assertNull(result)
            assertEquals(0, detectCalls)
            assertTrue("Expected 0 leftover temp files", listTempEmbedFiles(cacheDir).isEmpty())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `temp JPEG is deleted and detector is not invoked when compress returns false`() = runBlocking {
        val cacheDir = Files.createTempDirectory("mlkit_embed_false").toFile()
        try {
            var detectCalls = 0
            val crop = mockCrop(compressHandler = { false })
            val embedder = MlKitFaceEmbedder(
                context = mockContextWithCache(cacheDir),
                detectFile = {
                    detectCalls++
                    FaceDetector.DetectionResult(it.absolutePath, emptyList())
                },
                closeDetector = {},
            )

            val result = embedder.embed(crop)

            assertNull(result)
            assertEquals(0, detectCalls)
            assertTrue("Expected 0 leftover temp files", listTempEmbedFiles(cacheDir).isEmpty())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `temp JPEG is deleted when detector throws RuntimeException and returns null`() = runBlocking {
        val cacheDir = Files.createTempDirectory("mlkit_embed_runtime").toFile()
        try {
            val crop = mockCrop(compressHandler = { true })
            val embedder = MlKitFaceEmbedder(
                context = mockContextWithCache(cacheDir),
                detectFile = { throw RuntimeException("mlkit error") },
                closeDetector = {},
            )

            val result = embedder.embed(crop)

            assertNull(result)
            assertTrue("Expected 0 leftover temp files", listTempEmbedFiles(cacheDir).isEmpty())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `temp JPEG is deleted and CancellationException is rethrown`() = runBlocking {
        val cacheDir = Files.createTempDirectory("mlkit_embed_cancel").toFile()
        try {
            val crop = mockCrop(compressHandler = { true })
            val embedder = MlKitFaceEmbedder(
                context = mockContextWithCache(cacheDir),
                detectFile = { throw CancellationException("cancelled") },
                closeDetector = {},
            )

            try {
                embedder.embed(crop)
                fail("Expected CancellationException to be rethrown")
            } catch (_: CancellationException) {
                // expected
            }

            assertTrue("Expected 0 leftover temp files", listTempEmbedFiles(cacheDir).isEmpty())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `recycled or zero-sized crop returns null without creating temp files and sequential calls use distinct filenames`() = runBlocking {
        val cacheDir = Files.createTempDirectory("mlkit_embed_guard").toFile()
        try {
            val seenNames = mutableListOf<String>()
            val validEmb = FloatArray(FaceDetector.EMBEDDING_DIM) { if (it == 0) 1f else 0f }
            val embedder = MlKitFaceEmbedder(
                context = mockContextWithCache(cacheDir),
                detectFile = { file ->
                    seenNames += file.name
                    FaceDetector.DetectionResult(
                        file.absolutePath,
                        listOf(FaceDetector.DetectedFace(RectF(), validEmb)),
                    )
                },
                closeDetector = {},
            )

            assertNull(embedder.embed(mockCrop(100, 100, recycled = true)))
            assertNull(embedder.embed(mockCrop(0, 100, recycled = false)))
            assertNull(embedder.embed(mockCrop(100, 0, recycled = false)))
            assertNull(embedder.embed(mockCrop(24, 24, recycled = false)))
            assertNull(embedder.embed(mockCrop(31, 64, recycled = false)))
            assertNull(embedder.embed(mockCrop(64, 19, recycled = false)))
            assertTrue(listTempEmbedFiles(cacheDir).isEmpty())
            assertTrue(seenNames.isEmpty())

            // Exact 32x32 boundary proceeds cleanly
            val boundaryEmb = embedder.embed(mockCrop(FaceDetector.MIN_INPUT_DIM, FaceDetector.MIN_INPUT_DIM, compressHandler = { true }))
            assertNotNull(boundaryEmb)
            assertEquals(1, seenNames.size)

            val crop = mockCrop(compressHandler = { true })
            val e1 = embedder.embed(crop)
            val e2 = embedder.embed(crop)
            assertNotNull(e1)
            assertNotNull(e2)
            assertEquals(3, seenNames.size)
            assertNotEquals("Temp JPEG filenames must be distinct across calls", seenNames[1], seenNames[2])
            assertTrue(listTempEmbedFiles(cacheDir).isEmpty())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `MlKitFaceProvider stays lazy on embeddingDim and release and MlKitFaceDetector exposes expected id`() = runBlocking {
        var factoryCalls = 0
        val provider = MlKitFaceProvider(
            detectorFactory = {
                factoryCalls++
                Mockito.mock(FaceDetector::class.java)
            },
        )
        assertEquals("builtin:mlkit", provider.providerId)
        assertEquals(FaceDetector.EMBEDDING_DIM, provider.embeddingDim)
        provider.release()
        assertEquals("Accessing embeddingDim and release() on unused provider must not initialize FaceDetector", 0, factoryCalls)

        val detector = MlKitFaceDetector(Mockito.mock(Context::class.java))
        assertEquals("builtin:mlkit", detector.detectorId)
        detector.release()
    }

    @Test
    fun `DemoFaceProvider emits unit L2-normalized 8-d embedding and guards zero-sized bitmap`() = runBlocking {
        val emb = DemoFaceProvider.createUnitDemoEmbedding()
        assertEquals(8, emb.size)
        val norm = sqrt(emb.sumOf { (it * it).toDouble() })
        assertEquals(1.0, norm, 1e-5)

        val zeroBmp = mockCrop(width = 0, height = 0)
        val provider = DemoFaceProvider(bitmapDecoder = { zeroBmp })
        val faces = provider.detectFaces(File("/tmp/empty.jpg"))
        assertTrue(faces.isEmpty())
        assertFalse("Zero bitmap returned empty list cleanly", faces.isNotEmpty())
    }
}
