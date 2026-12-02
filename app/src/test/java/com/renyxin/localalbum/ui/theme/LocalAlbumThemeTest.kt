package com.renyxin.localalbum.ui.theme

import android.app.Application
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import org.junit.Assert.assertEquals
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
class LocalAlbumThemeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun themeModePersistedMapping_roundTripsAndFallsBackToSystem() {
        ThemeMode.entries.forEach { mode ->
            val persisted = themeModePersistedValue(mode)
            assertEquals(mode, themeModeFromPersisted(persisted))
        }
        assertEquals(ThemeMode.System, themeModeFromPersisted(-1))
        assertEquals(ThemeMode.System, themeModeFromPersisted(3))
        assertEquals(ThemeMode.System, themeModeFromPersisted(99))
    }

    @Test
    fun designTokens_exposeExpectedScaleValues() {
        assertEquals(4.dp, LocalAlbumRadius.Thumbnail)
        assertEquals(8.dp, LocalAlbumRadius.Compact)
        assertEquals(12.dp, LocalAlbumRadius.Button)
        assertEquals(16.dp, LocalAlbumRadius.Card)
        assertEquals(18.dp, LocalAlbumRadius.FloatingBar)
        assertEquals(20.dp, LocalAlbumRadius.Section)

        assertEquals(4.dp, LocalAlbumSpacing.XSmall)
        assertEquals(8.dp, LocalAlbumSpacing.Small)
        assertEquals(12.dp, LocalAlbumSpacing.Medium)
        assertEquals(16.dp, LocalAlbumSpacing.Standard)
        assertEquals(24.dp, LocalAlbumSpacing.Large)
        assertEquals(96.dp, LocalAlbumSpacing.FloatingProgressClearance)

        assertEquals(48.dp, LocalAlbumTouchTarget.MinSize)
    }

    @Test
    fun localAlbumTheme_lightWithoutDynamicColor_wiresSchemeTypographyAndShapes() {
        var primaryColor: Color? = null
        var surfaceLowColor: Color? = null
        var capturedTypography: Typography? = null
        var capturedShapes: Shapes? = null

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                primaryColor = MaterialTheme.colorScheme.primary
                surfaceLowColor = MaterialTheme.colorScheme.surfaceContainerLow
                capturedTypography = MaterialTheme.typography
                capturedShapes = MaterialTheme.shapes
            }
        }

        assertEquals(Color(0xFF1A73E8), primaryColor)
        assertEquals(Color(0xFFF8F9FA), surfaceLowColor)
        assertEquals(22.sp, capturedTypography?.titleLarge?.fontSize)
        assertEquals(14.sp, capturedTypography?.bodyMedium?.fontSize)
        assertEquals(11.sp, capturedTypography?.labelSmall?.fontSize)
        assertEquals(RoundedCornerShape(4.dp), capturedShapes?.extraSmall)
        assertEquals(RoundedCornerShape(8.dp), capturedShapes?.small)
        assertEquals(RoundedCornerShape(12.dp), capturedShapes?.medium)
        assertEquals(RoundedCornerShape(16.dp), capturedShapes?.large)
        assertEquals(RoundedCornerShape(20.dp), capturedShapes?.extraLarge)
    }

    @Test
    fun localAlbumTheme_darkWithoutDynamicColor_wiresDarkSchemeTypographyAndShapes() {
        var primaryColor: Color? = null
        var surfaceLowColor: Color? = null
        var capturedTypography: Typography? = null
        var capturedShapes: Shapes? = null

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                primaryColor = MaterialTheme.colorScheme.primary
                surfaceLowColor = MaterialTheme.colorScheme.surfaceContainerLow
                capturedTypography = MaterialTheme.typography
                capturedShapes = MaterialTheme.shapes
            }
        }

        assertEquals(Color(0xFF8AB4F8), primaryColor)
        assertEquals(Color(0xFF202124), surfaceLowColor)
        assertEquals(LocalAlbumTypography, capturedTypography)
        assertEquals(LocalAlbumShapes, capturedShapes)
    }
}
