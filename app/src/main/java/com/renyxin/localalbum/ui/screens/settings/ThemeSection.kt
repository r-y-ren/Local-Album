package com.renyxin.localalbum.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Brightness4
import androidx.compose.material.icons.filled.Brightness5
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.renyxin.localalbum.ui.theme.ThemeMode
import com.renyxin.localalbum.ui.theme.themeModeFromPersisted
import com.renyxin.localalbum.ui.theme.themeModePersistedValue
import com.renyxin.localalbum.ui.vm.SettingsViewModel

/**
 * 设置页外观主题卡片：支持在引导完成后随时切换跟随系统 / 浅色模式 / 深色模式。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ThemeSection(
    persistedThemeMode: Int,
    viewModel: SettingsViewModel,
) {
    val currentTheme = themeModeFromPersisted(persistedThemeMode)
    val options = listOf(
        Triple(ThemeMode.System, "跟随系统", Icons.Default.BrightnessAuto),
        Triple(ThemeMode.Light, "浅色模式", Icons.Default.Brightness5),
        Triple(ThemeMode.Dark, "深色模式", Icons.Default.Brightness4),
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "外观主题",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "切换应用界面明暗模式，立即生效并自动保存。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                options.forEach { (mode, label, icon) ->
                    FilterChip(
                        selected = currentTheme == mode,
                        onClick = { viewModel.setThemeMode(themeModePersistedValue(mode)) },
                        label = { Text(label) },
                        leadingIcon = {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                    )
                }
            }
        }
    }
}
