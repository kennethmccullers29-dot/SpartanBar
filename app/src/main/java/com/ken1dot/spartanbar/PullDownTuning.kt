package com.ken1dot.spartanbar

internal object PullDownTuning {
    const val OPEN_DISTANCE_DP = 24f
    fun starts(dx: Float, dy: Float, density: Float, touchSlop: Int): Boolean =
        dy >= maxOf(OPEN_DISTANCE_DP * density, 20f, touchSlop.toFloat()) &&
            dy > kotlin.math.abs(dx) * 1.05f

    fun opens(distance: Float, density: Float): Boolean = distance >= OPEN_DISTANCE_DP * density

    fun flick(dx: Float, dy: Float, density: Float, elapsed: Long, velocity: Float): Boolean =
        opens(dy, density) && dy > kotlin.math.abs(dx) * 1.05f &&
            (elapsed <= 350L || velocity >= 600f * density)
}
