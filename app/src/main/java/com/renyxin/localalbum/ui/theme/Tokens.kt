package com.renyxin.localalbum.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 统一的圆角设计令牌。
 */
object LocalAlbumRadius {
    val Thumbnail: Dp = 4.dp
    val Compact: Dp = 8.dp
    val Button: Dp = 12.dp
    val Card: Dp = 16.dp
    val FloatingBar: Dp = 18.dp
    val Section: Dp = 20.dp
}

/**
 * 统一的间距与底部浮层留白令牌。
 */
object LocalAlbumSpacing {
    val XSmall: Dp = 4.dp
    val Small: Dp = 8.dp
    val Medium: Dp = 12.dp
    val Standard: Dp = 16.dp
    val Large: Dp = 24.dp
    val FloatingProgressClearance: Dp = 96.dp
}

/**
 * 最小可交互触控目标尺寸令牌。
 */
object LocalAlbumTouchTarget {
    val MinSize: Dp = 48.dp
}

val LocalAlbumShapes = Shapes(
    extraSmall = RoundedCornerShape(LocalAlbumRadius.Thumbnail),
    small = RoundedCornerShape(LocalAlbumRadius.Compact),
    medium = RoundedCornerShape(LocalAlbumRadius.Button),
    large = RoundedCornerShape(LocalAlbumRadius.Card),
    extraLarge = RoundedCornerShape(LocalAlbumRadius.Section),
)

val LocalAlbumTypography = Typography(
    titleLarge = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
    ),
)
