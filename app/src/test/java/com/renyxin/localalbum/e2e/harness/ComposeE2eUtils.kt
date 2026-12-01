package com.renyxin.localalbum.e2e.harness

import android.os.Handler
import android.os.Looper
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import org.robolectric.shadows.ShadowLooper

/**
 * Shared Compose UI Test + Robolectric settling, viewport, and interaction utilities for
 * simulated-user E2E suites.
 */
object ComposeE2eUtils {

    /**
     * Pinned to SDK 35 (`targetSdk = 35`) — NEVER use 36/37/`NEWEST_SDK`, which require Java 21
     * and fail on GitHub Actions CI (Temurin JDK 17).
     */
    const val E2E_ROBOLECTRIC_SDK = 35

    const val PHONE_WIDTH_DP = 412
    const val PHONE_HEIGHT_DP = 915
    const val PHONE_QUALIFIERS = "w412dp-h915dp-xhdpi"

    const val TABLET_WIDTH_DP = 840
    const val TABLET_HEIGHT_DP = 1024
    const val TABLET_QUALIFIERS = "w840dp-h1024dp-xhdpi"

    /**
     * Drains Robolectric main looper callbacks and advances the Compose frame clock without
     * hanging on indeterminate progress indicators.
     */
    fun pumpAndSettle(
        composeRule: ComposeTestRule,
        advanceMs: Long = 100L,
        cycles: Int = 2,
    ) {
        repeat(cycles.coerceAtLeast(1)) {
            ShadowLooper.idleMainLooper()
            if (advanceMs > 0L) {
                composeRule.mainClock.advanceTimeBy(advanceMs)
            } else {
                composeRule.mainClock.advanceTimeByFrame()
            }
            ShadowLooper.idleMainLooper()
        }
    }

    /**
     * Waits deterministically for an asynchronous Room / DataStore / Paging 3 / Compose condition,
     * yielding brief wall-clock slices so background `Dispatchers.IO` and Room query executors
     * complete and post invalidations back to the main looper.
     */
    fun waitUntilCondition(
        composeRule: ComposeTestRule,
        timeoutMs: Long = 10_000L,
        pollStepMs: Long = 16L,
        advanceClock: Boolean = true,
        description: String = "condition",
        condition: () -> Boolean,
    ) {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        var lastError: Throwable? = null
        while (true) {
            ShadowLooper.idleMainLooper()
            if (advanceClock && pollStepMs > 0L) {
                composeRule.mainClock.advanceTimeBy(pollStepMs)
                ShadowLooper.idleMainLooper()
            }
            val matched = try {
                condition()
            } catch (t: Throwable) {
                lastError = t
                false
            }
            if (matched) return
            if (System.nanoTime() >= deadlineNanos) {
                val suffix = lastError?.let { " (last error: ${it.javaClass.simpleName}: ${it.message})" }.orEmpty()
                throw AssertionError("Timed out after ${timeoutMs}ms waiting for $description$suffix", lastError)
            }
            Thread.sleep(15L)
        }
    }

    fun waitUntilExists(
        composeRule: ComposeTestRule,
        matcher: SemanticsMatcher,
        timeoutMs: Long = 10_000L,
        useUnmergedTree: Boolean = false,
    ): SemanticsNodeInteraction {
        waitUntilCondition(
            composeRule = composeRule,
            timeoutMs = timeoutMs,
            description = "node matching [${matcher.description}] to exist",
        ) {
            composeRule.onAllNodes(matcher, useUnmergedTree = useUnmergedTree)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty()
        }
        return composeRule.onAllNodes(matcher, useUnmergedTree = useUnmergedTree)[0]
    }

    fun waitUntilDoesNotExist(
        composeRule: ComposeTestRule,
        matcher: SemanticsMatcher,
        timeoutMs: Long = 10_000L,
        useUnmergedTree: Boolean = false,
    ) {
        waitUntilCondition(
            composeRule = composeRule,
            timeoutMs = timeoutMs,
            description = "node matching [${matcher.description}] to disappear",
        ) {
            composeRule.onAllNodes(matcher, useUnmergedTree = useUnmergedTree)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty()
        }
    }

    fun waitUntilText(
        composeRule: ComposeTestRule,
        text: String,
        substring: Boolean = false,
        timeoutMs: Long = 10_000L,
        useUnmergedTree: Boolean = false,
    ): SemanticsNodeInteraction = waitUntilExists(
        composeRule = composeRule,
        matcher = hasText(text, substring = substring),
        timeoutMs = timeoutMs,
        useUnmergedTree = useUnmergedTree,
    )

    fun waitUntilContentDescription(
        composeRule: ComposeTestRule,
        description: String,
        substring: Boolean = false,
        timeoutMs: Long = 10_000L,
        useUnmergedTree: Boolean = false,
    ): SemanticsNodeInteraction = waitUntilExists(
        composeRule = composeRule,
        matcher = hasContentDescription(description, substring = substring),
        timeoutMs = timeoutMs,
        useUnmergedTree = useUnmergedTree,
    )

    /**
     * Selects one of the 4 main navigation destinations (`"照片"`, `"搜索"`, `"相册"`, `"设置"`) via
     * `Role.Tab`, avoiding text collisions with cards such as QuickAccess `"搜索"`.
     */
    fun selectMainTab(
        composeRule: ComposeTestRule,
        title: String,
        timeoutMs: Long = 10_000L,
    ) {
        val matcher = hasText(title) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        waitUntilExists(composeRule, matcher, timeoutMs = timeoutMs).performClick()
        pumpAndSettle(composeRule)
    }

    fun scrollLazyRowToKey(
        composeRule: ComposeTestRule,
        rowMatcher: SemanticsMatcher,
        key: Any,
        timeoutMs: Long = 10_000L,
    ) {
        waitUntilExists(composeRule, rowMatcher, timeoutMs = timeoutMs)
            .performScrollToKey(key)
        pumpAndSettle(composeRule)
    }

    fun hasHorizontalScrollAxis(): SemanticsMatcher =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)

    fun hasVerticalScrollAxis(): SemanticsMatcher =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)

    /**
     * Scrolls a vertical `LazyColumn` / `LazyVerticalGrid` to bring a possibly-uncomposed item
     * matching [targetMatcher] into view.
     */
    fun scrollVerticalListToNode(
        composeRule: ComposeTestRule,
        targetMatcher: SemanticsMatcher,
        listMatcher: SemanticsMatcher = hasVerticalScrollAxis(),
        timeoutMs: Long = 10_000L,
    ) {
        waitUntilExists(composeRule, listMatcher, timeoutMs = timeoutMs)
            .performScrollToNode(targetMatcher)
        pumpAndSettle(composeRule)
    }

    fun scrollVerticalListToText(
        composeRule: ComposeTestRule,
        text: String,
        substring: Boolean = false,
        listMatcher: SemanticsMatcher = hasVerticalScrollAxis(),
        timeoutMs: Long = 10_000L,
    ): SemanticsNodeInteraction {
        scrollVerticalListToNode(
            composeRule = composeRule,
            targetMatcher = hasText(text, substring = substring),
            listMatcher = listMatcher,
            timeoutMs = timeoutMs,
        )
        return waitUntilText(composeRule, text, substring = substring, timeoutMs = timeoutMs)
    }

    /**
     * Scrolls a vertical scrollable container inside an open Compose `Dialog` / `AlertDialog`
     * (using `hasAnyAncestor(isDialog())`) so background screen lists are never matched instead.
     */
    fun scrollDialogListToNode(
        composeRule: ComposeTestRule,
        targetMatcher: SemanticsMatcher,
        listMatcher: SemanticsMatcher = hasVerticalScrollAxis() and hasAnyAncestor(isDialog()),
        timeoutMs: Long = 10_000L,
    ) {
        waitUntilExists(composeRule, listMatcher, timeoutMs = timeoutMs)
            .performScrollToNode(targetMatcher)
        pumpAndSettle(composeRule)
    }

    fun scrollDialogListToText(
        composeRule: ComposeTestRule,
        text: String,
        substring: Boolean = false,
        listMatcher: SemanticsMatcher = hasVerticalScrollAxis() and hasAnyAncestor(isDialog()),
        timeoutMs: Long = 10_000L,
    ): SemanticsNodeInteraction {
        scrollDialogListToNode(
            composeRule = composeRule,
            targetMatcher = hasText(text, substring = substring),
            listMatcher = listMatcher,
            timeoutMs = timeoutMs,
        )
        return waitUntilExists(
            composeRule,
            hasText(text, substring = substring) and hasAnyAncestor(isDialog()),
            timeoutMs = timeoutMs,
        )
    }

    /**
     * Scrolls the Home QuickAccess `LazyRow` (`"favorites"`, `"recommendations"`, `"duplicate"`,
     * `"edition-primary"`, `"search"`). Matches regardless of current horizontal scroll position.
     */
    fun scrollQuickAccessToKey(
        composeRule: ComposeTestRule,
        key: Any,
        timeoutMs: Long = 10_000L,
    ) {
        val quickAccessAnchor = hasAnyDescendant(hasText("收藏")) or
            hasAnyDescendant(hasText("精选")) or
            hasAnyDescendant(hasText("重复照片")) or
            hasAnyDescendant(hasText("人物")) or
            hasAnyDescendant(hasText("按人脸分组")) or
            hasAnyDescendant(hasText("关键词/语义")) or
            hasAnyDescendant(hasText("关键词"))
        val rowMatcher = hasHorizontalScrollAxis() and quickAccessAnchor
        scrollLazyRowToKey(composeRule, rowMatcher, key, timeoutMs)
    }

    /**
     * Scrolls the Home `UnifiedHomeTagAndDensityBar` `LazyRow` (`"tag-all"`, `"utag-<id>"`,
     * `"stag-<key>"`, `"hide-clutter"`, `"grid-density"`, `"manage-tags"`). Matches regardless of
     * current horizontal scroll position.
     */
    fun scrollHomeTagBarToKey(
        composeRule: ComposeTestRule,
        key: Any,
        timeoutMs: Long = 10_000L,
    ) {
        val tagBarAnchor = hasAnyDescendant(hasText("全部")) or
            hasAnyDescendant(hasText("隐藏截图")) or
            hasAnyDescendant(hasText("密度")) or
            hasAnyDescendant(hasText("标签")) or
            hasAnyDescendant(hasContentDescription("管理自定义标签")) or
            hasAnyDescendant(hasContentDescription("切换网格列数"))
        val rowMatcher = hasHorizontalScrollAxis() and tagBarAnchor
        scrollLazyRowToKey(composeRule, rowMatcher, key, timeoutMs)
    }

    /**
     * Dispatches a real system Back press through the hosted `ComponentActivity`'s
     * `OnBackPressedDispatcher` (invoking Compose `BackHandler` callbacks authentically).
     */
    fun pressBack(composeRule: ComposeTestRule) {
        val androidRule = composeRule as? AndroidComposeTestRule<*, *>
            ?: error("pressBack requires an AndroidComposeTestRule (returned by createComposeRule() / createAndroidComposeRule())")
        Handler(Looper.getMainLooper()).post {
            androidRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        pumpAndSettle(composeRule)
    }
}
