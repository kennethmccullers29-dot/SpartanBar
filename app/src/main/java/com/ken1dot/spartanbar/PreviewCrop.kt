package com.ken1dot.spartanbar

import android.graphics.Bitmap

/** Trims system/overlay bar chrome off switcher thumbnails. Pure geometry so it can be reasoned about in isolation. */
internal object PreviewCrop {
    /** Returns [left, top, right, bottom] of the content area, or null when no (safe) crop applies. */
    fun contentBounds(width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int): IntArray? {
        if (width < 16 || height < 16) return null
        val l = left.coerceIn(0, width); val t = top.coerceIn(0, height)
        val r = right.coerceIn(0, width); val b = bottom.coerceIn(0, height)
        if (l + t + r + b == 0) return null
        // Bars never take more than a quarter of an edge; larger insets mean bad metadata (IME, split, etc.).
        if (l + r > width / 4 || t + b > height / 4) return null
        return intArrayOf(l, t, width - r, height - b)
    }

    /** Crops [source] into a new bitmap; the caller still owns [source]. Returns [source] if nothing to crop. */
    fun crop(source: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Bitmap {
        val rect = contentBounds(source.width, source.height, left, top, right, bottom) ?: return source
        return runCatching {
            Bitmap.createBitmap(source, rect[0], rect[1], rect[2] - rect[0], rect[3] - rect[1])
        }.getOrDefault(source)
    }
}