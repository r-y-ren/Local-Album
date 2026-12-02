package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.renyxin.localalbum.core.exif.AigcMetadataExtractor
import com.renyxin.localalbum.core.exif.ExifExtractor
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.TempMediaFileFactory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Shared E2E smoke test suite executing against BOTH `fullDebug` and `liteDebug`.
 *
 * Exercises the 100% REAL production stack (Compose UI `LocalAlbumApp` + `OnboardingScreen` +
 * `AlbumViewModel` + `SettingsViewModel` + `AlbumRepository` + `SettingsRepository` + Room v36
 * SQLite/FTS4/Paging 3 + Preferences DataStore + real media files).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class SmokeE2eTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var harness: SimulatedUserAppHarness? = null

    private fun createHarness(
        config: SimulatedUserAppHarness.HarnessConfig = SimulatedUserAppHarness.HarnessConfig(),
    ): SimulatedUserAppHarness = SimulatedUserAppHarness(config).also { harness = it }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    @Test
    fun onboarding_fullFlow_selectsDarkTheme_andEntersMainTimeline() {
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                onboardingCompleted = false,
                initialThemeMode = 0,
            ),
        )
        runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/photo_a.png", color = Color.BLUE)
            h.seeder.seedPhoto("DCIM/Camera/photo_b.png", color = Color.RED)
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)

        // Step 0: Welcome
        ComposeE2eUtils.waitUntilText(composeRule, "LocalAlbum").assertIsDisplayed()
        composeRule.onNodeWithText("下一步").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        // Step 1: Select Dark theme
        ComposeE2eUtils.waitUntilText(composeRule, "选择主题").assertIsDisplayed()
        composeRule.onNodeWithText("深色模式").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithText("下一步").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        // Step 2: Ready
        ComposeE2eUtils.waitUntilText(composeRule, "准备就绪！").assertIsDisplayed()
        composeRule.onNodeWithText("开始使用").performClick()

        // Main Home Timeline renders seeded photo & bottom tab
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "photo_a.png").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("照片") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        ).assertIsDisplayed()

        // Verify real Preferences DataStore persistence
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "DataStore onboarding & dark theme persistence") {
            val state = h.readSettingsState()
            state.onboardingCompleted && state.themeMode == 2
        }
        val persisted = h.readSettingsState()
        assertTrue("onboardingCompleted must be persisted as true", persisted.onboardingCompleted)
        assertEquals("Dark theme (mode=2) must be persisted in DataStore", 2, persisted.themeMode)
    }

    @Test
    fun onboarding_skip_entersMainTimelineImmediately() {
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                onboardingCompleted = false,
                initialThemeMode = 0,
            ),
        )
        runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/photo_a.png")
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)

        ComposeE2eUtils.waitUntilText(composeRule, "LocalAlbum").assertIsDisplayed()
        composeRule.onNodeWithText("跳过").performClick()

        ComposeE2eUtils.waitUntilContentDescription(composeRule, "photo_a.png").assertIsDisplayed()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "DataStore onboardingCompleted=true after skip") {
            h.readSettingsState().onboardingCompleted
        }
        assertTrue(h.readSettingsState().onboardingCompleted)
    }

    @Test
    fun mainShell_rendersSeededTimeline_navigatesAllFourTabs_andEnforcesEditionQuickAccess() {
        val h = createHarness()
        runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/morning.png", color = Color.YELLOW)
            h.seeder.seedPhoto("DCIM/Camera/noon.png", color = Color.GREEN)
            h.seeder.seedPhoto("Pictures/Trips/kyoto.png", color = Color.CYAN)
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)

        // 1. Home ("照片") renders seeded photos and QuickAccess cards
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "morning.png").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "kyoto.png").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "收藏").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "精选").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "重复照片").assertIsDisplayed()

        // Edition-aware QuickAccess check
        if (h.isFullEdition) {
            ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
            ComposeE2eUtils.waitUntilText(composeRule, "人物").assertIsDisplayed()
            ComposeE2eUtils.waitUntilText(composeRule, "按人脸分组").assertIsDisplayed()
            ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "search")
            ComposeE2eUtils.waitUntilText(composeRule, "关键词/语义").assertIsDisplayed()
        } else {
            ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "search")
            ComposeE2eUtils.waitUntilText(composeRule, "关键词").assertIsDisplayed()
            composeRule.onNodeWithText("人物").assertDoesNotExist()
            composeRule.onNodeWithText("关键词/语义").assertDoesNotExist()
        }

        // 2. Search ("搜索") tab
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "输入关键词或点选下方标签查找媒体").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "按标签快速筛选").assertIsDisplayed()
        if (h.isFullEdition) {
            ComposeE2eUtils.waitUntilText(composeRule, "语义搜索").assertIsDisplayed()
        } else {
            composeRule.onNodeWithText("语义搜索").assertDoesNotExist()
        }

        // 3. Albums ("相册") tab: 3-segment switcher (文件夹 | 分类 | 标签) + unified 显示方式 button
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.waitUntilText(composeRule, "文件夹").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "分类").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "标签").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "显示方式").assertIsDisplayed()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "local folder card visible") {
            val hasCamera = composeRule.onAllNodes(hasText("Camera"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            val hasDcim = composeRule.onAllNodes(hasText("DCIM"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            val hasTrips = composeRule.onAllNodes(hasText("Trips"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            hasCamera || hasDcim || hasTrips
        }

        // 4. Settings ("设置") tab
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "更多功能").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "回收站").assertIsDisplayed()
        if (h.isFullEdition) {
            ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
            ComposeE2eUtils.waitUntilText(composeRule, "AI 识别与结果偏好").assertIsDisplayed()
        } else {
            ComposeE2eUtils.waitUntilText(composeRule, "换脸").assertIsDisplayed()
            composeRule.onNodeWithText("AI 插件管理").assertDoesNotExist()
            composeRule.onNodeWithText("AI 识别与结果偏好").assertDoesNotExist()
        }

        // 5. Return to Home ("照片") tab
        ComposeE2eUtils.selectMainTab(composeRule, "照片")
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "morning.png").assertIsDisplayed()
    }

    @Test
    fun createCustomTagViaTagManagerDialog_displaysInHomeBar_andPersistsInRoomSqlite() {
        val h = createHarness()
        runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/photo_a.png")
            h.seeder.seedPhoto("DCIM/Camera/photo_b.png")
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "photo_a.png").assertIsDisplayed()

        // Scroll Home tag bar to "manage-tags" ("标签页") -> jumps to AlbumsTab TagsHub -> create tag
        ComposeE2eUtils.scrollHomeTagBarToKey(composeRule, "manage-tags")
        ComposeE2eUtils.waitUntilText(composeRule, "标签页").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义标签").assertIsDisplayed()
        composeRule.onNodeWithText("新建第一个标签").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "新建标签").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction() and hasAnyAncestor(isDialog()))
            .performTextInput("风景")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("创建") and hasAnyAncestor(isDialog())).performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, isDialog())

        // Wait for tag card to appear in TagsHub, then return to Home ("照片") tab
        ComposeE2eUtils.waitUntilText(composeRule, "风景").assertIsDisplayed()
        ComposeE2eUtils.selectMainTab(composeRule, "照片")

        // Verify chip appears in Home tag bar
        ComposeE2eUtils.scrollHomeTagBarToKey(composeRule, "tag-all")
        ComposeE2eUtils.waitUntilText(composeRule, "风景").assertIsDisplayed()

        // Verify persistence in real Room v36 SQLite
        val persistedTag = runBlocking { h.database.userTagDao().getByNormalizedName("风景") }
        assertNotNull("Custom tag '风景' must be persisted in Room user_tags", persistedTag)
        assertEquals("风景", persistedTag!!.name)
    }

    @Test
    fun createCustomAlbumViaAlbumsTab_displaysCard_andPersistsInRoomSqlite() {
        val h = createHarness()
        runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/photo_a.png")
            h.seeder.seedPhoto("DCIM/Camera/photo_b.png")
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "photo_a.png").assertIsDisplayed()

        // Navigate to Albums tab and switch to Custom Albums ("分类")
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.waitUntilText(composeRule, "分类").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义多级分类").assertIsDisplayed()
        composeRule.onNodeWithText("新建第一个分类").performClick()

        // Enter album name and create
        ComposeE2eUtils.waitUntilText(composeRule, "新建自定义分类").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("旅行精选")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithText("创建").performClick()

        // Assert card renders reactively
        ComposeE2eUtils.waitUntilText(composeRule, "旅行精选").assertIsDisplayed()

        // Assert persistence in real Room v36 SQLite
        val albums = runBlocking { h.database.customAlbumDao().getAllAlbums() }
        val created = albums.firstOrNull { it.name == "旅行精选" }
        assertNotNull("Custom album '旅行精选' must be persisted in Room custom_albums", created)
        assertNull("Root custom album must have null parentId", created!!.parentId)
    }

    @Test
    @Config(qualifiers = ComposeE2eUtils.TABLET_QUALIFIERS)
    fun tabletLayout_rendersNavigationRail() {
        val h = createHarness()
        runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/tablet_photo.png")
            h.seeder.commitAndPublish()
        }

        h.mountTabletApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "tablet_photo.png").assertIsDisplayed()

        val photosTabMatcher = hasText("照片") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        val searchTabMatcher = hasText("搜索") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        val albumsTabMatcher = hasText("相册") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        val settingsTabMatcher = hasText("设置") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        val photosBounds = ComposeE2eUtils.waitUntilExists(composeRule, photosTabMatcher)
            .fetchSemanticsNode().boundsInRoot
        val searchBounds = ComposeE2eUtils.waitUntilExists(composeRule, searchTabMatcher)
            .fetchSemanticsNode().boundsInRoot
        ComposeE2eUtils.waitUntilExists(composeRule, albumsTabMatcher).assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, settingsTabMatcher).assertIsDisplayed()

        // In NavigationRail (tablet), tabs stack vertically along the left edge: search is below photos
        assertTrue(
            "Expected NavigationRail vertical tab stack (search.top=${searchBounds.top} > photos.top=${photosBounds.top})",
            searchBounds.top > photosBounds.top,
        )

        // Verify switching across tabs works cleanly on tablet layout
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "按标签快速筛选").assertIsDisplayed()
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.waitUntilText(composeRule, "文件夹").assertIsDisplayed()
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "更多功能").assertIsDisplayed()
        ComposeE2eUtils.selectMainTab(composeRule, "照片")
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "tablet_photo.png").assertIsDisplayed()
    }

    @Test
    fun tempMediaFactory_generatesAuthenticExifAndAigcFiles() {
        val h = createHarness()

        // 1. Authentic JPEG with EXIF + GPS + UserComment
        val jpegFile = h.mediaFactory.createJpeg(
            relativePath = "DCIM/Camera/tokyo_tower.jpg",
            width = 32,
            height = 24,
            exif = TempMediaFileFactory.ExifSpec(
                make = "Sony",
                model = "ILCE-7M4",
                fNumber = "28/10",
                focalLength = "50/1",
                iso = "400",
                exposureTime = "1/250",
                dateTimeOriginal = "2025:05:01 18:20:00",
                gpsLatitude = "35/1,39/1,3100/100",
                gpsLatitudeRef = "N",
                gpsLongitude = "139/1,44/1,4300/100",
                gpsLongitudeRef = "E",
            ),
        )
        val decodedJpeg = BitmapFactory.decodeFile(jpegFile.absolutePath)
        assertNotNull("Generated JPEG must be genuinely decodable by BitmapFactory", decodedJpeg)
        assertEquals(32, decodedJpeg.width)
        assertEquals(24, decodedJpeg.height)
        decodedJpeg.recycle()

        val exifInfo = ExifExtractor.extract(jpegFile.absolutePath)
        assertNotNull("ExifExtractor must parse generated JPEG EXIF", exifInfo)
        assertEquals("Sony", exifInfo!!.make)
        assertEquals("ILCE-7M4", exifInfo.model)
        assertEquals("400", exifInfo.iso)
        assertEquals("2025:05:01 18:20:00", exifInfo.dateTimeOriginal)
        assertNotNull("GPS latitude must be extracted", exifInfo.gpsLatitude)
        assertNotNull("GPS longitude must be extracted", exifInfo.gpsLongitude)

        // 2. Authentic ComfyUI PNG
        val comfyPng = h.mediaFactory.createPng(
            relativePath = "Pictures/AI/comfy_sunset.png",
            width = 24,
            height = 24,
            textChunks = TempMediaFileFactory.comfyUiChunks(
                prompt = "cinematic golden sunset over ocean, masterpiece",
                model = "flux1-dev.safetensors",
                lora = "detail_slider_v2.safetensors",
            ),
        )
        val decodedComfy = BitmapFactory.decodeFile(comfyPng.absolutePath)
        assertNotNull("Generated ComfyUI PNG must be decodable by BitmapFactory", decodedComfy)
        decodedComfy.recycle()

        val comfyMeta = AigcMetadataExtractor.extract(comfyPng.absolutePath)
        assertNotNull("AigcMetadataExtractor must parse ComfyUI PNG chunks", comfyMeta)
        assertTrue(comfyMeta!!.prompt.orEmpty().contains("cinematic golden sunset"))
        assertTrue(comfyMeta.model.orEmpty().contains("flux1-dev"))

        // 3. Authentic SD WebUI PNG
        val webUiPng = h.mediaFactory.createPng(
            relativePath = "Pictures/AI/webui_portrait.png",
            width = 20,
            height = 20,
            textChunks = TempMediaFileFactory.sdWebUiChunks(
                prompt = "1girl, kimono, kyoto autumn leaves",
                negativePrompt = "lowres, watermark",
                model = "ponyDiffusionV6XL",
            ),
        )
        val webUiMeta = AigcMetadataExtractor.extract(webUiPng.absolutePath)
        assertNotNull("AigcMetadataExtractor must parse SD WebUI PNG chunks", webUiMeta)
        assertTrue(webUiMeta!!.prompt.orEmpty().contains("kyoto autumn leaves"))
        assertEquals("ponyDiffusionV6XL", webUiMeta.model)

        // 4. Corrupted file must fail BitmapFactory decoding
        val corrupted = h.mediaFactory.createCorruptedFile("DCIM/Broken/corrupt_#1?.jpg")
        assertTrue(corrupted.isFile)
        val decodedCorrupt = BitmapFactory.decodeFile(corrupted.absolutePath)
        assertNull("Corrupted file must not decode as a valid Bitmap", decodedCorrupt)

        // 5. TestCoilImageLoader must faithfully mirror Coil 2.7.0 H9 URI semantics:
        //    raw String & Uri.parse("file://...") with `#`/`?` return ErrorResult,
        //    while File(...) & Uri.fromFile(File(...)) return SuccessResult!
        val specialPng = h.mediaFactory.createPng("DCIM/Special/photo_#1?q=2.png", width = 16, height = 16)
        h.coilImageLoader.clearRecords()
        runBlocking {
            val rawStringResult = h.coilImageLoader.imageLoader.execute(
                ImageRequest.Builder(h.context).data(specialPng.absolutePath).build(),
            )
            assertTrue(
                "Raw String path containing `#`/`?` must fail like Coil StringMapper",
                rawStringResult is ErrorResult,
            )

            val unsafeFileUriResult = h.coilImageLoader.imageLoader.execute(
                ImageRequest.Builder(h.context).data(Uri.parse("file://${specialPng.absolutePath}")).build(),
            )
            assertTrue(
                "Uri.parse(\"file://...\") containing `#`/`?` must fail",
                unsafeFileUriResult is ErrorResult,
            )

            val fileModelResult = h.coilImageLoader.imageLoader.execute(
                ImageRequest.Builder(h.context).data(specialPng).build(),
            )
            assertTrue(
                "File(...) model with `#`/`?` must succeed",
                fileModelResult is SuccessResult,
            )

            val safeUriResult = h.coilImageLoader.imageLoader.execute(
                ImageRequest.Builder(h.context).data(Uri.fromFile(specialPng)).build(),
            )
            assertTrue(
                "Uri.fromFile(File(...)) model with `#`/`?` must succeed",
                safeUriResult is SuccessResult,
            )
        }
        assertTrue(h.coilImageLoader.failedModels.contains(specialPng.absolutePath))
        assertTrue(h.coilImageLoader.succeededPaths.contains(specialPng.absolutePath))

        // 6. Companion harness ownership transfer: preserves shared tempRoot, closes old harness cleanly,
        //    leaves Coil operational on companion, and deletes tempRoot when companion closes.
        val sharedRoot = h.mediaFactory.tempRoot
        val companion = h.closeAndCreateFreshCompanionHarness()
        harness = companion
        // Re-closing old harness must be a safe no-op that does not delete sharedRoot or break companion
        h.close()
        assertTrue("Shared tempRoot must survive old harness close()", sharedRoot.isDirectory)
        assertTrue("Generated files must survive companion transition", specialPng.isFile)
        val companionLoadResult = runBlocking {
            companion.coilImageLoader.imageLoader.execute(
                ImageRequest.Builder(companion.context).data(specialPng).build(),
            )
        }
        assertTrue("Companion Coil ImageLoader must stay operational", companionLoadResult is SuccessResult)
        companion.close()
        harness = null
        assertFalse("Shared tempRoot must be deleted once companion harness closes", sharedRoot.exists())
    }
}
