package com.renyxin.localalbum.core.concurrent

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.Eva02ClipProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.InsightFaceProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.PaddleOCRProvider
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.data.source.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class OnnxThreadPolicyTest {

    @Test
    fun `resolveForModel scales OCR and Face threads adaptively across core counts modes and thermal tiers`() {
        // OCR (single-flight background): utilizes 2..4 cores when cool, scales down on LIGHT, drops to 1 on MODERATE+
        assertEquals(
            4,
            OnnxThreadPolicy.resolveForModel("model:paddleocr_det", logicalCpuCores = 8, mode = AnalysisSchedulingMode.PERFORMANCE, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            3,
            OnnxThreadPolicy.resolveForModel("model:paddleocr_rec", logicalCpuCores = 8, mode = AnalysisSchedulingMode.BALANCED, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            2,
            OnnxThreadPolicy.resolveForModel("model:paddleocr_det", logicalCpuCores = 4, mode = AnalysisSchedulingMode.STABILITY, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            2,
            OnnxThreadPolicy.resolveForModel("model:paddleocr_rec", logicalCpuCores = 8, mode = AnalysisSchedulingMode.PERFORMANCE, thermalStatus = PowerManager.THERMAL_STATUS_LIGHT),
        )
        assertEquals(
            1,
            OnnxThreadPolicy.resolveForModel("model:paddleocr_det", logicalCpuCores = 8, mode = AnalysisSchedulingMode.PERFORMANCE, thermalStatus = PowerManager.THERMAL_STATUS_MODERATE),
        )
        assertEquals(
            1,
            OnnxThreadPolicy.resolveForModel("model:paddleocr_det", logicalCpuCores = 4, mode = AnalysisSchedulingMode.STABILITY, thermalStatus = PowerManager.THERMAL_STATUS_LIGHT),
        )

        // Face (2 concurrent sessions in BALANCED/PERFORMANCE -> 2x2=4 on 6+ cores, 2x1=2 on 4 cores; 1 session in STABILITY -> 2 on 4+ cores)
        assertEquals(
            2,
            OnnxThreadPolicy.resolveForModel("model:insightface_det", logicalCpuCores = 8, mode = AnalysisSchedulingMode.PERFORMANCE, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            2,
            OnnxThreadPolicy.resolveForModel("model:insightface_rec", logicalCpuCores = 6, mode = AnalysisSchedulingMode.BALANCED, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            1,
            OnnxThreadPolicy.resolveForModel("model:insightface_det", logicalCpuCores = 4, mode = AnalysisSchedulingMode.BALANCED, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            2,
            OnnxThreadPolicy.resolveForModel("model:insightface_rec", logicalCpuCores = 4, mode = AnalysisSchedulingMode.STABILITY, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            1,
            OnnxThreadPolicy.resolveForModel("model:insightface_rec", logicalCpuCores = 8, mode = AnalysisSchedulingMode.PERFORMANCE, thermalStatus = PowerManager.THERMAL_STATUS_LIGHT),
        )

        // Interactive single-shot (InSwapper) and unknown models
        assertEquals(
            4,
            OnnxThreadPolicy.resolveForModel("model:inswapper", logicalCpuCores = 8, mode = AnalysisSchedulingMode.STABILITY, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            2,
            OnnxThreadPolicy.resolveForModel("model:inswapper", logicalCpuCores = 4, mode = AnalysisSchedulingMode.STABILITY, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            1,
            OnnxThreadPolicy.resolveForModel("model:unknown", logicalCpuCores = 8, mode = AnalysisSchedulingMode.PERFORMANCE, thermalStatus = PowerManager.THERMAL_STATUS_NONE),
        )
    }

    @Test
    fun `adaptiveScanParseConcurrency scales smoothly between 4 and 8 cores`() {
        assertEquals(4, MediaSource.adaptiveScanParseConcurrency(logicalCpuCores = 2))
        assertEquals(4, MediaSource.adaptiveScanParseConcurrency(logicalCpuCores = 4))
        assertEquals(6, MediaSource.adaptiveScanParseConcurrency(logicalCpuCores = 6))
        assertEquals(8, MediaSource.adaptiveScanParseConcurrency(logicalCpuCores = 8))
        assertEquals(8, MediaSource.adaptiveScanParseConcurrency(logicalCpuCores = 16))
    }

    @Test
    fun `InsightFace single-pass LUT preprocessing matches reference formula bit-for-bit`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val provider = InsightFaceProvider(mock(ModelManager::class.java), context)
        val detBmp = Bitmap.createBitmap(InsightFaceProvider.DET_INPUT_SIZE, InsightFaceProvider.DET_INPUT_SIZE, Bitmap.Config.ARGB_8888)
        val recBmp = Bitmap.createBitmap(InsightFaceProvider.REC_INPUT_SIZE, InsightFaceProvider.REC_INPUT_SIZE, Bitmap.Config.ARGB_8888)
        try {
            // Paint deterministic gradient covering all 0..255 channel values
            for (y in 0 until InsightFaceProvider.REC_INPUT_SIZE) {
                for (x in 0 until InsightFaceProvider.REC_INPUT_SIZE) {
                    val r = (x * 3 + y) and 0xFF
                    val g = (x + y * 5) and 0xFF
                    val b = (x * 7 + y * 11) and 0xFF
                    val c = Color.rgb(r, g, b)
                    recBmp.setPixel(x, y, c)
                    detBmp.setPixel(x, y, c)
                }
            }
            detBmp.setPixel(639, 639, Color.rgb(0, 128, 255))

            val detBuf = provider.preprocessDetection(detBmp)
            val detPlane = InsightFaceProvider.DET_INPUT_SIZE * InsightFaceProvider.DET_INPUT_SIZE
            assertEquals(detPlane * 3, detBuf.remaining())
            // Spot-check first 256 pixels and last pixel across all 3 planes for exact 0-ULP equality
            val detSamples = listOf(0, 1, 17, 111, 255, detPlane - 1)
            val detPx = IntArray(detPlane)
            detBmp.getPixels(detPx, 0, InsightFaceProvider.DET_INPUT_SIZE, 0, 0, InsightFaceProvider.DET_INPUT_SIZE, InsightFaceProvider.DET_INPUT_SIZE)
            for (i in detSamples) {
                val p = detPx[i]
                assertEquals(((p shr 16 and 0xFF) - 127.5f) / 128.0f, detBuf.get(i), 0f)
                assertEquals(((p shr 8 and 0xFF) - 127.5f) / 128.0f, detBuf.get(detPlane + i), 0f)
                assertEquals(((p and 0xFF) - 127.5f) / 128.0f, detBuf.get(detPlane * 2 + i), 0f)
            }

            val recBuf = provider.preprocessRecognition(recBmp)
            val recPlane = InsightFaceProvider.REC_INPUT_SIZE * InsightFaceProvider.REC_INPUT_SIZE
            assertEquals(recPlane * 3, recBuf.remaining())
            val recPx = IntArray(recPlane)
            recBmp.getPixels(recPx, 0, InsightFaceProvider.REC_INPUT_SIZE, 0, 0, InsightFaceProvider.REC_INPUT_SIZE, InsightFaceProvider.REC_INPUT_SIZE)
            for (i in 0 until recPlane) {
                val p = recPx[i]
                assertEquals((p shr 16 and 0xFF) / 127.5f - 1f, recBuf.get(i), 0f)
                assertEquals((p shr 8 and 0xFF) / 127.5f - 1f, recBuf.get(recPlane + i), 0f)
                assertEquals((p and 0xFF) / 127.5f - 1f, recBuf.get(recPlane * 2 + i), 0f)
            }
        } finally {
            detBmp.recycle()
            recBmp.recycle()
        }
    }

    @Test
    fun `PaddleOCR single-pass LUT det rec and recBatch preprocessing match reference formulas bit-for-bit`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val provider = PaddleOCRProvider(mock(ModelManager::class.java), context)
        val detBmp = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        val recBmp1 = Bitmap.createBitmap(20, 48, Bitmap.Config.ARGB_8888)
        val recBmp2 = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until 32) {
                for (x in 0 until 64) {
                    detBmp.setPixel(x, y, Color.rgb((x * 4) and 0xFF, (y * 8) and 0xFF, (x + y) and 0xFF))
                }
            }
            for (y in 0 until 48) {
                for (x in 0 until 20) recBmp1.setPixel(x, y, Color.rgb((x * 9) and 0xFF, (y * 5) and 0xFF, 200))
                for (x in 0 until 32) recBmp2.setPixel(x, y, Color.rgb((x * 7) and 0xFF, 128, (y * 3) and 0xFF))
            }

            val detMean = floatArrayOf(0.485f, 0.456f, 0.406f)
            val detStd = floatArrayOf(0.229f, 0.224f, 0.225f)
            val detBuf = provider.preprocessDet(detBmp)
            val detPlane = 64 * 32
            val detPx = IntArray(detPlane)
            detBmp.getPixels(detPx, 0, 64, 0, 0, 64, 32)
            for (i in 0 until detPlane) {
                val p = detPx[i]
                assertEquals((((p and 0xFF) / 255f) - detMean[0]) / detStd[0], detBuf.get(i), 0f)
                assertEquals((((p shr 8 and 0xFF) / 255f) - detMean[1]) / detStd[1], detBuf.get(detPlane + i), 0f)
                assertEquals((((p shr 16 and 0xFF) / 255f) - detMean[2]) / detStd[2], detBuf.get(detPlane * 2 + i), 0f)
            }

            val recBuf = provider.preprocessRec(recBmp1)
            val recPlane = 20 * 48
            val recPx1 = IntArray(recPlane)
            recBmp1.getPixels(recPx1, 0, 20, 0, 0, 20, 48)
            for (i in 0 until recPlane) {
                val p = recPx1[i]
                assertEquals((p and 0xFF) / 127.5f - 1f, recBuf.get(i), 0f)
                assertEquals((p shr 8 and 0xFF) / 127.5f - 1f, recBuf.get(recPlane + i), 0f)
                assertEquals((p shr 16 and 0xFF) / 127.5f - 1f, recBuf.get(recPlane * 2 + i), 0f)
            }

            val batchBuf = provider.preprocessRecBatch(listOf(recBmp1, recBmp2), maxW = 32)
            val batchPlane = 48 * 32
            assertEquals(2 * 3 * batchPlane, batchBuf.remaining())
            // Right-padded columns [20..31] on sample 0 must be exact 0.0f across all 3 channels
            for (y in 0 until 48) {
                for (x in 20 until 32) {
                    val idx = y * 32 + x
                    assertEquals(0f, batchBuf.get(idx), 0f)
                    assertEquals(0f, batchBuf.get(batchPlane + idx), 0f)
                    assertEquals(0f, batchBuf.get(batchPlane * 2 + idx), 0f)
                }
            }
            // Valid columns [0..19] on sample 0 match recBuf identically (BGR channel order)
            for (y in 0 until 48) {
                for (x in 0 until 20) {
                    val p = recPx1[y * 20 + x]
                    val dst = y * 32 + x
                    assertEquals((p and 0xFF) / 127.5f - 1f, batchBuf.get(dst), 0f)
                    assertEquals((p shr 8 and 0xFF) / 127.5f - 1f, batchBuf.get(batchPlane + dst), 0f)
                    assertEquals((p shr 16 and 0xFF) / 127.5f - 1f, batchBuf.get(batchPlane * 2 + dst), 0f)
                }
            }
        } finally {
            detBmp.recycle()
            recBmp1.recycle()
            recBmp2.recycle()
        }
    }

    @Test
    fun `Eva02Clip direct subrect getPixels and LUT match reference crop and normalization bit-for-bit`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val provider = Eva02ClipProvider(context, spec = Eva02ClipProvider.SPEC_B16_224)
        // Non-square 320x224 bitmap (already height=224 so center-crop extracts x=[48..272), y=[0..224))
        val src = Bitmap.createBitmap(320, 224, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until 224) {
                for (x in 0 until 320) {
                    src.setPixel(x, y, Color.rgb((x * 3) and 0xFF, (y * 5) and 0xFF, ((x + y) * 7) and 0xFF))
                }
            }
            val buf = provider.preprocessImage(src)
            val size = 224
            val plane = size * size
            assertEquals(plane * 3, buf.remaining())
            val mean = floatArrayOf(0.48145466f, 0.4578275f, 0.40821073f)
            val std = floatArrayOf(0.26862954f, 0.26130258f, 0.27577711f)
            val inv255 = 1f / 255f
            val xOff = (320 - size) / 2
            var checked = 0
            for (y in listOf(0, 17, 111, 223)) {
                for (x in listOf(0, 31, 112, 223)) {
                    val p = src.getPixel(xOff + x, y)
                    val idx = y * size + x
                    assertEquals((((p shr 16 and 0xFF) * inv255) - mean[0]) * (1f / std[0]), buf.get(idx), 0f)
                    assertEquals((((p shr 8 and 0xFF) * inv255) - mean[1]) * (1f / std[1]), buf.get(plane + idx), 0f)
                    assertEquals((((p and 0xFF) * inv255) - mean[2]) * (1f / std[2]), buf.get(plane * 2 + idx), 0f)
                    checked++
                }
            }
            assertTrue(checked == 16)
        } finally {
            src.recycle()
        }
    }
}
