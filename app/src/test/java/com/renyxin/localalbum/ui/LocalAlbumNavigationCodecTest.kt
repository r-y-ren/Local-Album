package com.renyxin.localalbum.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class LocalAlbumNavigationCodecTest {

    @Test
    fun encodeAndDecode_tagDetail_andSmartTagDetail_roundTrip() {
        val tagDetail = Screen.TagDetail(tagId = 42L, fallbackName = "旅行")
        val tagTokens = encodeScreen(tagDetail)
        assertNotNull(tagTokens)
        assertEquals(tagDetail, decodeScreen(tagTokens!!))

        val smartDetail = Screen.SmartTagDetail(smartTagKey = "AIGC")
        val smartTokens = encodeScreen(smartDetail)
        assertNotNull(smartTokens)
        assertEquals(smartDetail, decodeScreen(smartTokens!!))
    }

    @Test
    fun decodeScreen_legacyTagSearch_upgradesToTagDetail() {
        assertEquals(
            Screen.TagDetail(tagId = 99L),
            decodeScreen(listOf("tag-search", "99")),
        )
    }

    @Test
    fun navigationStateKey_uniqueForTagAndSmartTagDetails() {
        assertEquals("tag-detail:42", navigationStateKey(Screen.TagDetail(42L, "旅行")))
        assertEquals("smart-tag-detail:AIGC", navigationStateKey(Screen.SmartTagDetail("AIGC")))
    }

    @Test
    fun encodeAndDecode_settingsSubpages_roundTrip_andUniqueKeys() {
        val destinations = listOf(
            Screen.SettingsLocalLibrary to "settings-local-library",
            Screen.SettingsExternalStorage to "settings-external-storage",
            Screen.SettingsRemoteCache to "settings-remote-cache",
            Screen.SettingsBackupRestore to "settings-backup-restore",
            Screen.Edition("lan-companion") to "edition:lan-companion",
        )
        destinations.forEach { (screen, expectedKey) ->
            val encoded = encodeScreen(screen)
            assertNotNull("Expected non-null encoding for $screen", encoded)
            assertEquals(screen, decodeScreen(encoded!!))
            assertEquals(expectedKey, navigationStateKey(screen))
        }
    }
}
