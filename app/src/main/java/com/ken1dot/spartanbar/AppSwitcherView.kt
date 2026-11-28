package com.ken1dot.spartanbar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

internal data class RecentAppTask(
    val taskId: Int,
    val rootTaskId: Int,
    val packageName: String,
    val activityName: String?,
    val label: String,
    val icon: Drawable,
    val home: Boolean,
    val preview: Bitmap?
)

internal class AppSwitcherView(
    context: Context,
    private val onSelect: (RecentAppTask) -> Unit,
    private val onCloseTask: (RecentAppTask, (Boolean) -> Unit) -> Unit,
    private val onCloseSwitcher: () -> Unit,
    private val onOpenSystemRecents: () -> Unit,
    private val onWallpaperLoaded: (Bitmap) -> Unit,
    accentColor: Int
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private var accentColor = accentColor
    private val iconTiles = mutableMapOf<Int, View>()
    private val previewViews = mutableMapOf<Int, ImageView>()
    private val cardViews = linkedMapOf<Int, View>()
    private val closingTasks = mutableSetOf<Int>()
    private var tasks = emptyList<RecentAppTask>()
    private val wallpaper = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val columns = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private var rowCount = 2
    private var renderedHeight = 0
    private var closingAll = false
    private val closeAll = TextView(context).apply {
        text = "close all"
        setTextColor(Color.WHITE)
        textSize = 15f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(24), 0, dp(24), 0)
        isClickable = true
        isFocusable = true
        contentDescription = "Close all apps"
        visibility = View.GONE
        setOnClickListener { closeAllTasks() }
    }
    private val list = HorizontalScrollView(context).apply {
        isFillViewport = true
        clipToPadding = false
        isHorizontalScrollBarEnabled = false
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(columns, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(wallpaper, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(View(context).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0))
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
            bottomMargin = dp(CLOSE_ALL_AREA_DP)
        })
        addView(closeAll, LayoutParams(LayoutParams.WRAP_CONTENT, dp(CLOSE_ALL_AREA_DP),
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        setOnClickListener { onCloseSwitcher() }
        loadLauncherWallpaper()
    }

    private fun loadLauncherWallpaper() {
        cachedLauncherWallpaper?.takeUnless { it.isRecycled }?.let {
            wallpaper.setImageBitmap(it)
            onWallpaperLoaded(it)
        }
        val hadCached = cachedLauncherWallpaper?.isRecycled == false
        Thread {
            val bitmap = decodeLauncherWallpaper(context)
            if (bitmap == null) {
                // Fallback to the system wallpaper off the main thread (decoding it is expensive).
                if (hadCached) return@Thread
                val system = runCatching {
                    android.app.WallpaperManager.getInstance(context).drawable
                }.getOrNull() ?: return@Thread
                post { if (isAttachedToWindow && wallpaper.drawable == null) wallpaper.setImageDrawable(system) }
                return@Thread
            }
            cachedLauncherWallpaper = bitmap
            post {
                if (isAttachedToWindow) {
                    wallpaper.setImageBitmap(bitmap)
                    onWallpaperLoaded(bitmap)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    companion object {
        /** Up to this many recent apps are shown in a single row; more switch to two rows. */
        private const val ONE_ROW_MAX = 4
        private const val CLOSE_ALL_AREA_DP = 56
        @Volatile private var cachedLauncherWallpaper: Bitmap? = null

        fun preloadLauncherWallpaper(context: Context) {
            if (cachedLauncherWallpaper == null) Thread {
                decodeLauncherWallpaper(context)?.let {
                    cachedLauncherWallpaper = it
                }
            }.start()
        }

        private fun decodeLauncherWallpaper(context: Context): Bitmap? = runCatching {
            val uri = Uri.parse("content://com.ken1dot.spartanlauncher.accent/start-wallpaper")
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val boundsStream = context.contentResolver.openInputStream(uri)
            if (boundsStream == null) return null
            boundsStream.use {
                BitmapFactory.decodeStream(it, null, options)
            }
            if (options.outWidth <= 0 || options.outHeight <= 0) return null
            val targetWidth = context.resources.displayMetrics.widthPixels * 2
            val targetHeight = context.resources.displayMetrics.heightPixels * 2
            var sample = 1
            while (options.outWidth / sample > targetWidth || options.outHeight / sample > targetHeight)
                sample *= 2
            val bitmap = BitmapFactory.Options().let { decode ->
                decode.inSampleSize = sample
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, decode)
                }
            }
            bitmap
        }.getOrNull()
    }

    fun animateIn() {
        alpha = 0f
        translationY = dp(18).toFloat()
        animate().alpha(1f).translationY(0f).setDuration(210)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    fun animateOut(onEnd: () -> Unit) {
        animate().alpha(0f).translationY(dp(12).toFloat()).setDuration(130)
            .setInterpolator(AccelerateInterpolator()).withEndAction(onEnd).start()
    }

    fun showUnavailable() {
        showMessage("Shizuku+ or Shizuku shell access is needed to show recent apps", true)
    }

    fun setAccentColor(color: Int) {
        accentColor = color
        iconTiles.values.forEach { it.setBackgroundColor(color) }
    }

    fun setTaskPreview(taskId: Int, preview: Bitmap) {
        previewViews[taskId]?.apply {
            setPadding(0, 0, 0, 0)
            alpha = 1f
            // Fit (letterbox) instead of crop so no app content is cut when the thumbnail and card aspects differ.
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.rgb(18, 20, 23))
            if (!preview.isRecycled) setImageBitmap(preview)
        }
    }

    fun setTasks(tasks: List<RecentAppTask>) {
        if (closingAll) return
        if (tasks.isNotEmpty() && closingTasks.isEmpty() && cardViews.size == tasks.size &&
            tasks.map { it.taskId } == this.tasks.map { it.taskId }) {
            // Same task list as already shown (e.g. cached cards, then the fresh query): update in place
            // instead of rebuilding and re-animating every card.
            this.tasks = tasks
            tasks.forEach { task -> task.preview?.let { setTaskPreview(task.taskId, it) } }
            updateCloseAll()
            return
        }
        this.tasks = tasks
        cardViews.clear()
        iconTiles.clear()
        previewViews.clear()
        if (tasks.isEmpty()) {
            showMessage("No recent apps", false)
            return
        }
        columns.alpha = 0f
        columns.translationX = dp(10).toFloat()
        tasks.forEach { cardViews[it.taskId] = card(it) }
        renderTaskColumns(animateCards = true)
        updateCloseAll()
        columns.animate().alpha(1f).translationX(0f).setDuration(180)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    private fun renderTaskColumns(animateCards: Boolean, animateReflow: Boolean = false) {
        if (tasks.isEmpty()) {
            showMessage("No recent apps", false)
            return
        }
        val oldPositions = if (animateReflow) cardViews.mapValues { (_, card) ->
            IntArray(2).also(card::getLocationOnScreen)
        } else emptyMap()
        (0 until columns.childCount).forEach { index ->
            (columns.getChildAt(index) as? LinearLayout)?.removeAllViews()
        }
        columns.removeAllViews()
        val screenWidth = resources.displayMetrics.widthPixels / density
        val cardWidth = (screenWidth / 3.08f).toInt().coerceAtLeast(108)
        rowCount = if (tasks.size <= ONE_ROW_MAX) 1 else 2
        // Before the first layout pass height is 0; use the window height the service requested so the
        // cached cards are already the final size on the first frame.
        val layoutHeight = height.takeIf { it > 0 } ?: layoutParams?.height?.takeIf { it > 0 }
            ?: (resources.displayMetrics.heightPixels / 2)
        renderedHeight = layoutHeight
        val usableHeight = layoutHeight /
            density - CLOSE_ALL_AREA_DP - 52f
        // Card size stays the same in both modes so proportions don't change; one row is just centered.
        val cardHeight = (usableHeight / 2f).toInt().coerceIn(160, 320)
        val rowGap = dp(12)
        tasks.chunked(rowCount).forEach { pair ->
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            pair.forEachIndexed { index, task ->
                val taskCard = cardViews[task.taskId] ?: return@forEachIndexed
                if (animateCards) taskCard.apply {
                    alpha = 0f
                    scaleX = 0.97f
                    scaleY = 0.97f
                    animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setStartDelay(index * 20L)
                        .setDuration(170).setInterpolator(DecelerateInterpolator()).start()
                }
                column.addView(taskCard, LinearLayout.LayoutParams(dp(cardWidth), dp(cardHeight)))
                if (index == 0 && pair.size > 1)
                    column.addView(View(context), LinearLayout.LayoutParams(1, rowGap))
            }
            columns.addView(column, LinearLayout.LayoutParams(dp(cardWidth), LayoutParams.MATCH_PARENT).apply {
                marginEnd = dp(12)
            })
        }
        list.setPadding(dp(18), dp(20), dp(18), dp(20))
        if (animateReflow) {
            val observer = object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    columns.viewTreeObserver.removeOnPreDrawListener(this)
                    cardViews.forEach { (taskId, card) ->
                        val old = oldPositions[taskId] ?: return@forEach
                        val current = IntArray(2)
                        card.getLocationOnScreen(current)
                        val dx = (old[0] - current[0]).toFloat()
                        val dy = (old[1] - current[1]).toFloat()
                        if (dx != 0f || dy != 0f) {
                            card.translationX = dx
                            card.translationY = dy
                            card.animate().translationX(0f).translationY(0f).setDuration(220)
                                .setInterpolator(DecelerateInterpolator()).start()
                        }
                    }
                    return true
                }
            }
            columns.viewTreeObserver.addOnPreDrawListener(observer)
        }
    }

    private fun card(task: RecentAppTask): View {
        lateinit var taskCard: LinearLayout
        taskCard = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true
        isFocusable = true
        contentDescription = task.label
        setOnClickListener { onSelect(task) }

        val header = FrameLayout(context).apply {
            val iconTile = ImageView(context).apply {
                setImageDrawable(task.icon)
                setBackgroundColor(accentColor)
                setPadding(dp(5), dp(5), dp(5), dp(5))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            iconTiles[task.taskId] = iconTile
            addView(iconTile, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                leftMargin = dp(0)
            })
            addView(TextView(context).apply {
                text = task.label
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
            }, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.START).apply {
                leftMargin = dp(36)
                rightMargin = dp(30)
            })
            if (!task.home) addView(ImageView(context).apply {
                setImageResource(R.drawable.mdl2_cancel)
                setColorFilter(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
                isClickable = true
                isFocusable = true
                contentDescription = "Close ${task.label}"
                setOnClickListener { dismissTask(task, taskCard) }
            }, FrameLayout.LayoutParams(dp(30), LayoutParams.MATCH_PARENT, Gravity.END).apply {
                setMargins(0, dp(6), 0, dp(6))
            })
        }
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, dp(38)))

        val preview = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.rgb(18, 20, 23))
            if (task.preview?.isRecycled == false) {
                setImageBitmap(task.preview)
            } else {
                setBackgroundColor(Color.rgb(18, 20, 23))
                setImageDrawable(task.icon)
                setPadding(dp(45), dp(45), dp(45), dp(45))
                scaleType = ImageView.ScaleType.FIT_CENTER
                alpha = 0.7f
            }
            contentDescription = "${task.label} preview"
        }
        previewViews[task.taskId] = preview
        addView(preview, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
        var downX = 0f
        var downY = 0f
        var dragging = false
        taskCard.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                    false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    val topRow = tasks.indexOfFirst { it.taskId == task.taskId } % rowCount == 0
                    val vertical = dy > dp(10) || topRow && dy < -dp(10)
                    if (!task.home && vertical && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f)
                        dragging = true
                    if (!dragging) return@setOnTouchListener false
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    view.translationY = dy
                    view.alpha = (1f - kotlin.math.abs(dy) / (view.height * 1.5f)).coerceAtLeast(0.25f)
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val handled = dragging
                    val deltaY = event.rawY - downY
                    val topRow = tasks.indexOfFirst { it.taskId == task.taskId } % rowCount == 0
                    if (!task.home && dragging && (deltaY > dp(72) || topRow && deltaY < -dp(72)))
                        dismissTask(task, taskCard)
                    else if (view.translationY != 0f)
                        view.animate().translationY(0f).alpha(1f).setDuration(150).start()
                    dragging = false
                    handled
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    val handled = dragging
                    dragging = false
                    if (view.translationY != 0f) view.animate().translationY(0f).alpha(1f).setDuration(150).start()
                    handled
                }
                else -> false
            }
        }
        return taskCard
    }

    private fun dismissTask(task: RecentAppTask, card: View) {
        if (!closingTasks.add(task.taskId)) return
        card.animate().cancel()
        val targetY = if (card.translationY < 0f)
            minOf(card.translationY - dp(60), -dp(72).toFloat())
        else maxOf(card.translationY + dp(60), dp(72).toFloat())
        card.animate().translationY(targetY)
            .alpha(0f).scaleX(0.94f).scaleY(0.94f)
            .setDuration(190).setInterpolator(AccelerateInterpolator()).withEndAction {
                onCloseTask(task) { removed ->
                    post {
                        closingTasks.remove(task.taskId)
                        if (removed) {
                            tasks = tasks.filterNot { it.taskId == task.taskId }
                            cardViews.remove(task.taskId)
                            iconTiles.remove(task.taskId)
                            previewViews.remove(task.taskId)
                            renderTaskColumns(animateCards = false, animateReflow = true)
                            updateCloseAll()
                        } else card.animate().translationY(0f).alpha(1f).scaleX(1f).scaleY(1f)
                            .setDuration(170).setInterpolator(DecelerateInterpolator()).start()
                    }
                }
            }.start()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0 && h != renderedHeight && tasks.isNotEmpty() && closingTasks.isEmpty() && !closingAll)
            post { if (tasks.isNotEmpty() && closingTasks.isEmpty()) renderTaskColumns(animateCards = false) }
    }

    private fun updateCloseAll(message: String? = null) {
        val eligible = tasks.count { !it.home }
        closeAll.visibility = if (eligible > 0 || message != null) View.VISIBLE else View.GONE
        closeAll.text = message ?: "close all"
        closeAll.isEnabled = !closingAll && eligible > 0
        closeAll.alpha = if (closeAll.isEnabled || message != null) 1f else 0.5f
    }

    /** Removes each eligible recent task one at a time through the same path as the per-card close. */
    private fun closeAllTasks() {
        if (closingAll) return
        val targets = tasks.filter { !it.home && it.taskId !in closingTasks }
        if (targets.isEmpty()) return
        closingAll = true
        updateCloseAll("closing\u2026")
        var failed = 0
        fun next(index: Int) {
            if (index >= targets.size || !isAttachedToWindow) {
                closingAll = false
                renderTaskColumns(animateCards = false, animateReflow = true)
                updateCloseAll(if (failed > 0) "couldn't close $failed" else null)
                if (failed > 0) postDelayed({ if (!closingAll) updateCloseAll() }, 2500)
                return
            }
            val task = targets[index]
            val card = cardViews[task.taskId]
            closingTasks.add(task.taskId)
            card?.animate()?.alpha(0.35f)?.setDuration(120)?.start()
            onCloseTask(task) { removed ->
                post {
                    closingTasks.remove(task.taskId)
                    if (removed) {
                        tasks = tasks.filterNot { it.taskId == task.taskId }
                        cardViews.remove(task.taskId)
                        iconTiles.remove(task.taskId)
                        previewViews.remove(task.taskId)
                    } else {
                        failed++
                        card?.animate()?.alpha(1f)?.setDuration(150)?.start()
                    }
                    next(index + 1)
                }
            }
        }
        next(0)
    }

    private fun showMessage(message: String, showSystemRecents: Boolean) {
        closeAll.visibility = View.GONE
        tasks = emptyList()
        cardViews.clear()
        iconTiles.clear()
        previewViews.clear()
        columns.removeAllViews()
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(TextView(context).apply {
                text = message
                setTextColor(Color.WHITE)
                textSize = 16f
                gravity = Gravity.CENTER
            })
            if (showSystemRecents) addView(TextView(context).apply {
                text = "Open Android Recents"
                setTextColor(Color.rgb(0, 120, 215))
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(18), dp(16), dp(18))
                isClickable = true
                isFocusable = true
                setOnClickListener { onOpenSystemRecents() }
            })
        }
        columns.addView(panel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        list.setPadding(0, 0, 0, 0)
    }

    private fun dp(value: Int) = (value * density).toInt()
}
