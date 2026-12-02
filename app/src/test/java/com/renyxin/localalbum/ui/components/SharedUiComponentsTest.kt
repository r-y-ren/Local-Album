package com.renyxin.localalbum.ui.components

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.renyxin.localalbum.core.pipeline.ProgressManager
import com.renyxin.localalbum.data.db.entity.LibraryPipelineStage
import com.renyxin.localalbum.data.db.entity.LibraryPipelineState
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.LoadingStateView
import com.renyxin.localalbum.ui.LocalAlbumSubScreenTopBar
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.mainScaffoldContentWindowInsets
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class SharedUiComponentsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun mediaSelectionBottomBar_overflowsBeyondFiveActionsIntoMoreMenu() {
        val clicked = mutableListOf<String>()
        val actions = listOf(
            SelectionAction("移出", Icons.AutoMirrored.Filled.Label, onClick = { clicked += "移出" }),
            SelectionAction("打标", Icons.AutoMirrored.Filled.Label, onClick = { clicked += "打标" }),
            SelectionAction("分类", Icons.Default.CollectionsBookmark, onClick = { clicked += "分类" }),
            SelectionAction("删除", Icons.Default.Delete, contentDescription = "批量移入回收站", isDestructive = true, onClick = { clicked += "删除" }),
            SelectionAction("收藏", Icons.Default.Favorite, onClick = { clicked += "收藏" }),
            SelectionAction("分享", Icons.Default.Share, onClick = { clicked += "分享" }),
        )

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                MediaSelectionBottomBar(actions = actions)
            }
        }

        composeRule.onNodeWithText("移出").assertIsDisplayed()
        composeRule.onNodeWithText("打标").assertIsDisplayed()
        composeRule.onNodeWithText("分类").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("批量移入回收站").assertIsDisplayed()
        composeRule.onNodeWithText("更多").assertIsDisplayed()

        composeRule.onNodeWithText("更多").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "收藏").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "分享").performClick()
        assertEquals(listOf("分享"), clicked)
    }

    @Test
    fun displayOptionsButton_opensMenuAndInvokesOption() {
        var picked = ""
        val sections = listOf(
            DisplayMenuSection(
                title = "浏览方式",
                options = listOf(
                    DisplayMenuOption("网格视图", selected = true, onClick = { picked = "grid" }),
                    DisplayMenuOption("树形目录", selected = false, onClick = { picked = "tree" }),
                ),
            ),
            DisplayMenuSection(
                title = "网格列数",
                options = listOf(
                    DisplayMenuOption("2列", selected = true, onClick = { picked = "2" }),
                    DisplayMenuOption("3列", selected = false, onClick = { picked = "3" }),
                ),
            ),
        )

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                DisplayOptionsButton(
                    icon = Icons.Default.GridView,
                    sections = sections,
                    hasActiveIndicator = true,
                )
            }
        }

        composeRule.onNodeWithContentDescription("显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "浏览方式").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "网格列数").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "树形目录").performClick()
        assertEquals("tree", picked)
    }

    @Test
    fun displayOptionsButton_disabledOption_rendersAndDoesNotInvokeClick() {
        var clickedDisabled = false
        val sections = listOf(
            DisplayMenuSection(
                title = "排序方式",
                options = listOf(
                    DisplayMenuOption("按时间倒序", selected = true, onClick = {}),
                    DisplayMenuOption("仅树形可用", selected = false, enabled = false, onClick = { clickedDisabled = true }),
                ),
            ),
        )

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                DisplayOptionsButton(
                    icon = Icons.Default.GridView,
                    sections = sections,
                )
            }
        }

        composeRule.onNodeWithContentDescription("显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "仅树形可用").assertIsDisplayed()
        composeRule.onNodeWithText("仅树形可用").performClick()
        assertFalse(clickedDisabled)
    }

    @Test
    fun tagCreateEditDialog_showsDuplicateConflictErrorAndStaysOpen() {
        var dismissed = false
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                TagCreateEditDialog(
                    title = "编辑标签",
                    confirmText = "保存",
                    initialName = "",
                    onSubmit = { _, _, _ -> false },
                    onDismiss = { dismissed = true },
                )
            }
        }

        composeRule.onNode(hasSetTextAction()).performTextInput("旅行")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithText("保存").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "已存在同名标签").assertIsDisplayed()
        composeRule.onNodeWithText("编辑标签").assertIsDisplayed()
        assertTrue(!dismissed)
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-xhdpi")
    fun tagCreateEditDialog_eightColorSwatches_renderOnNarrow360dpScreen() {
        assertEquals(8, PRESET_TAG_COLORS.size)
        var submittedColor: String? = null
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                TagCreateEditDialog(
                    title = "新建标签",
                    confirmText = "创建",
                    initialName = "风景",
                    onSubmit = { _, colorHex, _ ->
                        submittedColor = colorHex
                        true
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("新建标签").assertIsDisplayed()
        composeRule.onNodeWithText("置顶到首页快捷条").assertIsDisplayed()

        val swatchBounds = PRESET_TAG_COLORS.map { hex ->
            val node = composeRule.onNodeWithContentDescription("标签颜色 $hex")
                .assertIsDisplayed()
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue(
                "Swatch $hex width (${bounds.width}) must be >= 48.dp on 360dp screen",
                bounds.width >= 47.5.dp,
            )
            assertTrue(
                "Swatch $hex height (${bounds.height}) must be >= 48.dp on 360dp screen",
                bounds.height >= 47.5.dp,
            )
            bounds
        }

        // Verify 4x2 grid: swatches 0..3 in row 0, swatches 4..7 in row 1 strictly below row 0
        val row0Top = swatchBounds[0].top
        val row0Bottom = swatchBounds[0].bottom
        val row1Top = swatchBounds[4].top
        assertTrue("Row 1 ($row1Top) must sit below Row 0 ($row0Bottom)", row1Top >= row0Bottom - 1.dp)
        (0..3).forEach { i ->
            assertTrue(
                "Row 0 swatch $i top (${swatchBounds[i].top}) must align with row 0 ($row0Top)",
                kotlin.math.abs(swatchBounds[i].top.value - row0Top.value) < 1f,
            )
        }
        (4..7).forEach { i ->
            assertTrue(
                "Row 1 swatch $i top (${swatchBounds[i].top}) must align with row 1 ($row1Top)",
                kotlin.math.abs(swatchBounds[i].top.value - row1Top.value) < 1f,
            )
        }

        val targetColor = PRESET_TAG_COLORS[5]
        composeRule.onNodeWithContentDescription("标签颜色 $targetColor").performClick()
        composeRule.onNodeWithText("创建").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertEquals(targetColor, submittedColor)
    }

    @Test
    fun mainScaffoldContentWindowInsets_clearsBottomInsetDuringPhoneSelection() {
        val base = WindowInsets(left = 0, top = 40, right = 0, bottom = 80)
        var phoneSelectingBottom = -1
        var phoneSelectingTop = -1
        var phoneIdleBottom = -1
        var tabletSelectingBottom = -1

        composeRule.setContent {
            val density = LocalDensity.current
            val phoneSelecting = mainScaffoldContentWindowInsets(isTablet = false, hasActiveSelection = true, base = base)
            val phoneIdle = mainScaffoldContentWindowInsets(isTablet = false, hasActiveSelection = false, base = base)
            val tabletSelecting = mainScaffoldContentWindowInsets(isTablet = true, hasActiveSelection = true, base = base)
            phoneSelectingBottom = phoneSelecting.getBottom(density)
            phoneSelectingTop = phoneSelecting.getTop(density)
            phoneIdleBottom = phoneIdle.getBottom(density)
            tabletSelectingBottom = tabletSelecting.getBottom(density)
        }

        assertEquals(0, phoneSelectingBottom)
        assertEquals(40, phoneSelectingTop)
        assertEquals(80, phoneIdleBottom)
        assertEquals(80, tabletSelectingBottom)
    }

    @Test
    fun emptyStateView_rendersActionLabel_andLegacyButtonText() {
        var actionCount = 0
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                EmptyStateView(
                    icon = Icons.Outlined.PhotoLibrary,
                    title = "暂无结果",
                    description = "尝试更换筛选条件或关键词",
                    actionLabel = "重置筛选",
                    onAction = { actionCount++ },
                )
            }
        }

        composeRule.onNodeWithText("暂无结果").assertIsDisplayed()
        composeRule.onNodeWithText("尝试更换筛选条件或关键词").assertIsDisplayed()
        composeRule.onNodeWithText("重置筛选").assertIsDisplayed().performClick()
        assertEquals(1, actionCount)
    }

    @Test
    fun emptyStateView_withoutAction_rendersZeroButtons_andSupportsLegacyParameters() {
        var legacyClicked = false
        var showLegacy by mutableStateOf(false)
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                if (!showLegacy) {
                    EmptyStateView(
                        icon = Icons.Outlined.PhotoLibrary,
                        title = "空空如也",
                        description = "这里暂时没有内容",
                    )
                } else {
                    EmptyStateView(
                        icon = Icons.Outlined.PhotoLibrary,
                        title = "暂无媒体文件",
                        description = "请在设置中添加扫描目录并开始扫描。",
                        buttonText = "前往设置",
                        onButtonClick = { legacyClicked = true },
                    )
                }
            }
        }

        composeRule.onNodeWithText("空空如也").assertIsDisplayed()
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(0)

        composeRule.runOnUiThread { showLegacy = true }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithText("前往设置").assertIsDisplayed().performClick()
        assertTrue(legacyClicked)
    }

    @Test
    fun loadingStateView_rendersWithAndWithoutMessage() {
        var message by mutableStateOf<String?>("正在加载相册…")
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                LoadingStateView(message = message)
            }
        }

        composeRule.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        composeRule.onNodeWithText("正在加载相册…").assertIsDisplayed()

        composeRule.runOnUiThread { message = null }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        composeRule.onNodeWithText("正在加载相册…").assertDoesNotExist()
    }

    @Test
    fun localAlbumSubScreenTopBar_rendersTitleSubtitleBackAndActions() {
        var backClicked = false
        var actionClicked = false
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                LocalAlbumSubScreenTopBar(
                    title = "标签详情",
                    subtitle = "共 24 项",
                    onBack = { backClicked = true },
                    actions = {
                        IconButton(onClick = { actionClicked = true }) {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新")
                        }
                    },
                )
            }
        }

        composeRule.onNodeWithText("标签详情").assertIsDisplayed()
        composeRule.onNodeWithText("共 24 项").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        composeRule.onNodeWithContentDescription("刷新").performClick()
        assertTrue(backClicked)
        assertTrue(actionClicked)
    }

    @Test
    fun sectionCard_rendersContentInsideContainer() {
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                SectionCard {
                    Text("区块标题")
                    Text("区块正文")
                }
            }
        }

        composeRule.onNodeWithText("区块标题").assertIsDisplayed()
        composeRule.onNodeWithText("区块正文").assertIsDisplayed()
    }

    @Test
    fun mediaGridCell_videoAndBadgeText_doNotOverlapOnNarrowCell() {
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(modifier = Modifier.width(64.dp)) {
                    MediaGridCell(
                        path = "/tmp/sample.mp4",
                        contentDescription = "sample.mp4",
                        isVideo = true,
                        durationMs = 3_725_000L,
                        badgeText = "98%",
                        onClick = {},
                    )
                }
            }
        }

        val videoBounds = composeRule.onNodeWithTag(MediaGridCellTestTags.VIDEO_BADGE, useUnmergedTree = true)
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val textBadgeBounds = composeRule.onNodeWithTag(MediaGridCellTestTags.TEXT_BADGE, useUnmergedTree = true)
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()

        assertTrue(
            "Expected video badge right (${videoBounds.right}) <= text badge left (${textBadgeBounds.left})",
            videoBounds.right <= textBadgeBounds.left,
        )
    }

    @Test
    fun mediaGridCell_narrowCellsWithLongAndChineseBadges_preserveVideoBadgeMinWidthAndBounds() {
        var cellWidth by mutableStateOf(56.dp)
        var badgeText by mutableStateOf("相似 98%")

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(
                    modifier = Modifier
                        .width(cellWidth)
                        .testTag("narrow_media_cell"),
                ) {
                    MediaGridCell(
                        path = "/tmp/long_video.mp4",
                        contentDescription = "long_video.mp4",
                        isVideo = true,
                        durationMs = 45_296_000L,
                        badgeText = badgeText,
                        onClick = {},
                    )
                }
            }
        }

        val scenarios = listOf(
            56.dp to "相似 98%",
            56.dp to "超长徽章文本1234567890",
            64.dp to "相似 98%",
            64.dp to "超长徽章文本1234567890",
        )
        for ((targetWidth, targetBadge) in scenarios) {
            composeRule.runOnUiThread {
                cellWidth = targetWidth
                badgeText = targetBadge
            }
            ComposeE2eUtils.pumpAndSettle(composeRule)

            val cellBounds = composeRule.onNodeWithTag("narrow_media_cell")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
            val videoBounds = composeRule.onNodeWithTag(MediaGridCellTestTags.VIDEO_BADGE, useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
            val textBadgeBounds = composeRule.onNodeWithTag(MediaGridCellTestTags.TEXT_BADGE, useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()

            assertTrue(
                "[$targetWidth / $targetBadge] Expected VIDEO_BADGE width (${videoBounds.width}) >= 20.dp",
                videoBounds.width >= 20.dp,
            )
            assertTrue(
                "[$targetWidth / $targetBadge] Expected VIDEO_BADGE.right (${videoBounds.right}) <= TEXT_BADGE.left (${textBadgeBounds.left})",
                videoBounds.right <= textBadgeBounds.left,
            )
            assertTrue(
                "[$targetWidth / $targetBadge] Expected TEXT_BADGE.right (${textBadgeBounds.right}) <= cell.right (${cellBounds.right})",
                textBadgeBounds.right <= cellBounds.right,
            )
        }
    }

    @Test
    fun mediaGridCell_staleSelectedWhenNotInSelectionMode_showsFavoriteAndNoSelectionBadge() {
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(modifier = Modifier.width(120.dp)) {
                    MediaGridCell(
                        path = "/tmp/stale_selected.jpg",
                        contentDescription = "stale_selected.jpg",
                        isFavorite = true,
                        isSelected = true,
                        inSelectionMode = false,
                        onClick = {},
                    )
                }
            }
        }

        composeRule.onNodeWithTag(MediaGridCellTestTags.FAVORITE_BADGE, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("已收藏", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag(MediaGridCellTestTags.SELECTION_BADGE, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("已选择", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun mediaGridCell_subSecondVideo_showsVideoBadgeWithoutZeroDurationText() {
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(modifier = Modifier.width(120.dp)) {
                    MediaGridCell(
                        path = "/tmp/subsecond.mp4",
                        contentDescription = "subsecond.mp4",
                        isVideo = true,
                        durationMs = 500L,
                        onClick = {},
                    )
                }
            }
        }

        composeRule.onNodeWithTag(MediaGridCellTestTags.VIDEO_BADGE, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("视频", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("0:00", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun mediaGridCell_selectionMode_showsSelectionBadgeAndHidesFavoriteBadge() {
        var inSelection by mutableStateOf(true)
        var selected by mutableStateOf(true)
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(modifier = Modifier.width(120.dp)) {
                    MediaGridCell(
                        path = "/tmp/fav.jpg",
                        contentDescription = "fav.jpg",
                        isFavorite = true,
                        isSelected = selected,
                        inSelectionMode = inSelection,
                        onClick = {},
                    )
                }
            }
        }

        composeRule.onNodeWithTag(MediaGridCellTestTags.SELECTION_BADGE, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("已选择", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag(MediaGridCellTestTags.FAVORITE_BADGE, useUnmergedTree = true).assertDoesNotExist()

        composeRule.runOnUiThread { selected = false }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithContentDescription("未选择", useUnmergedTree = true).assertIsDisplayed()

        composeRule.runOnUiThread { inSelection = false }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithTag(MediaGridCellTestTags.SELECTION_BADGE, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag(MediaGridCellTestTags.FAVORITE_BADGE, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("已收藏", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun mediaGridCell_clickAndLongClick_preserveFileNameContentDescription() {
        var clicks = 0
        var longClicks = 0
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(modifier = Modifier.width(120.dp)) {
                    MediaGridCell(
                        path = "/tmp/photo_#1?v=50%.png",
                        contentDescription = "photo_#1?v=50%.png",
                        onClick = { clicks++ },
                        onLongClick = { longClicks++ },
                    )
                }
            }
        }

        val cell = composeRule.onNodeWithContentDescription("photo_#1?v=50%.png")
        cell.assertIsDisplayed()
        cell.performClick()
        cell.performTouchInput { longClick() }
        assertEquals(1, clicks)
        assertEquals(1, longClicks)
    }

    @Test
    fun mediaGridCell_formatMediaDuration_formatsSecondsMinutesHours() {
        assertEquals("0:00", formatMediaDuration(0L))
        assertEquals("0:00", formatMediaDuration(-100L))
        assertEquals("0:09", formatMediaDuration(9_000L))
        assertEquals("1:15", formatMediaDuration(75_000L))
        assertEquals("1:01:01", formatMediaDuration(3_661_000L))
    }

    @Test
    fun globalProgressIndicator_waitingAndAnalysisCards_renderWithTokenShape() {
        val progressManager = ProgressManager()
        var pipelineState by mutableStateOf(
            LibraryPipelineState(
                stage = LibraryPipelineStage.INITIAL_ANALYSIS,
                activeRunId = "run-1",
            ),
        )

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                GlobalProgressIndicator(
                    progressManager = progressManager,
                    pipelineState = pipelineState,
                    onCancel = {},
                )
            }
        }

        ComposeE2eUtils.waitUntilText(composeRule, "AI 识别进行中").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("进行中").assertIsDisplayed()

        composeRule.runOnUiThread {
            progressManager.beginPipeline(totalFiles = 10, stageIds = listOf("face_detect"))
            progressManager.onStageStart("face_detect", "人脸检测", 10)
            progressManager.onFileProgress(3, 10)
            pipelineState = LibraryPipelineState(stage = LibraryPipelineStage.READY)
        }
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()
    }
}
