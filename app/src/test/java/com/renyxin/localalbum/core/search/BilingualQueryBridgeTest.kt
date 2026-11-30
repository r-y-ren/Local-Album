package com.renyxin.localalbum.core.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BilingualQueryBridgeTest {

    @Test
    fun `pure English query passes through cleanly`() {
        assertEquals("golden hour beach sunset", BilingualQueryBridge.toClipPrompt("golden hour beach sunset"))
    }

    @Test
    fun `Chinese real photo phrase translates to English visual prompt`() {
        val prompt = BilingualQueryBridge.toClipPrompt("海边日落")
        val lower = prompt.lowercase()
        assertTrue("Expected beach/sunset terms, got: $prompt", lower.contains("beach") && lower.contains("sunset"))
        assertFalse("Should not leak untranslated CJK when fully matched: $prompt", BilingualQueryBridge.containsCjk(prompt))
    }

    @Test
    fun `Chinese anime and cosplay queries preserve uncensored dual-domain vocabulary`() {
        val animePrompt = BilingualQueryBridge.toClipPrompt("二次元白发少女插画").lowercase()
        assertTrue("Expected anime/illustration terms, got: $animePrompt", animePrompt.contains("anime"))
        assertTrue("Expected illustration/artwork terms, got: $animePrompt", animePrompt.contains("illustration"))
        assertTrue("Expected white hair terms, got: $animePrompt", animePrompt.contains("white hair"))

        val cosPrompt = BilingualQueryBridge.toClipPrompt("漫展汉服摄影").lowercase()
        assertTrue("Expected hanfu/traditional terms, got: $cosPrompt", cosPrompt.contains("hanfu"))
    }

    @Test
    fun `mixed Chinese and English query combines both`() {
        val prompt = BilingualQueryBridge.toClipPrompt("夜晚 cyberpunk 霓虹街景").lowercase()
        assertTrue(prompt.contains("cyberpunk"))
        assertTrue(prompt.contains("neon") || prompt.contains("night"))
    }

    @Test
    fun `blank input returns empty string`() {
        assertEquals("", BilingualQueryBridge.toClipPrompt("   "))
    }
}
