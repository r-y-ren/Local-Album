package com.renyxin.localalbum.ui.screens

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class QuickAccessOrderTest {

    @get:Rule
    val composeRule = createComposeRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `normalizeQuickAccessOrder deduplicates ignores unknown keys and fills missing defaults`() {
        assertEquals(
            SettingsStore.DEFAULT_QUICK_ACCESS_ORDER,
            SettingsStore.normalizeQuickAccessOrder(emptyList()),
        )
        assertEquals(
            listOf(
                SettingsStore.QUICK_ACCESS_SEARCH,
                SettingsStore.QUICK_ACCESS_FAVORITES,
                SettingsStore.QUICK_ACCESS_RECOMMENDATIONS,
                SettingsStore.QUICK_ACCESS_DUPLICATE,
                SettingsStore.QUICK_ACCESS_EDITION_PRIMARY,
            ),
            SettingsStore.normalizeQuickAccessOrder(
                listOf(
                    SettingsStore.QUICK_ACCESS_SEARCH,
                    "unknown_card",
                    SettingsStore.QUICK_ACCESS_SEARCH,
                    SettingsStore.QUICK_ACCESS_FAVORITES,
                    "",
                ),
            ),
        )
    }

    @Test
    fun `reorderQuickAccessOrder moves forward backward and preserves invalid indices`() {
        val base = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "c", "a", "d"), SettingsStore.reorderQuickAccessOrder(base, 0, 2))
        assertEquals(listOf("a", "d", "b", "c"), SettingsStore.reorderQuickAccessOrder(base, 3, 1))
        assertEquals(base, SettingsStore.reorderQuickAccessOrder(base, 1, 1))
        assertEquals(base, SettingsStore.reorderQuickAccessOrder(base, -1, 2))
        assertEquals(base, SettingsStore.reorderQuickAccessOrder(base, 1, 10))
    }

    @Test
    fun `quickAccessOrder persists across fresh SettingsStore instances`() = runBlocking {
        val storeFile = File(tempFolder.newFolder("ds_quick_access"), "local_album_settings.preferences_pb")
        val customOrder = listOf(
            SettingsStore.QUICK_ACCESS_SEARCH,
            SettingsStore.QUICK_ACCESS_EDITION_PRIMARY,
            SettingsStore.QUICK_ACCESS_DUPLICATE,
            SettingsStore.QUICK_ACCESS_FAVORITES,
            SettingsStore.QUICK_ACCESS_RECOMMENDATIONS,
        )

        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store1 = SettingsStore(PreferenceDataStoreFactory.create(scope = scope1, produceFile = { storeFile }))
        assertEquals(SettingsStore.DEFAULT_QUICK_ACCESS_ORDER, store1.quickAccessOrder.first())
        store1.setQuickAccessOrder(customOrder)
        assertEquals(customOrder, store1.quickAccessOrder.first())
        scope1.coroutineContext.job.cancelAndJoin()

        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store2 = SettingsStore(PreferenceDataStoreFactory.create(scope = scope2, produceFile = { storeFile }))
        assertEquals(customOrder, store2.quickAccessOrder.first())
        scope2.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun `QuickAccessRow renders cards in provided order and normal tap navigates`() {
        var favoriteClicks = 0
        val customOrder = listOf(
            SettingsStore.QUICK_ACCESS_DUPLICATE,
            SettingsStore.QUICK_ACCESS_RECOMMENDATIONS,
            SettingsStore.QUICK_ACCESS_FAVORITES,
            SettingsStore.QUICK_ACCESS_EDITION_PRIMARY,
            SettingsStore.QUICK_ACCESS_SEARCH,
        )

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    QuickAccessRow(
                        favoritesCount = 12,
                        order = customOrder,
                        onOrderChange = {},
                        onNavigateToSearch = {},
                        onNavigateToFavorites = { favoriteClicks++ },
                        onNavigateToDuplicate = {},
                        onNavigateToEditionDestination = {},
                        onNavigateToRecommendations = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val dupLeft = composeRule
            .onNodeWithTag("quick_access_card_${SettingsStore.QUICK_ACCESS_DUPLICATE}")
            .getUnclippedBoundsInRoot()
            .left
        val recLeft = composeRule
            .onNodeWithTag("quick_access_card_${SettingsStore.QUICK_ACCESS_RECOMMENDATIONS}")
            .getUnclippedBoundsInRoot()
            .left
        val favLeft = composeRule
            .onNodeWithTag("quick_access_card_${SettingsStore.QUICK_ACCESS_FAVORITES}")
            .getUnclippedBoundsInRoot()
            .left

        assertTrue("Expected duplicate ($dupLeft) left of recommendations ($recLeft)", dupLeft < recLeft)
        assertTrue("Expected recommendations ($recLeft) left of favorites ($favLeft)", recLeft < favLeft)

        composeRule
            .onNodeWithText("收藏")
            .performClick()
        composeRule.waitForIdle()
        assertEquals(1, favoriteClicks)
    }

    @Test
    fun `long press and drag reorders QuickAccessRow cards without triggering click`() {
        var currentOrder by mutableStateOf(SettingsStore.DEFAULT_QUICK_ACCESS_ORDER)
        var updatedOrder: List<String>? = null
        var favoriteClicks = 0

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    QuickAccessRow(
                        favoritesCount = 5,
                        order = currentOrder,
                        onOrderChange = {
                            currentOrder = it
                            updatedOrder = it
                        },
                        onNavigateToSearch = {},
                        onNavigateToFavorites = { favoriteClicks++ },
                        onNavigateToDuplicate = {},
                        onNavigateToEditionDestination = {},
                        onNavigateToRecommendations = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val favBounds = composeRule
            .onNodeWithTag("quick_access_card_${SettingsStore.QUICK_ACCESS_FAVORITES}")
            .getUnclippedBoundsInRoot()
        val recBounds = composeRule
            .onNodeWithTag("quick_access_card_${SettingsStore.QUICK_ACCESS_RECOMMENDATIONS}")
            .getUnclippedBoundsInRoot()
        val favCenterX = (favBounds.left + favBounds.right) / 2f
        val favCenterY = (favBounds.top + favBounds.bottom) / 2f
        val dragDeltaX = with(composeRule.density) { (recBounds.right - favCenterX).toPx() }

        val rowNode = composeRule.onNodeWithTag("quick_access_row")
        val rowBounds = rowNode.getUnclippedBoundsInRoot()
        val startOffset = with(composeRule.density) {
            Offset(
                x = (favCenterX - rowBounds.left).toPx(),
                y = (favCenterY - rowBounds.top).toPx(),
            )
        }

        rowNode.performTouchInput {
            down(startOffset)
        }
        composeRule.mainClock.advanceTimeBy(650L)
        composeRule.waitForIdle()
        rowNode.performTouchInput {
            val steps = 8
            val stepX = dragDeltaX / steps
            repeat(steps) {
                moveBy(Offset(stepX, 0f))
                advanceEventTime(16L)
            }
            up()
        }
        composeRule.waitForIdle()

        assertEquals(0, favoriteClicks)
        val emitted = updatedOrder
        val expectedOrder = buildList {
            add(SettingsStore.QUICK_ACCESS_RECOMMENDATIONS)
            add(SettingsStore.QUICK_ACCESS_FAVORITES)
            add(SettingsStore.QUICK_ACCESS_DUPLICATE)
            if (com.renyxin.localalbum.edition.EditionUiContribution.hasPrimaryQuickAccessEntry) {
                add(SettingsStore.QUICK_ACCESS_EDITION_PRIMARY)
            }
            add(SettingsStore.QUICK_ACCESS_SEARCH)
        }
        assertEquals(expectedOrder, emitted)

        val newFavLeft = composeRule
            .onNodeWithTag("quick_access_card_${SettingsStore.QUICK_ACCESS_FAVORITES}")
            .getUnclippedBoundsInRoot()
            .left
        val newRecLeft = composeRule
            .onNodeWithTag("quick_access_card_${SettingsStore.QUICK_ACCESS_RECOMMENDATIONS}")
            .getUnclippedBoundsInRoot()
            .left
        assertTrue("Expected recommendations ($newRecLeft) left of favorites ($newFavLeft)", newRecLeft < newFavLeft)
    }
}
