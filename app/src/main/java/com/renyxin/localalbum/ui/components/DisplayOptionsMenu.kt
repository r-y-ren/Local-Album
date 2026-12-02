package com.renyxin.localalbum.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing

/**
 * 统一「显示方式」下拉菜单中的单个可选项。
 */
data class DisplayMenuOption(
    val label: String,
    val selected: Boolean,
    val icon: ImageVector? = null,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/**
 * 统一「显示方式」下拉菜单中的分组区块（如浏览方式、网格列数、媒体筛选、排序方式）。
 */
data class DisplayMenuSection(
    val title: String,
    val options: List<DisplayMenuOption>,
)

/**
 * 统一「显示方式」按钮：收拢视图模式（网格/树形/列表/日期分组）、列数、筛选与排序至单个下拉菜单。
 */
@Composable
fun DisplayOptionsButton(
    icon: ImageVector,
    sections: List<DisplayMenuSection>,
    modifier: Modifier = Modifier,
    contentDescription: String = "显示方式",
    hasActiveIndicator: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    val nonEmptySections = sections.filter { it.options.isNotEmpty() }

    Box(modifier = modifier) {
        IconButton(onClick = { expanded = true }) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = if (hasActiveIndicator) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (hasActiveIndicator) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            nonEmptySections.forEachIndexed { sectionIndex, section ->
                if (sectionIndex > 0) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = LocalAlbumSpacing.XSmall))
                }
                Text(
                    text = section.title,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = LocalAlbumSpacing.Standard, vertical = 6.dp),
                )
                section.options.forEach { option ->
                    DropdownMenuItem(
                        enabled = option.enabled,
                        leadingIcon = option.icon?.let { optIcon ->
                            {
                                Icon(
                                    imageVector = optIcon,
                                    contentDescription = null,
                                    tint = when {
                                        !option.enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                        option.selected -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                        text = {
                            Text(
                                text = option.label,
                                fontWeight = if (option.selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = when {
                                    !option.enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                    option.selected -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                            )
                        },
                        trailingIcon = if (option.selected) {
                            {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = if (option.enabled) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                    },
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else {
                            null
                        },
                        onClick = {
                            expanded = false
                            option.onClick()
                        },
                    )
                }
            }
        }
    }
}
