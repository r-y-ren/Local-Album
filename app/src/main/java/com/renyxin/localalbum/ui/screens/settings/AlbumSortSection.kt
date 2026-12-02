package com.renyxin.localalbum.ui.screens.settings

/**
 * 设置页 Section 2.7：相册排序模式（自 LocalAlbumApp.kt SettingsTab 纯 cut-paste 提取，行为不变）。
 */
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AlbumSortSection(
    albumSortMode: Int,
    viewModel: SettingsViewModel,
    albumViewModel: AlbumViewModel,
) {
    SectionCard(
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
    ) {
        Text(
            text = "相册排序方式",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        val sortOptions = listOf("按名称" to 0, "按日期" to 1, "按大小" to 2, "按数量" to 3)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
        ) {
            sortOptions.forEach { (label, mode) ->
                FilterChip(
                    selected = albumSortMode == mode,
                    onClick = {
                        viewModel.setAlbumSortMode(mode) {
                            albumViewModel.rebuildAlbumTree()
                        }
                    },
                    label = { Text(label) },
                )
            }
        }
    }
}
