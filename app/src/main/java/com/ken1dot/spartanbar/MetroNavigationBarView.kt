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
    private val onBackLongPress: () -> Unit,
    /** Shows W10M's hide chevron at the left edge when set. */
    private val onHide: (() -> Unit)? = null
) : LinearLayout(context) {
    companion object {
        // W10M spacing: the three buttons sit at about 23%, 50% and 77% of the width, with a narrow
        // slot on each side (the left one holds the hide chevron).
        const val SIDE_WEIGHT = 0.35f
    }

    private val density = resources.displayMetrics.density
    private var lockScreenMode = false
    private var accentBackground: Int? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        populateButtons()
        updateBackground()
    }

    /** Bar fill: the accent or the matched app colour; null is the default black. */
    fun setBarBackground(color: Int?) {
        val opaque = color?.let { Color.rgb(Color.red(it), Color.green(it), Color.blue(it)) }
        if (accentBackground == opaque) return
        accentBackground = opaque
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
            ((getChildAt(index) as FrameLayout).getChildAt(0) as? ImageView)?.setColorFilter(foreground)
        }
    }

    private fun populateButtons() {
        val hide = onHide.takeUnless { lockScreenMode }
        if (hide != null) button(R.drawable.metro_chevron_up, "Hide navigation bar", hide,
            iconDp = 16f, weight = SIDE_WEIGHT, rotation = 180f)
        else sideSlot()
        if (lockScreenMode) {
            button(R.drawable.mdl2_camera, "Camera", onCamera)
            button(R.drawable.ic_start_s_tile, "Home", onHome, iconDp = 28f)
            button(R.drawable.mdl2_search, "Search", onSearch)
        } else {
            button(R.drawable.mdl2_back, "Back", onBack, onBackLongPress)
            button(R.drawable.ic_start_s_tile, "Home", onHome, iconDp = 28f)
            button(R.drawable.mdl2_search, "Search", onSearch)
        }
        sideSlot()
    }

    private fun sideSlot() = addView(FrameLayout(context), LayoutParams(0, LayoutParams.MATCH_PARENT, SIDE_WEIGHT))

    private fun button(
        icon: Int,
        label: String,
        action: () -> Unit,
        onLongPress: (() -> Unit)? = null,
        iconDp: Float = 24f,
        weight: Float = 1f,
        rotation: Float = 0f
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
                this.rotation = rotation
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER))
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, weight))
    }
}
