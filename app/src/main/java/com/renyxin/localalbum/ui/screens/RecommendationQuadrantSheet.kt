package com.renyxin.localalbum.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.renyxin.localalbum.core.recommendation.RecommendationQuadrantPolicy
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing

/**
 * 二维象限推荐偏好底部面板（类似网易云音乐随机偏好控件）：
 * - 横轴 X：`贴合品味 (-1)` ↔ `探索冷门 (+1)`
 * - 纵轴 Y：`多元混搭 (-1)` ↔ `风格聚焦 (+1)`（零时间依赖）
 * - 支持拖拽、点击跳转、双击归位中心、以及「自动过滤截图与文档」「归位中心」「清空浏览与偏好记录」。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecommendationQuadrantSheet(
    x: Float,
    y: Float,
    hideUtilityMedia: Boolean,
    onQuadrantCommit: (Float, Float) -> Unit,
    onHideUtilityChange: (Boolean) -> Unit,
    onClearHistoryConfirmed: () -> Unit,
    onDismiss: () -> Unit,
) {
    var draftX by remember(x) { mutableFloatStateOf(x.coerceIn(-1f, 1f)) }
    var draftY by remember(y) { mutableFloatStateOf(y.coerceIn(-1f, 1f)) }
    var showClearConfirm by remember { mutableStateOf(false) }

    val params = remember(draftX, draftY) {
        RecommendationQuadrantPolicy.resolve(draftX, draftY)
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空浏览与偏好记录？") },
            text = {
                Text("将清除本机记录的点击、停留时长、曝光历史与「少推此类」标记，并重新生成精选推荐。照片、收藏与自定义标签不受影响。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearHistoryConfirmed()
                    },
                ) {
                    Text("确认清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            },
        )
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = LocalAlbumSpacing.Standard)
                .padding(bottom = LocalAlbumSpacing.Large),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
        ) {
            Text(
                text = "推荐偏好象限",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )

            Text(
                text = RecommendationQuadrantPolicy.moodDetail(params),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = params.mood.descriptionZh,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 轴标签 + 240×240 象限画布
            Text(
                text = "风格聚焦",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            ) {
                Text(
                    text = "贴合\n品味",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                QuadrantPad(
                    x = draftX,
                    y = draftY,
                    onMove = { nx, ny ->
                        draftX = nx
                        draftY = ny
                    },
                    onCommit = { nx, ny ->
                        draftX = nx
                        draftY = ny
                        onQuadrantCommit(nx, ny)
                    },
                )
                Text(
                    text = "探索\n冷门",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "多元混搭",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "自动过滤截图与文档",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "已收藏或打过标签的截图仍会保留",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = hideUtilityMedia,
                    onCheckedChange = onHideUtilityChange,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            ) {
                OutlinedButton(
                    onClick = {
                        draftX = 0f
                        draftY = 0f
                        onQuadrantCommit(0f, 0f)
                    },
                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("归位中心")
                }
                OutlinedButton(
                    onClick = { showClearConfirm = true },
                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("清空浏览与偏好记录", color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(LocalAlbumSpacing.Small))
        }
    }
}

@Composable
private fun QuadrantPad(
    x: Float,
    y: Float,
    onMove: (Float, Float) -> Unit,
    onCommit: (Float, Float) -> Unit,
) {
    val primary = MaterialTheme.colorScheme.primary
    val primaryContainer = MaterialTheme.colorScheme.primaryContainer
    val tertiaryContainer = MaterialTheme.colorScheme.tertiaryContainer
    val secondaryContainer = MaterialTheme.colorScheme.secondaryContainer
    val surfaceHigh = MaterialTheme.colorScheme.surfaceContainerHigh
    val outline = MaterialTheme.colorScheme.outlineVariant
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
    val params = RecommendationQuadrantPolicy.resolve(x, y)
    val haptic = LocalHapticFeedback.current
    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnCommit by rememberUpdatedState(onCommit)
    var isDragging by remember { mutableStateOf(false) }

    val targetX = x.coerceIn(-1f, 1f)
    val targetY = y.coerceIn(-1f, 1f)
    val positionSpring = if (isDragging) {
        spring<Float>(dampingRatio = 0.88f, stiffness = 950f)
    } else {
        spring<Float>(dampingRatio = 0.74f, stiffness = 260f)
    }
    val animatedX by animateFloatAsState(
        targetValue = targetX,
        animationSpec = positionSpring,
        label = "quadrantX",
    )
    val animatedY by animateFloatAsState(
        targetValue = targetY,
        animationSpec = positionSpring,
        label = "quadrantY",
    )
    val haloRadius by animateFloatAsState(
        targetValue = if (isDragging) 48f else 34f,
        animationSpec = spring(dampingRatio = 0.70f, stiffness = 400f),
        label = "quadrantHaloRadius",
    )
    val haloAlpha by animateFloatAsState(
        targetValue = if (isDragging) 0.30f else 0.18f,
        animationSpec = spring(stiffness = 400f),
        label = "quadrantHaloAlpha",
    )
    val puckOuterRadius by animateFloatAsState(
        targetValue = if (isDragging) 23f else 20f,
        animationSpec = spring(dampingRatio = 0.70f, stiffness = 400f),
        label = "quadrantPuckOuter",
    )
    val puckInnerRadius by animateFloatAsState(
        targetValue = if (isDragging) 17.5f else 15f,
        animationSpec = spring(dampingRatio = 0.70f, stiffness = 400f),
        label = "quadrantPuckInner",
    )

    Box(
        modifier = Modifier
            .size(240.dp)
            .semantics {
                contentDescription = "二维象限偏好画布"
                stateDescription = RecommendationQuadrantPolicy.moodSummary(params)
            }
            .pointerInput(Unit) {
                var lastTapTimeMs = 0L
                var lastTapPos = Offset.Zero
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startPos = down.position
                    var latestX = ((startPos.x / size.width) * 2f - 1f).coerceIn(-1f, 1f)
                    var latestY = (1f - (startPos.y / size.height) * 2f).coerceIn(-1f, 1f)
                    var prevSignX = when {
                        latestX > 0.02f -> 1
                        latestX < -0.02f -> -1
                        else -> 0
                    }
                    var prevSignY = when {
                        latestY > 0.02f -> 1
                        latestY < -0.02f -> -1
                        else -> 0
                    }
                    var movedDistance = 0f
                    isDragging = true
                    currentOnMove(latestX, latestY)

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id }
                            ?: event.changes.firstOrNull()
                            ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        change.consume()
                        val delta = change.position - startPos
                        val dist = kotlin.math.hypot(delta.x.toDouble(), delta.y.toDouble()).toFloat()
                        if (dist > movedDistance) movedDistance = dist
                        latestX = ((change.position.x / size.width) * 2f - 1f).coerceIn(-1f, 1f)
                        latestY = (1f - (change.position.y / size.height) * 2f).coerceIn(-1f, 1f)
                        val signX = when {
                            latestX > 0.02f -> 1
                            latestX < -0.02f -> -1
                            else -> 0
                        }
                        val signY = when {
                            latestY > 0.02f -> 1
                            latestY < -0.02f -> -1
                            else -> 0
                        }
                        if ((signX != 0 && prevSignX != 0 && signX != prevSignX) ||
                            (signY != 0 && prevSignY != 0 && signY != prevSignY)
                        ) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        if (signX != 0) prevSignX = signX
                        if (signY != 0) prevSignY = signY
                        currentOnMove(latestX, latestY)
                    }

                    isDragging = false
                    val nowMs = System.currentTimeMillis()
                    val isTap = movedDistance < 16f
                    val tapDelta = startPos - lastTapPos
                    val isDoubleTap = isTap &&
                        (nowMs - lastTapTimeMs) <= 320L &&
                        kotlin.math.hypot(tapDelta.x.toDouble(), tapDelta.y.toDouble()) <= 64.0
                    if (isDoubleTap) {
                        lastTapTimeMs = 0L
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        currentOnCommit(0f, 0f)
                    } else {
                        if (isTap) {
                            lastTapTimeMs = nowMs
                            lastTapPos = startPos
                        } else {
                            lastTapTimeMs = 0L
                        }
                        currentOnCommit(latestX, latestY)
                    }
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val halfW = w / 2f
            val halfH = h / 2f

            // 四象限轻底色
            drawRect(primaryContainer.copy(alpha = 0.28f), topLeft = Offset(0f, 0f), size = Size(halfW, halfH))
            drawRect(tertiaryContainer.copy(alpha = 0.28f), topLeft = Offset(halfW, 0f), size = Size(halfW, halfH))
            drawRect(secondaryContainer.copy(alpha = 0.28f), topLeft = Offset(0f, halfH), size = Size(halfW, halfH))
            drawRect(surfaceHigh.copy(alpha = 0.55f), topLeft = Offset(halfW, halfH), size = Size(halfW, halfH))

            // 边框与十字坐标轴
            drawRoundRect(
                color = outline,
                cornerRadius = CornerRadius(24f, 24f),
                style = Stroke(width = 3f),
            )
            drawLine(outline, start = Offset(halfW, 0f), end = Offset(halfW, h), strokeWidth = 2f)
            drawLine(outline, start = Offset(0f, halfH), end = Offset(w, halfH), strokeWidth = 2f)

            // 中心均衡圆环
            drawCircle(
                color = outline.copy(alpha = 0.6f),
                radius = w * 0.11f,
                center = Offset(halfW, halfH),
                style = Stroke(width = 2f),
            )

            // 弹性中心连线与平滑弹簧圆点 Puck
            val px = ((animatedX.coerceIn(-1f, 1f) + 1f) / 2f) * w
            val py = ((1f - animatedY.coerceIn(-1f, 1f)) / 2f) * h
            drawLine(
                color = primary.copy(alpha = 0.32f),
                start = Offset(halfW, halfH),
                end = Offset(px, py),
                strokeWidth = 3.5f,
                cap = StrokeCap.Round,
            )
            drawCircle(color = primary.copy(alpha = haloAlpha), radius = haloRadius, center = Offset(px, py))
            drawCircle(color = Color.White, radius = puckOuterRadius, center = Offset(px, py))
            drawCircle(color = primary, radius = puckInnerRadius, center = Offset(px, py))
        }

        // 四角象限文案
        Text("深度沉浸", style = MaterialTheme.typography.labelSmall, color = labelColor, modifier = Modifier.align(Alignment.TopStart).padding(10.dp))
        Text("主题盲盒", style = MaterialTheme.typography.labelSmall, color = labelColor, modifier = Modifier.align(Alignment.TopEnd).padding(10.dp))
        Text("品味拼盘", style = MaterialTheme.typography.labelSmall, color = labelColor, modifier = Modifier.align(Alignment.BottomStart).padding(10.dp))
        Text("全库漫游", style = MaterialTheme.typography.labelSmall, color = labelColor, modifier = Modifier.align(Alignment.BottomEnd).padding(10.dp))
    }
}

/** 顶栏右侧迷你二维象限圆点指示器图标（反映当前 `(x, y)` 偏移）。 */
@Composable
internal fun MiniQuadrantIndicatorIcon(
    x: Float,
    y: Float,
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.onSurfaceVariant
    val animX by animateFloatAsState(
        targetValue = x.coerceIn(-1f, 1f),
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 360f),
        label = "miniQuadrantX",
    )
    val animY by animateFloatAsState(
        targetValue = y.coerceIn(-1f, 1f),
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 360f),
        label = "miniQuadrantY",
    )
    Canvas(modifier = modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        drawRoundRect(color = outline, cornerRadius = CornerRadius(5f, 5f), style = Stroke(width = 2f))
        drawLine(outline.copy(alpha = 0.6f), Offset(w / 2f, 2f), Offset(w / 2f, h - 2f), strokeWidth = 1.2f)
        drawLine(outline.copy(alpha = 0.6f), Offset(2f, h / 2f), Offset(w - 2f, h / 2f), strokeWidth = 1.2f)
        val px = 4f + ((animX + 1f) / 2f) * (w - 8f)
        val py = 4f + ((1f - animY) / 2f) * (h - 8f)
        drawCircle(color = primary, radius = 3.6f, center = Offset(px, py))
    }
}
