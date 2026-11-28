package com.ken1dot.spartanbar

internal object NativeBarGeometry {
    fun height(inset: Int, resourceHeight: Int, cutoutTop: Int, fallback: Int): Int =
        maxOf(inset, resourceHeight, cutoutTop).takeIf { it > 0 } ?: fallback.coerceAtLeast(1)
}
