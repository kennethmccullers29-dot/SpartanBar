package com.ken1dot.spartanbar

import android.view.animation.PathInterpolator
import android.view.animation.Interpolator
import kotlin.math.exp

/** W10M motion curves shared by every SpartanBar animation. */
internal object MetroMotion {
    /** Entrances and settles: fast start, long soft landing. */
    val Decel = PathInterpolator(0.1f, 0.9f, 0.2f, 1f)
    /** Exits: gentle start, quick finish. */
    val Accel = PathInterpolator(0.7f, 0f, 1f, 0.5f)

    const val DropdownEnterDuration = 280L
    const val DropdownExitDuration = 200L
    val ToastEntrance = PathInterpolator(0.2f, 0f, 0.25f, 1f)
    val ToastSlide = Interpolator { fraction ->
        (1f - exp(-6f * fraction)) / (1f - exp(-6f))
    }

    /** Duration for finishing a drag: follows the finger's speed, clamped to 140-300ms. */
    fun settleDuration(remainingPx: Float, velocityPxPerSec: Float, fallback: Long): Long {
        val v = kotlin.math.abs(velocityPxPerSec)
        if (v < 300f) return fallback
        return (kotlin.math.abs(remainingPx) / v * 1000f * 1.8f).toLong().coerceIn(140L, 300L)
    }
}
