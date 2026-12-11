package com.ken1dot.spartanbar

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.WindowInsetsController
import android.view.WindowManager

/** Small reusable adapter for the working SpartanBar touch-ownership fix. */
internal class ActionCenterCaptureController(
    private val service: AccessibilityService,
    private val canCapture: () -> Boolean,
    private val onDrag: (distancePx: Float, released: Boolean, velocityPxPerSecond: Float) -> Unit,
    private val onTap: (x: Float, screenY: Float) -> Unit = { _, _ -> }
) : AutoCloseable {
    private val manager = service.getSystemService(WindowManager::class.java)
    private var capture: PullDownGestureView? = null
    private var focusHeld = false

    /** Call on the main thread. Height stays stable for the entire finger stream. */
    fun attach(nativeStatusBarHeightPx: Int) {
        if (capture != null) return
        // Exactly the bar's height: anything taller is an invisible strip that eats taps meant for the app.
        val height = nativeStatusBarHeightPx
        val view = PullDownGestureView(service,
            onDrag = { distance, released ->
                if (canCapture()) onDrag(distance, released, capture?.releaseVelocity ?: 0f)
            }, onTouchStreamState = ::setFocus, onTap = onTap, canCapture = canCapture)
        manager.addView(view, ShadeCaptureWindow.create(service, height))
        capture = view
    }

    private fun setFocus(active: Boolean) {
        if (active && !canCapture()) return
        val view = capture ?: return
        if (focusHeld == active) return
        val params = view.layoutParams as WindowManager.LayoutParams
        if (active && Build.VERSION.SDK_INT >= 30)
            view.windowInsetsController?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ShadeCaptureWindow.setGestureFocus(params, active)
        try {
            manager.updateViewLayout(view, params)
            focusHeld = active
            if (active) { view.isFocusableInTouchMode = true; view.requestFocus() }
            else view.clearFocus()
        } catch (_: RuntimeException) { focusHeld = false }
    }

    /**
     * A window takes every touch in its bounds even when its view ignores them, so while pulling can't open the
     * Action Center (full screen, locked) the capture window is hidden and taps reach the app underneath.
     */
    fun setEnabled(enabled: Boolean) {
        val view = capture ?: return
        if (!enabled) releaseFocus()
        view.visibility = if (enabled) android.view.View.VISIBLE else android.view.View.GONE
    }

    /** Release focus on screen-off / lock as well as normal UP and CANCEL. */
    fun releaseFocus() = setFocus(false)

    override fun close() {
        releaseFocus()
        capture?.let { if (it.parent != null) manager.removeView(it) }
        capture = null
    }
}
