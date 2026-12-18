package com.renyxin.localalbum.ui.screens

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.Player
import androidx.paging.PagingData
import com.renyxin.localalbum.core.media.VideoTimelineMarker
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.ui.Screen
import com.renyxin.localalbum.ui.decodeScreen
import com.renyxin.localalbum.ui.encodeScreen
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.ThemeMode
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class VideoTimelineMarkersTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var harness: FullSimulatedUserAppHarness? = null

    private fun createHarness(): FullSimulatedUserAppHarness =
        FullSimulatedUserAppHarness(SimulatedUserAppHarness.HarnessConfig()).also { harness = it }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun featureStoreTimelineMarkers_renderInFullViewer_andTapInvokesSeek() {
        val h = createHarness()
        val videoEntity = runBlocking {
            val v = h.seeder.seedVideo("DCIM/Trips/beach_video.mp4", durationMs = 60_000L)
            h.database.featureStoreDao().insert(
                FeatureStoreEntity(
                    filePath = v.filePath,
                    pluginId = VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS,
                    featureType = "timeline_markers",
                    dataJson = """
                        [
                          {"timestampMs": 12000, "kind": "face", "label": "小明", "faceKey": "fk_1"},
                          {"timestampMs": 45500, "kind": "asr", "label": "海边日落"}
                        ]
                    """.trimIndent(),
                    schemaJson = "[]",
                    modelVersion = 1,
                ),
            )
            h.seeder.commitAndPublish()
            v
        }

        val parsed = runBlocking {
            EditionUiContribution.loadVideoMarkers(h.albumViewModel, videoEntity.filePath)
        }
        assertEquals(2, parsed.size)
        assertEquals(12_000L, parsed[0].timestampMs)
        assertEquals("小明", parsed[0].label)
        assertEquals(45_500L, parsed[1].timestampMs)
        assertEquals("海边日落", parsed[1].label)

        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val videoItem = MediaItem(
            id = "vid-1",
            filePath = videoEntity.filePath,
            fileName = videoEntity.fileName,
            type = MediaType.VIDEO,
            durationMs = 60_000L,
            capturedAt = now,
            modifiedAt = now,
        )
        val seeks = mutableListOf<Long>()
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                MediaViewerScreen(
                    mediaPaging = flowOf(PagingData.from(listOf(videoItem))),
                    initialPath = videoItem.filePath,
                    onBack = {},
                    loadVideoMarkers = { path ->
                        EditionUiContribution.loadVideoMarkers(h.albumViewModel, path)
                    },
                    onVideoSeekTo = { seeks.add(it) },
                )
            }
        }

        ComposeE2eUtils.waitUntilText(composeRule, "0:12 · 小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "0:45 · 海边日落").assertIsDisplayed()

        composeRule.onNodeWithText("0:12 · 小明").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue("Tapping marker chip must invoke seek to 12_000L", 12_000L in seeks)
    }

    @Test
    fun screenCodec_viewerV2RoundTripsInitialSeekMs_andDecodesLegacyViewer() {
        val viewerV2 = Screen.MediaViewer(
            initialPath = "/dcim/trip.mp4",
            queryContext = MediaQueryContext.Single,
            returnTo = Screen.Search,
            initialSeekMs = 45_500L,
        )
        val encoded = encodeScreen(viewerV2)
        assertNotNull(encoded)
        assertEquals("viewer-v2", encoded!!.first())
        val decoded = decodeScreen(encoded) as? Screen.MediaViewer
        assertEquals(viewerV2, decoded)

        val legacyTokens = listOf("viewer", "/dcim/legacy.mp4", "ctx-single", "main")
        val decodedLegacy = decodeScreen(legacyTokens) as? Screen.MediaViewer
        assertNotNull(decodedLegacy)
        assertEquals("/dcim/legacy.mp4", decodedLegacy!!.initialPath)
        assertNull(decodedLegacy.initialSeekMs)
        assertEquals(Screen.Main, decodedLegacy.returnTo)
    }

    @Test
    fun videoContent_withInitialSeekMs_seeksOnceOnPlayerStateReady() {
        val listeners = mutableListOf<Player.Listener>()
        val playerSeeks = mutableListOf<Long>()
        val callbackSeeks = mutableListOf<Long>()
        var playbackState = Player.STATE_IDLE

        val fakePlayer = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.add(it) }
                    Unit
                }
                "removeListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.remove(it) }
                    Unit
                }
                "getPlaybackState" -> playbackState
                "getDuration" -> 60_000L
                "getCurrentPosition" -> playerSeeks.lastOrNull() ?: 0L
                "seekTo" -> {
                    if (args != null && args.isNotEmpty()) {
                        playerSeeks.add((args[0] as Number).toLong())
                    }
                    Unit
                }
                "getApplicationLooper" -> Looper.getMainLooper()
                "isPlaying" -> false
                "getPlayWhenReady" -> true
                "getIsLoading" -> false
                "getVolume" -> 1f
                "getRepeatMode" -> Player.REPEAT_MODE_OFF
                "getShuffleModeEnabled" -> false
                "getMediaItemCount" -> 0
                "isCommandAvailable" -> false
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> null
                }
            }
        } as Player

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                VideoContent(
                    filePath = "/dcim/clip.mp4",
                    durationMs = 60_000L,
                    isCurrentPage = true,
                    chromeVisible = true,
                    onShowChrome = {},
                    onToggleChrome = {},
                    onChromeAutoHide = {},
                    onPlaybackActiveChanged = {},
                    initialSeekMs = 45_500L,
                    onSeekTo = { callbackSeeks.add(it) },
                    playerFactory = { fakePlayer },
                )
            }
        }

        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue("Player listener must be attached when initialSeekMs triggers PLAYING", listeners.isNotEmpty())

        composeRule.runOnUiThread {
            playbackState = Player.STATE_READY
            listeners.toList().forEach { it.onPlaybackStateChanged(Player.STATE_READY) }
            // Firing STATE_READY a second time must NOT re-seek
            listeners.toList().forEach { it.onPlaybackStateChanged(Player.STATE_READY) }
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)

        assertEquals(listOf(45_500L), playerSeeks)
        assertEquals(listOf(45_500L), callbackSeeks)
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun parseFromJson_andViewer_rejectJsonNullFields_withoutRenderingLiteralNullChips() {
        val allNullJson = """[{"timestampMs":1000,"kind":null,"label":null,"faceKey":null}]"""
        assertEquals(emptyList<VideoTimelineMarker>(), VideoTimelineMarker.parseFromJson(allNullJson))

        val nullKindAndFaceKeyJson = """[{"timestampMs":1000,"kind":null,"label":"海边日落","faceKey":null}]"""
        val parsed = VideoTimelineMarker.parseFromJson(nullKindAndFaceKeyJson)
        assertEquals(
            listOf(VideoTimelineMarker(timestampMs = 1000L, kind = "vlm", label = "海边日落", faceKey = null)),
            parsed,
        )

        val h = createHarness()
        val videoEntity = runBlocking {
            val v = h.seeder.seedVideo("DCIM/Trips/beach_sunset_clip.mp4", durationMs = 30_000L)
            h.database.featureStoreDao().insert(
                FeatureStoreEntity(
                    filePath = v.filePath,
                    pluginId = VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS,
                    featureType = "timeline_markers",
                    dataJson = """
                        [
                          {"timestampMs": 1000, "kind": null, "label": null, "faceKey": null},
                          {"timestampMs": 5000, "kind": null, "label": "海边日落", "faceKey": null}
                        ]
                    """.trimIndent(),
                    schemaJson = "[]",
                    modelVersion = 1,
                ),
            )
            h.seeder.commitAndPublish()
            v
        }

        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val videoItem = MediaItem(
            id = "vid-null",
            filePath = videoEntity.filePath,
            fileName = videoEntity.fileName,
            type = MediaType.VIDEO,
            durationMs = 30_000L,
            capturedAt = now,
            modifiedAt = now,
        )
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                MediaViewerScreen(
                    mediaPaging = flowOf(PagingData.from(listOf(videoItem))),
                    initialPath = videoItem.filePath,
                    onBack = {},
                    loadVideoMarkers = { path ->
                        EditionUiContribution.loadVideoMarkers(h.albumViewModel, path)
                    },
                )
            }
        }

        ComposeE2eUtils.waitUntilText(composeRule, "0:05 · 海边日落").assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodes(hasText("null", substring = true, ignoreCase = true))
                .fetchSemanticsNodes()
                .size,
        )
    }

    @Test
    fun videoContent_autoHidePausesWhenKeepChromeOpen_andResetsOnMarkerInteraction() {
        val listeners = mutableListOf<Player.Listener>()
        val fakePlayer = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.add(it) }
                    Unit
                }
                "removeListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.remove(it) }
                    Unit
                }
                "getPlaybackState" -> Player.STATE_READY
                "getDuration" -> 60_000L
                "getCurrentPosition" -> 0L
                "getApplicationLooper" -> Looper.getMainLooper()
                "isPlaying" -> true
                "getPlayWhenReady" -> true
                "getVolume" -> 1f
                "getRepeatMode" -> Player.REPEAT_MODE_OFF
                "getMediaItemCount" -> 0
                "isCommandAvailable" -> false
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> null
                }
            }
        } as Player

        val keepChromeOpen = androidx.compose.runtime.mutableStateOf(true)
        val autoHideCalls = AtomicInteger(0)
        val markers = listOf(
            VideoTimelineMarker(timestampMs = 12_000L, kind = "scene", label = "高光"),
        )

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                VideoContent(
                    filePath = "/dcim/clip_timer.mp4",
                    durationMs = 60_000L,
                    isCurrentPage = true,
                    chromeVisible = true,
                    onShowChrome = {},
                    onToggleChrome = {},
                    onChromeAutoHide = { autoHideCalls.incrementAndGet() },
                    onPlaybackActiveChanged = {},
                    initialSeekMs = 0L,
                    loadVideoMarkers = { markers },
                    playerFactory = { fakePlayer },
                    keepChromeOpen = keepChromeOpen.value,
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()

        composeRule.runOnUiThread {
            listeners.toList().forEach { it.onIsPlayingChanged(true) }
        }
        composeRule.mainClock.advanceTimeBy(5_000L)
        composeRule.waitForIdle()
        assertEquals("keepChromeOpen=true must suppress auto-hide", 0, autoHideCalls.get())

        composeRule.runOnUiThread { keepChromeOpen.value = false }
        composeRule.mainClock.advanceTimeBy(2_500L)
        composeRule.waitForIdle()
        assertEquals(0, autoHideCalls.get())

        // Tapping a marker bubble resets the 4s auto-hide timer
        composeRule.onNodeWithText("0:12 · 高光").performClick()
        composeRule.mainClock.advanceTimeBy(2_500L)
        composeRule.waitForIdle()
        assertEquals("Marker interaction must reset auto-hide timer", 0, autoHideCalls.get())

        // Advancing past 4s idle after the last interaction triggers auto-hide
        composeRule.mainClock.advanceTimeBy(2_000L)
        composeRule.waitForIdle()
        assertEquals(1, autoHideCalls.get())
    }

    @Test
    fun resolveShareMimeType_returnsConcreteMimeTypesAndSensibleFallbacks() {
        assertEquals("video/mp4", resolveShareMimeType("ext://lib1/2026/clip.MP4", MediaType.VIDEO))
        assertEquals("video/x-matroska", resolveShareMimeType("ext://lib1/2026/movie.mkv", MediaType.VIDEO))
        assertEquals("video/quicktime", resolveShareMimeType("/dcim/clip.mov", MediaType.VIDEO))
        assertEquals("video/*", resolveShareMimeType("/dcim/clip.unknownext", MediaType.VIDEO))
        assertEquals("image/jpeg", resolveShareMimeType("/dcim/pic.jpeg", MediaType.IMAGE))
        assertEquals("image/*", resolveShareMimeType("/dcim/pic.raw", MediaType.IMAGE))
    }
}
