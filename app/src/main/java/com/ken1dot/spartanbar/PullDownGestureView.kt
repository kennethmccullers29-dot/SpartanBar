package com.ken1dot.spartanbar

import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import android.view.View

// Gesture lifecycle adapted from SuperShadeAccessibilityService at 2d423cb.
// We retain a deliberate 24dp threshold rather than SuperShade's 14dp/short-fling trigger.
internal class PullDownGestureView(
    context: Context,
    private val onDrag: (distancePx: Float, released: Boolean) -> Unit,
    private val onDiagnostic: (String) -> Unit = {},
    private val onTouchStreamState: (active: Boolean) -> Unit = {},
    private val onTap: (x: Float, screenY: Float) -> Unit = { _, _ -> },
    private val canCapture: () -> Boolean = { true }
) : View(context) {
    private var startY = 0f
    private var startX = 0f
    private var dragging = false
    private var lastDistance = 0f
    private var peakDistance = 0f
    private var tracker: android.view.VelocityTracker? = null
    /** Finger speed at release (px/s, down is positive), read by the panel settle. */
    var releaseVelocity = 0f
        private set
    private val density = resources.displayMetrics.density
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    private fun requestTransientBarBehavior() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            windowInsetsController?.systemBarsBehavior =
                android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestTransientBarBehavior()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) requestTransientBarBehavior()
        onDiagnostic("capture window FOCUS=$hasWindowFocus")
    }

    private fun trackRawMovement(event: MotionEvent) {
        val raw = MotionEvent.obtain(event)
        try {
            raw.offsetLocation(event.rawX - event.x, event.rawY - event.y)
            tracker?.addMovement(raw)
        } finally { raw.recycle() }
    }
    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true
        contentDescription = "Pull down for Action Center"
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!canCapture()) return false
                val exclusion = 10f * density
                if (width > 0 && (event.x < exclusion || event.x > width - exclusion)) return false
                startY = event.rawY
                startX = event.rawX
                dragging = false
                lastDistance = 0f
                peakDistance = 0f
                onDiagnostic("touch DOWN yDp=${(event.rawY / density).toInt()} localYDp=${(event.y / density).toInt()}")
                releaseVelocity = 0f
                tracker?.recycle()
                tracker = android.view.VelocityTracker.obtain()
                trackRawMovement(event)
                onTouchStreamState(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                trackRawMovement(event)
                val distance = (event.rawY - startY).coerceAtLeast(0f)
                lastDistance = distance
                peakDistance = maxOf(peakDistance, distance)
                if (!dragging && PullDownTuning.starts(event.rawX - startX, distance, density, touchSlop)) {
                    dragging = true
                    performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    onDiagnostic("drag START")
                }
                if (dragging) onDrag(distance, false)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val distance = (event.rawY - startY).coerceAtLeast(0f)
                trackRawMovement(event); tracker?.computeCurrentVelocity(1000)
                releaseVelocity = tracker?.yVelocity ?: 0f
                tracker?.recycle(); tracker = null
                val quickFlick = PullDownTuning.flick(event.rawX - startX, distance, density,
                    event.eventTime - event.downTime, releaseVelocity)
                val flungBack = releaseVelocity < -600f * density
                onDiagnostic("touch UP drag=$dragging flick=$quickFlick reverseVelocity=$flungBack distanceDp=${(distance / density).toInt()} peakDp=${(peakDistance / density).toInt()}")
                if (dragging || quickFlick) {
                    // The finger's final position decides open/close. A brief upward
                    // velocity spike must not erase an otherwise completed pull.
                    onDrag(distance, true)
                } else if (kotlin.math.abs(event.rawY - startY) < touchSlop &&
                    kotlin.math.abs(event.rawX - startX) < touchSlop) {
                    performClick()
                    onTap(event.x, event.rawY)
                }
                dragging = false
                onTouchStreamState(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                // SuperShade leaves a triggered shade open when Android cancels.
                // Only finish an opening that already crossed the deliberate threshold.
                onDiagnostic("touch CANCEL triggered=$dragging distanceDp=${(lastDistance / density).toInt()} peakDp=${(peakDistance / density).toInt()}")
                if (dragging) onDrag(maxOf(lastDistance, PullDownTuning.OPEN_DISTANCE_DP * density), true)
                dragging = false
                tracker?.recycle()
                tracker = null
                onTouchStreamState(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()
}
