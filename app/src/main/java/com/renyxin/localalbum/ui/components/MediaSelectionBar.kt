package com.renyxin.localalbum.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTouchTarget

/**
 * 多选模式下的单个批量操作描述。
 */
data class SelectionAction(
    val label: String,
    val icon: ImageVector,
    val contentDescription: String = label,
    val isDestructive: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/**
 * 全应用统一的多选模式顶栏：仅保留关闭、已选计数与可选「全选」，避免在窄屏上挤压标题。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaSelectionTopBar(
    selectedCount: Int,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    titleText: String = "已选 $selectedCount 项",
    isAllSelected: Boolean = false,
    onToggleSelectAll: (() -> Unit)? = null,
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
) {
    TopAppBar(
        modifier = modifier,
        windowInsets = windowInsets,
        title = {
            Text(
                text = titleText,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        navigationIcon = {
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "取消选择",
                )
            }
        },
        actions = {
            if (onToggleSelectAll != null) {
                IconButton(onClick = onToggleSelectAll) {
                    Icon(
                        imageVector = if (isAllSelected) Icons.Default.CheckCircle else Icons.Default.SelectAll,
                        contentDescription = if (isAllSelected) "取消全选" else "全选",
                    )
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            navigationIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            actionIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    )
}

/**
 * 全应用统一的多选模式底部操作栏：
 * - 最多平铺 5 个等宽主操作（图标 + 简短文案，热区 ≥ 48dp）；
 * - 超过 5 个时自动将第 5 位及后续操作收拢至「更多」菜单，保证 360dp 窄屏不拥挤。
 */
@Composable
fun MediaSelectionBottomBar(
    actions: List<SelectionAction>,
    modifier: Modifier = Modifier,
) {
    if (actions.isEmpty()) return
    val primaryActions = if (actions.size <= 5) actions else actions.take(4)
    val overflowActions = if (actions.size <= 5) emptyList() else actions.drop(4)
    var moreExpanded by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 4.dp,
        shadowElevation = 8.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(
                thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = LocalAlbumSpacing.XSmall, vertical = LocalAlbumSpacing.XSmall),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                primaryActions.forEach { action ->
                    SelectionBarButton(
                        action = action,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (overflowActions.isNotEmpty()) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        SelectionBarButton(
                            action = SelectionAction(
                                label = "更多",
                                icon = Icons.Default.MoreHoriz,
                                contentDescription = "更多操作",
                                onClick = { moreExpanded = true },
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        DropdownMenu(
                            expanded = moreExpanded,
                            onDismissRequest = { moreExpanded = false },
                        ) {
                            overflowActions.forEach { overflow ->
                                val tint = when {
                                    !overflow.enabled -> MaterialTheme.colorScheme.outline
                                    overflow.isDestructive -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                                DropdownMenuItem(
                                    enabled = overflow.enabled,
                                    leadingIcon = {
                                        Icon(
                                            imageVector = overflow.icon,
                                            contentDescription = null,
                                            tint = tint,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    },
                                    text = {
                                        Text(
                                            text = overflow.label,
                                            color = tint,
                                        )
                                    },
                                    onClick = {
                                        moreExpanded = false
                                        overflow.onClick()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectionBarButton(
    action: SelectionAction,
    modifier: Modifier = Modifier,
) {
    val contentColor = when {
        !action.enabled -> MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
        action.isDestructive -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    Column(
        modifier = modifier
            .heightIn(min = maxOf(LocalAlbumTouchTarget.MinSize, 52.dp))
            .clip(RoundedCornerShape(LocalAlbumRadius.Button))
            .semantics(mergeDescendants = true) {
                contentDescription = action.contentDescription
            }
            .clickable(
                enabled = action.enabled,
                role = Role.Button,
                onClick = action.onClick,
            )
            .padding(horizontal = LocalAlbumSpacing.XSmall, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = action.icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = action.label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
