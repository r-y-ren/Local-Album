package com.renyxin.localalbum.ui.components

import android.app.Application
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.LayoutDirection
import com.renyxin.localalbum.ui.mainScaffoldContentWindowInsets
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import org.junit.Assert.assertEquals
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
            MaterialTheme {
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
            MaterialTheme {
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
    fun tagCreateEditDialog_showsDuplicateConflictErrorAndStaysOpen() {
        var dismissed = false
        composeRule.setContent {
            MaterialTheme {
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
}
