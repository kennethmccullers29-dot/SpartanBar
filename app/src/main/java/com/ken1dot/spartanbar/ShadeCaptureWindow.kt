package com.ken1dot.spartanbar

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.WindowManager

/** Adapted from thejaustin/SuperShade SuperShadeAccessibilityService, commit 2d423cb. */
internal object ShadeCaptureWindow {
    fun setGestureFocus(params: WindowManager.LayoutParams, active: Boolean) {
        params.flags = if (active) {
            (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        } else {
            (params.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()) or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
    }

    fun create(context: Context, height: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, 0, PixelFormat.TRANSLUCENT)
            .also { configure(context, it) }

    fun configure(context: Context, params: WindowManager.LayoutParams) {
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        params.gravity = Gravity.TOP or Gravity.START
        params.x = 0
        params.y = 0
        params.title = "SpartanBarGestureCapture"
        // Match SuperShade: do not add NO_LIMITS or force fitInsetsTypes(0) to this window.
        if (Build.VERSION.SDK_INT >= 30) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            params.preferredRefreshRate = try {
                (context.display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 120f).coerceAtLeast(60f)
            } catch (_: Exception) { 120f }
        } else if (Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
}
