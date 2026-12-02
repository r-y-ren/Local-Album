package com.renyxin.localalbum.core.image

import android.graphics.Bitmap

/**
 * 分类/嵌入类模型的通用预处理缩放：短边等比缩放到 [size]，再中心裁剪 [size]×[size]。
 *
 * 直接把任意长宽比硬拉伸到正方形会破坏纵横比（全景图/长截图被压扁），正是
 * OCR 错字与场景误判的同类根源；CLIP/MobileNet 官方预处理均为短边缩放+中心裁剪。
 */
fun centerCropSquare(src: Bitmap, size: Int): Bitmap {
    val w = src.width
    val h = src.height
    require(!src.isRecycled && w > 0 && h > 0 && size > 0) {
        "无效图像或目标尺寸: ${w}x$h -> $size (recycled=${src.isRecycled})"
    }
    val shortSide = minOf(w, h)
    val cropX = (w - shortSide) / 2
    val cropY = (h - shortSide) / 2
    val square = if (w != shortSide || h != shortSide) {
        Bitmap.createBitmap(src, cropX, cropY, shortSide, shortSide)
    } else {
        src
    }
    if (shortSide == size) {
        return square
    }
    val scaled = try {
        Bitmap.createScaledBitmap(square, size, size, true)
    } catch (t: Throwable) {
        if (square !== src && !square.isRecycled) {
            square.recycle()
        }
        throw t
    }
    if (square !== src && square !== scaled && !square.isRecycled) {
        square.recycle()
    }
    return scaled
}
