package com.renyxin.localalbum.core.analysis

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityAnalyzerTest {
    private val analyzer = QualityAnalyzer()

    @Test
    fun `sharp high-contrast colorful pattern scores well and is not blurry`() {
        val w = 32
        val h = 32
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if ((x + y) % 2 == 0) 0xFFE05040.toInt() else 0xFF2080C0.toInt()
        }
        val res = analyzer.scorePixels(pixels, w, h)
        assertFalse("锐利高对比棋盘图案不应判为模糊: blur=${res.blurScore}", res.isTooBlurry)
        assertTrue("锐利图案清晰度分应高于 0.8: ${res.blurScore}", res.blurScore > 0.8f)
        assertTrue("彩色图案色彩分应高于 0.8: ${res.colorScore}", res.colorScore > 0.8f)
        assertTrue("综合质量分应高于 0.7: ${res.overall}", res.overall > 0.7f)
    }

    @Test
    fun `flat uniform image is detected as blurry with zero contrast and color`() {
        val w = 32
        val h = 32
        val pixels = IntArray(w * h) { 0xFF808080.toInt() }
        val res = analyzer.scorePixels(pixels, w, h)
        assertTrue("纯色无纹理图应判为模糊", res.isTooBlurry)
        assertTrue("纯灰曝光接近理想值: ${res.exposureScore}", res.exposureScore > 0.95f)
        assertTrue("纯灰对比度为 0: ${res.contrastScore}", res.contrastScore < 0.01f)
        assertTrue("纯灰饱和度为 0: ${res.colorScore}", res.colorScore < 0.01f)
    }
}
