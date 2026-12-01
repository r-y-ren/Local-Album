package com.renyxin.localalbum.core.analysis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import com.google.mlkit.vision.face.Face
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt

class FaceDetectorEmbeddingTest {

    private fun point(px: Float, py: Float): PointF = PointF().apply {
        x = px
        y = py
    }

    @Test
    fun `pixel-space box with PointF landmarks and contour points produces distinct unit L2-normalized 21-d embeddings`() {
        val leftEye = point(150f, 190f)
        val rightEye = point(250f, 190f)
        val nose = point(200f, 240f)
        val mouthL = point(165f, 300f)
        val mouthR = point(235f, 300f)
        val earL = point(110f, 210f)
        val earR = point(290f, 210f)
        val contour = listOf(
            point(120f, 160f),
            point(280f, 160f),
            point(200f, 340f),
            point(140f, 280f),
            point(260f, 280f),
        )
        // Verify JVM stub fields were genuinely populated (guard against stub constructor no-op)
        assertEquals(150f, leftEye.x, 0f)
        assertEquals(190f, leftEye.y, 0f)

        val embA = FaceDetector.extractGeometricEmbedding(
            boxLeft = 100f,
            boxTop = 120f,
            boxRight = 300f,
            boxBottom = 360f,
            leftEye = leftEye,
            rightEye = rightEye,
            noseBase = nose,
            mouthLeft = mouthL,
            mouthRight = mouthR,
            leftEar = earL,
            rightEar = earR,
            contourPoints = contour,
        )

        assertEquals(FaceDetector.EMBEDDING_DIM, embA.size)
        assertTrue("Embedding must be all finite", embA.all { it.isFinite() })
        val normA = sqrt(embA.sumOf { (it * it).toDouble() })
        assertEquals(1.0, normA, 1e-5)

        // Ensure features are NOT all clamped to 1.0f (regression for normalized vs pixel coordinate mismatch)
        val distinctValues = embA.take(16).map { (it * 1000f).toInt() }.toSet()
        assertTrue("Expected distinct normalized landmark/ratio coordinates, got $distinctValues", distinctValues.size >= 5)

        // A face with noticeably wider eyes & lower mouth in the same pixel box must yield a distinct embedding
        val embB = FaceDetector.extractGeometricEmbedding(
            boxLeft = 100f,
            boxTop = 120f,
            boxRight = 300f,
            boxBottom = 360f,
            leftEye = point(120f, 170f),
            rightEye = point(280f, 170f),
            noseBase = point(200f, 260f),
            mouthLeft = point(140f, 330f),
            mouthRight = point(260f, 330f),
            leftEar = earL,
            rightEar = earR,
            contourPoints = listOf(point(105f, 130f), point(295f, 350f)),
        )
        val diff = embA.indices.sumOf { abs(embA[it] - embB[it]).toDouble() }
        assertTrue("Distinct face geometries must produce meaningfully different embeddings (diff=$diff)", diff > 0.1)
    }

    @Test
    fun `same pixel face geometry yields identical embedding regardless of container image aspect ratio`() {
        // Face box is 200x240 pixels in both a 480x640 portrait and a 640x480 landscape photo.
        // Because extractGeometricEmbedding operates purely in pixel space, both produce identical embeddings.
        val boxL = 100f
        val boxT = 80f
        val boxR = 300f
        val boxB = 320f
        val portraitNormBox = FaceDetector.normalizePixelBox(boxL, boxT, boxR, boxB, imgW = 480f, imgH = 640f)
        val landscapeNormBox = FaceDetector.normalizePixelBox(boxL, boxT, boxR, boxB, imgW = 640f, imgH = 480f)
        assertNotNull(portraitNormBox)
        assertNotNull(landscapeNormBox)
        // Normalized boxes differ because image aspect ratios differ...
        assertFalse(abs((portraitNormBox!!.right - portraitNormBox.left) - (landscapeNormBox!!.right - landscapeNormBox.left)) < 0.01f)

        // ...while geometric embeddings extracted from the pixel box are bit-identical!
        val contour = listOf(point(130f, 140f), point(270f, 140f), point(200f, 300f))
        val embPortrait = FaceDetector.extractGeometricEmbedding(
            boxL, boxT, boxR, boxB,
            point(150f, 150f), point(250f, 150f), point(200f, 200f),
            point(160f, 260f), point(240f, 260f), point(110f, 180f), point(290f, 180f),
            contour,
        )
        val embLandscape = FaceDetector.extractGeometricEmbedding(
            boxL, boxT, boxR, boxB,
            point(150f, 150f), point(250f, 150f), point(200f, 200f),
            point(160f, 260f), point(240f, 260f), point(110f, 180f), point(290f, 180f),
            contour,
        )
        for (i in embPortrait.indices) {
            assertEquals(embPortrait[i], embLandscape[i], 1e-6f)
        }
    }

    @Test
    fun `computeContourStats reads PointF x and y directly without reflection error`() {
        val pts = listOf(point(100f, 100f), point(200f, 200f), point(300f, 300f))
        val stats = FaceDetector.computeContourStats(pts, boxLeft = 100f, boxTop = 100f, boxW = 200f, boxH = 200f)

        assertEquals(4, stats.size)
        // Normalized coords are (0,0), (0.5,0.5), (1,1) -> mean = 0.5, variance = ((0.25 + 0 + 0.25) / 3) = 1/6
        assertEquals(0.5f, stats[0], 1e-5f)
        assertEquals(0.5f, stats[1], 1e-5f)
        assertEquals(1f / 6f, stats[2], 1e-5f)
        assertEquals(1f / 6f, stats[3], 1e-5f)
    }

    @Test
    fun `non-finite landmark and contour coordinates never produce NaN in embedding`() {
        val emb = FaceDetector.extractGeometricEmbedding(
            boxLeft = 50f,
            boxTop = 50f,
            boxRight = 250f,
            boxBottom = 250f,
            leftEye = point(Float.NaN, 100f),
            rightEye = point(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY),
            noseBase = point(150f, 150f),
            mouthLeft = null,
            mouthRight = null,
            leftEar = null,
            rightEar = null,
            contourPoints = listOf(point(Float.NaN, Float.NaN), point(150f, 150f)),
        )
        assertEquals(FaceDetector.EMBEDDING_DIM, emb.size)
        assertTrue("Embedding must never contain NaN or Infinity", emb.all { it.isFinite() })
        val norm = sqrt(emb.sumOf { (it * it).toDouble() })
        assertEquals(1.0, norm, 1e-5)
    }

    @Test
    fun `normalizePixelBox clamps overhanging boxes to unit range and rejects zero-area or invalid boxes`() {
        val clamped = requireNotNull(
            FaceDetector.normalizePixelBox(
                left = -10f,
                top = -5f,
                right = 650f,
                bottom = 490f,
                imgW = 640f,
                imgH = 480f,
            ),
        )
        assertEquals(0f, clamped.left, 0f)
        assertEquals(0f, clamped.top, 0f)
        assertEquals(1f, clamped.right, 0f)
        assertEquals(1f, clamped.bottom, 0f)

        // Zero-area or completely out-of-frame boxes must be skipped (return null)
        assertNull(FaceDetector.normalizePixelBox(100f, 100f, 100f, 200f, 640f, 480f))
        assertNull(FaceDetector.normalizePixelBox(700f, 100f, 800f, 200f, 640f, 480f))
        assertNull(FaceDetector.normalizePixelBox(Float.NaN, 10f, 100f, 100f, 640f, 480f))
        assertNull(FaceDetector.normalizePixelBox(10f, 10f, 100f, 100f, 0f, 480f))
    }

    private fun mockBitmap(w: Int, h: Int, recycled: Boolean = false): Bitmap =
        Mockito.mock(Bitmap::class.java) { inv ->
            when (inv.method.name) {
                "getWidth" -> w
                "getHeight" -> h
                "isRecycled" -> recycled
                else -> null
            }
        }

    private fun mockMlFace(left: Int, top: Int, right: Int, bottom: Int): Face {
        val rect = Rect().apply {
            this.left = left
            this.top = top
            this.right = right
            this.bottom = bottom
        }
        assertEquals(left, rect.left)
        assertEquals(right, rect.right)
        return Mockito.mock(Face::class.java) { inv ->
            when (inv.method.name) {
                "getBoundingBox" -> rect
                else -> null
            }
        }
    }

    @Test(timeout = 15_000L)
    fun `concurrent close during in-flight detect defers closing old client until completion and recreates fresh client`() = runBlocking {
        val tempFile = Files.createTempFile("face_detector_lease_", ".jpg").toFile()
        try {
            withTimeout(10_000L) {
                class FakeMlKitClient(
                    val id: Int,
                    private val onDetect: suspend () -> List<Face>,
                ) : FaceDetector.MlKitFaceClient {
                    val closeCount = AtomicInteger(0)
                    val detectCount = AtomicInteger(0)

                    override suspend fun detect(bitmap: Bitmap): List<Face> {
                        detectCount.incrementAndGet()
                        return onDetect()
                    }

                    override fun close() {
                        closeCount.incrementAndGet()
                    }
                }

                val firstStarted = CompletableDeferred<Unit>()
                val firstReleaseGate = CompletableDeferred<Unit>()
                val createdClients = CopyOnWriteArrayList<FakeMlKitClient>()

                val seq = AtomicInteger(0)
                val detector = FaceDetector(
                    context = Mockito.mock(Context::class.java),
                    extractEmbeddings = false,
                    bitmapDecoder = { mockBitmap(200, 200) },
                    clientFactory = {
                        val id = seq.incrementAndGet()
                        val client = if (id == 1) {
                            FakeMlKitClient(id) {
                                firstStarted.complete(Unit)
                                firstReleaseGate.await()
                                listOf(mockMlFace(20, 20, 120, 120))
                            }
                        } else {
                            FakeMlKitClient(id) {
                                listOf(mockMlFace(40, 40, 160, 160))
                            }
                        }
                        createdClients += client
                        client
                    },
                )

                // 1. Start call 1 and wait until it holds lease on client #1
                val call1 = async { detector.detect(tempFile) }
                firstStarted.await()
                assertEquals(1, createdClients.size)
                val client1 = createdClients[0]
                assertEquals("Client #1 must stay open while call 1 is in flight", 0, client1.closeCount.get())

                // 2. Invoke close() concurrently while call 1 is still active -> close must be deferred!
                detector.close()
                assertEquals("Concurrent close() must NOT close client #1 while call 1 is in flight", 0, client1.closeCount.get())

                // 3. Call 2 after close() must allocate a fresh client #2 without interfering with call 1
                val result2 = detector.detect(tempFile)
                assertEquals(2, createdClients.size)
                val client2 = createdClients[1]
                assertNotSame(client1, client2)
                assertEquals(1, result2.faces.size)
                assertEquals(0, client1.closeCount.get())
                assertEquals(0, client2.closeCount.get())

                // 4. Release call 1 -> call 1 succeeds cleanly and client #1 closes exactly once
                firstReleaseGate.complete(Unit)
                val result1 = call1.await()
                assertEquals(1, result1.faces.size)
                assertEquals("Client #1 must close exactly once after in-flight call 1 finishes", 1, client1.closeCount.get())
                assertEquals("Client #2 must remain open until next close()", 0, client2.closeCount.get())

                // 5. Final close() closes idle client #2 immediately and is idempotent
                detector.close()
                detector.close()
                assertEquals(1, client1.closeCount.get())
                assertEquals(1, client2.closeCount.get())
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test(timeout = 15_000L)
    fun `concurrent close waits for all overlapping in-flight detects on the same client`() = runBlocking {
        val tempFile1 = Files.createTempFile("face_detector_dual_lease_1_", ".jpg").toFile()
        val tempFile2 = Files.createTempFile("face_detector_dual_lease_2_", ".jpg").toFile()
        try {
            withTimeout(10_000L) {
                val bitmap1 = mockBitmap(100, 100)
                val bitmap2 = mockBitmap(120, 100)
                assertNotSame(bitmap1, bitmap2)

                val started1 = CompletableDeferred<Unit>()
                val started2 = CompletableDeferred<Unit>()
                val gate1 = CompletableDeferred<Unit>()
                val gate2 = CompletableDeferred<Unit>()
                val factoryCalls = AtomicInteger(0)
                val client1CloseCount = AtomicInteger(0)
                val client2CloseCount = AtomicInteger(0)

                val detector = FaceDetector(
                    context = Mockito.mock(Context::class.java),
                    extractEmbeddings = false,
                    bitmapDecoder = { file ->
                        when (file.absolutePath) {
                            tempFile1.absolutePath -> bitmap1
                            tempFile2.absolutePath -> bitmap2
                            else -> throw AssertionError("Unexpected file decoded: ${file.absolutePath}")
                        }
                    },
                    clientFactory = {
                        val id = factoryCalls.incrementAndGet()
                        if (id == 1) {
                            object : FaceDetector.MlKitFaceClient {
                                override suspend fun detect(bitmap: Bitmap): List<Face> {
                                    return when {
                                        bitmap === bitmap1 -> {
                                            started1.complete(Unit)
                                            gate1.await()
                                            listOf(mockMlFace(10, 10, 80, 80))
                                        }
                                        bitmap === bitmap2 -> {
                                            started2.complete(Unit)
                                            gate2.await()
                                            listOf(mockMlFace(20, 10, 100, 80))
                                        }
                                        else -> throw AssertionError("Unexpected bitmap instance passed to client #1")
                                    }
                                }

                                override fun close() {
                                    client1CloseCount.incrementAndGet()
                                }
                            }
                        } else {
                            object : FaceDetector.MlKitFaceClient {
                                override suspend fun detect(bitmap: Bitmap): List<Face> =
                                    listOf(mockMlFace(15, 15, 75, 75))

                                override fun close() {
                                    client2CloseCount.incrementAndGet()
                                }
                            }
                        }
                    },
                )

                val d1 = async { detector.detect(tempFile1) }
                val d2 = async { detector.detect(tempFile2) }
                started1.await()
                started2.await()

                // Both overlapping detects must share a single ClientLease on client #1
                assertEquals("Overlapping detects must share one ML Kit client lease", 1, factoryCalls.get())

                detector.close()
                assertEquals("Client #1 must remain open while both overlapping detects are active", 0, client1CloseCount.get())

                // Release d1 first (bound deterministically to bitmap1 -> gate1)
                gate1.complete(Unit)
                assertEquals(1, d1.await().faces.size)
                assertEquals("Client must remain open while second overlapping detect is still active", 0, client1CloseCount.get())

                // Release d2 second (bound deterministically to bitmap2 -> gate2)
                gate2.complete(Unit)
                assertEquals(1, d2.await().faces.size)
                assertEquals("Client must close once after the last in-flight detect completes", 1, client1CloseCount.get())

                // Subsequent detect after close must lazily allocate a fresh client #2
                assertEquals(1, detector.detect(tempFile1).faces.size)
                assertEquals(2, factoryCalls.get())
                assertEquals(1, client1CloseCount.get())
                assertEquals(0, client2CloseCount.get())

                detector.close()
                assertEquals(1, client1CloseCount.get())
                assertEquals(1, client2CloseCount.get())
            }
        } finally {
            tempFile1.delete()
            tempFile2.delete()
        }
    }

    @Test(timeout = 15_000L)
    fun `in-flight detect exception during pending close still releases lease once and recreates fresh client`() = runBlocking {
        val tempFile = Files.createTempFile("face_detector_exc_lease_", ".jpg").toFile()
        try {
            withTimeout(10_000L) {
                val started = CompletableDeferred<Unit>()
                val failGate = CompletableDeferred<Unit>()
                val factoryCalls = AtomicInteger(0)
                val client1CloseCount = AtomicInteger(0)
                val client2CloseCount = AtomicInteger(0)

                val detector = FaceDetector(
                    context = Mockito.mock(Context::class.java),
                    extractEmbeddings = false,
                    bitmapDecoder = { mockBitmap(120, 120) },
                    clientFactory = {
                        val id = factoryCalls.incrementAndGet()
                        if (id == 1) {
                            object : FaceDetector.MlKitFaceClient {
                                override suspend fun detect(bitmap: Bitmap): List<Face> {
                                    started.complete(Unit)
                                    failGate.await()
                                    throw IllegalStateException("simulated ML Kit inference failure")
                                }

                                override fun close() {
                                    client1CloseCount.incrementAndGet()
                                }
                            }
                        } else {
                            object : FaceDetector.MlKitFaceClient {
                                override suspend fun detect(bitmap: Bitmap): List<Face> =
                                    listOf(mockMlFace(10, 10, 90, 90))

                                override fun close() {
                                    client2CloseCount.incrementAndGet()
                                }
                            }
                        }
                    },
                )

                // Catch only the expected domain exception so CancellationException / TimeoutCancellationException is never swallowed
                val failingCall = async {
                    try {
                        detector.detect(tempFile)
                        null
                    } catch (e: IllegalStateException) {
                        e
                    }
                }
                started.await()
                assertEquals(1, factoryCalls.get())
                assertEquals(0, client1CloseCount.get())

                // Request close() while detect is still in flight -> deferred until releaseLease
                detector.close()
                assertEquals("Client #1 must remain open while failing detect is still in flight", 0, client1CloseCount.get())

                // Unblock detect so it throws -> exception propagates and finally closes client #1 exactly once
                failGate.complete(Unit)
                val thrown = failingCall.await()
                assertNotNull("In-flight inference exception must propagate to caller", thrown)
                assertEquals("simulated ML Kit inference failure", thrown!!.message)
                assertEquals(
                    "Client #1 must close exactly once via releaseLease when in-flight detect throws",
                    1,
                    client1CloseCount.get(),
                )

                // Subsequent close() must not double-close client #1
                detector.close()
                assertEquals(1, client1CloseCount.get())

                // Subsequent detect() must cleanly acquire fresh client #2 and succeed
                val recovery = detector.detect(tempFile)
                assertEquals(2, factoryCalls.get())
                assertEquals(1, recovery.faces.size)
                assertEquals(1, client1CloseCount.get())
                assertEquals(0, client2CloseCount.get())

                detector.close()
                assertEquals(1, client1CloseCount.get())
                assertEquals(1, client2CloseCount.get())
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `detectWithSource returns empty cleanly without invoking ML Kit for bitmaps smaller than 32x32`() = runBlocking {
        val tempFile = Files.createTempFile("face_detector_small_", ".jpg").toFile()
        try {
            val factoryCalls = AtomicInteger(0)
            val detectCalls = AtomicInteger(0)
            var currentBitmap = mockBitmap(24, 24)

            val detector = FaceDetector(
                context = Mockito.mock(Context::class.java),
                extractEmbeddings = false,
                bitmapDecoder = { currentBitmap },
                clientFactory = {
                    factoryCalls.incrementAndGet()
                    object : FaceDetector.MlKitFaceClient {
                        override suspend fun detect(bitmap: Bitmap): List<Face> {
                            detectCalls.incrementAndGet()
                            return emptyList()
                        }

                        override fun close() = Unit
                    }
                },
            )

            val tooSmallCases = listOf(
                mockBitmap(24, 24),
                mockBitmap(640, 19),
                mockBitmap(19, 640),
                mockBitmap(31, 32),
                mockBitmap(32, 31),
                mockBitmap(0, 100),
                mockBitmap(64, 64, recycled = true),
            )
            for (bmp in tooSmallCases) {
                currentBitmap = bmp
                val res = detector.detectWithSource(tempFile)
                assertTrue(res.result.faces.isEmpty())
                assertNull(res.sourceBitmap)
            }
            assertEquals("ML Kit client must never be instantiated for < 32x32 or recycled bitmaps", 0, factoryCalls.get())
            assertEquals(0, detectCalls.get())

            // Exact 32x32 boundary must proceed to ML Kit
            currentBitmap = mockBitmap(FaceDetector.MIN_INPUT_DIM, FaceDetector.MIN_INPUT_DIM)
            detector.detectWithSource(tempFile)
            assertEquals(1, factoryCalls.get())
            assertEquals(1, detectCalls.get())
            detector.close()
        } finally {
            tempFile.delete()
        }
    }
}
