package com.ken1dot.spartanbar

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout

internal class MetroNavigationBarView(
    context: Context,
    private val onBack: () -> Unit,
    private val onHome: () -> Unit,
    private val onSearch: () -> Unit,
    private val onCamera: () -> Unit,
    private val onBackLongPress: () -> Unit
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private var lockScreenMode = false
    private var accentBackground: Int? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        populateButtons()
        updateBackground()
    }

    fun setAccentBackground(color: Int?) {
        if (accentBackground == color) return
        accentBackground = color
        updateBackground()
    }

    fun setLockScreenMode(enabled: Boolean) {
        if (lockScreenMode == enabled) return
        lockScreenMode = enabled
        removeAllViews()
        populateButtons()
        updateBackground()
    }

    private fun updateBackground() {
        val background = if (lockScreenMode) Color.BLACK else accentBackground ?: Color.BLACK
        setBackgroundColor(background)
        val foreground = if (Color.luminance(background) > 0.179f) Color.BLACK else Color.WHITE
        for (index in 0 until childCount) {
            val icon = (getChildAt(index) as FrameLayout).getChildAt(0) as ImageView
            icon.setColorFilter(foreground)
        }
    }

    private fun populateButtons() {
        if (lockScreenMode) {
            button(R.drawable.mdl2_camera, "Camera", onCamera)
            button(R.drawable.ic_start_s_tile, "Home", onHome, iconDp = 28f)
            button(R.drawable.mdl2_search, "Search", onSearch)
        } else {
            button(R.drawable.mdl2_back, "Back", onBack, onBackLongPress)
            button(R.drawable.ic_start_s_tile, "Home", onHome, iconDp = 28f)
            button(R.drawable.mdl2_search, "Search", onSearch)
        }
    }

    private fun button(
        icon: Int,
        label: String,
        action: () -> Unit,
        onLongPress: (() -> Unit)? = null,
        iconDp: Float = 24f
    ) {
        addView(FrameLayout(context).apply {
            isClickable = true
            isFocusable = true
            contentDescription = label
            setOnClickListener { action() }
            setOnLongClickListener {
                onLongPress?.let { it(); true } ?: false
            }
            val iconPx = (iconDp * density).toInt()
            addView(ImageView(context).apply {
                setImageResource(icon)
                setColorFilter(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER))
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
    }
}
