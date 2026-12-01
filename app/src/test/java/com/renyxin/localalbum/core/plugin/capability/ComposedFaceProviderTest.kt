package com.renyxin.localalbum.core.plugin.capability

import android.graphics.Bitmap
import android.graphics.RectF
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito
import java.io.File

class ComposedFaceProviderTest {

    private fun box(l: Float, t: Float, r: Float, b: Float): RectF = RectF().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    private fun mockBitmap(w: Int = 200, h: Int = 200): Bitmap = Mockito.mock(Bitmap::class.java).also {
        Mockito.`when`(it.width).thenReturn(w)
        Mockito.`when`(it.height).thenReturn(h)
    }

    private class FakeDetector(
        private val boxes: List<RectF>,
        private val onRelease: () -> Unit = {},
    ) : FaceDetector {
        override val detectorId = "builtin:mlkit"
        override val displayName = "FakeDetector"
        var released = false
        override suspend fun detect(file: File): List<RectF> = boxes
        override suspend fun release() {
            released = true
            onRelease()
        }
    }

    private class FakeEmbedder(
        private val embedHandler: suspend (Bitmap) -> FloatArray? = { FloatArray(4) { 0.5f } },
        private val onRelease: () -> Unit = {},
    ) : FaceEmbedder {
        override val embedderId = "model:arcface"
        override val displayName = "FakeEmbedder"
        override val embeddingDim = 4
        var released = false
        override suspend fun embed(faceCrop: Bitmap): FloatArray? = embedHandler(faceCrop)
        override suspend fun release() {
            released = true
            onRelease()
        }
    }

    @Test
    fun `null bitmap decode when boxes are non-empty throws IllegalStateException instead of wiping faces`() = runBlocking {
        val provider = ComposedFaceProvider(
            detector = FakeDetector(listOf(box(0.1f, 0.1f, 0.5f, 0.5f))),
            embedder = FakeEmbedder(),
            providerId = "builtin:mlkit+model:arcface",
            bitmapDecoder = { null },
            bitmapCropper = { _, _, _, _, _ -> mockBitmap(50, 50) },
        )

        try {
            provider.detectFaces(File("/tmp/photo.jpg"))
            fail("Expected IllegalStateException when boxes exist but image decode returns null")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun `embedder runtime and cancellation exceptions propagate out of detectFacesWithSource`() = runBlocking {
        val sourceBmp = mockBitmap(200, 200)
        val runtimeProvider = ComposedFaceProvider(
            detector = FakeDetector(listOf(box(0.1f, 0.1f, 0.5f, 0.5f))),
            embedder = FakeEmbedder(embedHandler = { throw IllegalStateException("ArcFace failed") }),
            providerId = "model:arcface",
            bitmapDecoder = { sourceBmp },
            bitmapCropper = { _, _, _, _, _ -> mockBitmap(80, 80) },
        )

        try {
            runtimeProvider.detectFacesWithSource(File("/tmp/photo.jpg"))
            fail("Expected IllegalStateException to propagate")
        } catch (e: IllegalStateException) {
            assertEquals("ArcFace failed", e.message)
        }

        val cancelProvider = ComposedFaceProvider(
            detector = FakeDetector(listOf(box(0.1f, 0.1f, 0.5f, 0.5f))),
            embedder = FakeEmbedder(embedHandler = { throw CancellationException("cancelled") }),
            providerId = "model:arcface",
            bitmapDecoder = { sourceBmp },
            bitmapCropper = { _, _, _, _, _ -> mockBitmap(80, 80) },
        )
        try {
            cancelProvider.detectFacesWithSource(File("/tmp/photo.jpg"))
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun `detectFacesWithSource returns decoded sourceBitmap alongside faces and supports providerId override`() = runBlocking {
        val sourceBmp = mockBitmap(400, 300)
        val cropBmp = mockBitmap(112, 112)
        val expectedEmb = floatArrayOf(1f, 0f, 0f, 0f)
        val cropBounds = mutableListOf<List<Int>>()

        val provider = ComposedFaceProvider(
            detector = FakeDetector(listOf(box(0.25f, 0.2f, 0.75f, 0.8f))),
            embedder = FakeEmbedder(embedHandler = { expectedEmb }),
            providerId = "model:arcface",
            bitmapDecoder = { sourceBmp },
            bitmapCropper = { _, l, t, w, h ->
                cropBounds += listOf(l, t, w, h)
                cropBmp
            },
        )

        val result = provider.detectFacesWithSource(File("/tmp/portrait.jpg"))
        assertEquals("model:arcface", provider.providerId)
        assertSame(sourceBmp, result.sourceBitmap)
        assertEquals(1, result.faces.size)
        assertEquals(listOf(100, 60, 200, 180), cropBounds.single())
        Mockito.verify(sourceBmp, Mockito.never()).recycle()

        // Default 2-arg constructor preserves "${detectorId}+${embedderId}"
        val defaultProvider = ComposedFaceProvider(FakeDetector(emptyList()), FakeEmbedder())
        assertEquals("builtin:mlkit+model:arcface", defaultProvider.providerId)
    }

    @Test
    fun `release invokes embedder release even when detector release throws`() = runBlocking {
        val detector = FakeDetector(emptyList(), onRelease = { throw IllegalStateException("det close failed") })
        val embedder = FakeEmbedder()
        val provider = ComposedFaceProvider(detector, embedder)

        try {
            provider.release()
            fail("Expected detector release failure to rethrow")
        } catch (e: IllegalStateException) {
            assertEquals("det close failed", e.message)
        }

        assertTrue(detector.released)
        assertTrue("embedder.release() must still be called even when detector.release() throws", embedder.released)
    }

    @Test
    fun `detectFacesWithSource returns null sourceBitmap without recycling when no valid faces remain`() = runBlocking {
        val sourceBmp = mockBitmap(400, 300)
        val provider = ComposedFaceProvider(
            detector = FakeDetector(listOf(box(0.25f, 0.2f, 0.75f, 0.8f))),
            embedder = FakeEmbedder(embedHandler = { null }),
            providerId = "model:arcface",
            bitmapDecoder = { sourceBmp },
            bitmapCropper = { _, _, _, _, _ -> mockBitmap(112, 112) },
        )

        val result = provider.detectFacesWithSource(File("/tmp/empty_faces.jpg"))
        assertTrue(result.faces.isEmpty())
        assertNull(result.sourceBitmap)
        Mockito.verify(sourceBmp, Mockito.never()).recycle()
    }
}
