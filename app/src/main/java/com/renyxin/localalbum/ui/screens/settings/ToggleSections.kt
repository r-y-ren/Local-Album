package com.renyxin.localalbum.ui.screens.settings

/**
 * 设置页 Section 2.5 / 2.6：显示开关（自 LocalAlbumApp.kt SettingsTab 纯 cut-paste 提取，行为不变）。
 *
 * 内容：.nomedia 目录显示开关与扫描识别进度 UI 开关。
 */
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.vm.SettingsViewModel

@Composable
internal fun NomediaToggleSection(
    showNomediaDirectories: Boolean,
    viewModel: SettingsViewModel,
) {
    SectionCard(
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "显示 .nomedia 目录",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "开启后将扫描含 .nomedia 标记的目录（默认关闭）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = showNomediaDirectories,
                onCheckedChange = { viewModel.setShowNomediaDirectories(it) },
            )
        }
    }
}

@Composable
internal fun ProgressUiToggleSection(
    showAnalysisProgressUi: Boolean,
    viewModel: SettingsViewModel,
    showPeopleAlbums: Boolean = true,
) {
    SectionCard(
        modifier = Modifier.testTag("section_progress_ui_card"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (showPeopleAlbums) "显示扫描识别进度" else "显示扫描进度",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (showPeopleAlbums) {
                        "控制全局进度浮层及人物页逐文件进度。关闭后扫描与 AI 识别仍会在后台继续。"
                    } else {
                        "控制全局扫描与缩略图处理进度浮层。关闭后扫描任务仍会在后台继续。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = showAnalysisProgressUi,
                onCheckedChange = viewModel::setShowAnalysisProgressUi,
            )
        }
    }
}
