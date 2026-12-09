package com.renyxin.localalbum.core.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanMediaUpgradeClientPrivacyTest {

    @Test
    fun normalizeBaseUrl_allowsLocalAndPrivateLanHosts_andRejectsPublicInternetHosts() {
        val allowed = listOf(
            "http://127.0.0.1:8765",
            "http://localhost:8765",
            "http://192.168.8.153:8765",
            "10.0.0.5:8765",
            "http://172.16.1.9:8765",
            "http://100.73.1.3:8765",
            "http://my-pc.local:8765",
            "http://[::1]:8765",
            "http://[fd12:3456:789a::1]:8765",
        )
        for (url in allowed) {
            val norm = LanMediaUpgradeClient.normalizeBaseUrl(url)
            assertTrue("Expected http(s) prefix for $url -> $norm", norm.startsWith("http://"))
        }
        assertEquals("http://192.168.8.153:8765", LanMediaUpgradeClient.normalizeBaseUrl("192.168.8.153:8765/"))

        val rejected = listOf(
            "https://api.openai.com",
            "http://example.com:8765",
            "http://8.8.8.8:8765",
            "http://172.32.0.1:8765",
            "http://192.169.1.1:8765",
            "http://100.128.0.1:8765",
            "http://[2001:4860:4860::8888]:8765",
        )
        for (url in rejected) {
            val err = runCatching { LanMediaUpgradeClient.normalizeBaseUrl(url) }.exceptionOrNull()
            assertTrue("Public URL must be rejected: $url", err is IllegalArgumentException)
        }
        assertFalse(LanMediaUpgradeClient.isPrivateOrLanHost("api.openai.com"))
    }
}
