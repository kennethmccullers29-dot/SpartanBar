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
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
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
    /** A fresh task list that arrived while a card was being dragged or closed; applied once that finishes. */
    private var pendingTasks: List<RecentAppTask>? = null
    private var activeDrags = 0
    /** Tasks already closed here; a list fetched before the close finished must not bring them back. */
    private val removedTaskIds = mutableSetOf<Int>()
    /** Set once a card is tapped so a second tap (or a late close) can't start another switch. */
    private var selecting = false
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
        private const val ENTER_SCALE = 1.06f
        /** Distance (dp) or flick speed (dp/s) that closes a card when it's released. */
        private const val DISMISS_DISTANCE_DP = 72
        private const val DISMISS_VELOCITY_DP = 900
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

    /** W10M-style entrance: the switcher settles from a slight zoom while fading in. */
    fun animateIn() {
        alpha = 0f
        scaleX = ENTER_SCALE
        scaleY = ENTER_SCALE
        animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(MetroMotion.DropdownEnterDuration)
            .setInterpolator(MetroMotion.Decel).start()
    }

    fun animateOut(onEnd: () -> Unit) {
        animate().cancel()
        animate().alpha(0f).scaleX(ENTER_SCALE).scaleY(ENTER_SCALE)
            .setDuration(MetroMotion.DropdownExitDuration)
            .setInterpolator(MetroMotion.Accel).withEndAction(onEnd).start()
    }

    /** Zooms the chosen card toward full screen while the others fade, like opening an app from the switcher. */
    private fun animateSelection(card: View) {
        cardViews.values.filter { it !== card }.forEach {
            it.cardAnim().alpha(0f).setDuration(120).setInterpolator(MetroMotion.Accel).start()
        }
        card.cardAnim().scaleX(1.12f).scaleY(1.12f).setDuration(MetroMotion.DropdownExitDuration)
            .setInterpolator(MetroMotion.Accel).start()
    }

    /** Lets the service restore the switcher if the app couldn't be brought to the front. */
    fun selectionFailed() {
        selecting = false
        cardViews.values.forEach {
            it.cardAnim().alpha(1f).scaleX(1f).scaleY(1f).setDuration(170)
                .setInterpolator(MetroMotion.Decel).start()
        }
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
        if (selecting) return
        val incoming = tasks.filterNot { it.taskId in removedTaskIds }
        if (closingAll || closingTasks.isNotEmpty() || activeDrags > 0) {
            // Rebuilding now would snap a card that is mid-swipe/mid-close back into place.
            pendingTasks = incoming
            return
        }
        pendingTasks = null
        if (incoming.isNotEmpty() && cardViews.size == incoming.size &&
            incoming.map { it.taskId } == this.tasks.map { it.taskId }) {
            // Same task list as already shown (e.g. cached cards, then the fresh query): update in place
            // instead of rebuilding and re-animating every card.
            this.tasks = incoming
            incoming.forEach { task -> task.preview?.let { setTaskPreview(task.taskId, it) } }
            updateCloseAll()
            return
        }
        if (incoming.isEmpty()) {
            this.tasks = incoming
            showMessage("No recent apps", false)
            return
        }
        val firstShow = cardViews.isEmpty()
        val previous = cardViews.toMap()
        this.tasks = incoming
        cardViews.clear()
        val liveIds = incoming.map { it.taskId }.toSet()
        iconTiles.keys.retainAll(liveIds)
        previewViews.keys.retainAll(liveIds)
        val added = mutableListOf<View>()
        incoming.forEach { task ->
            // Keep the card that is already on screen so a list refresh doesn't flash every card.
            cardViews[task.taskId] = previous[task.taskId] ?: card(task).also(added::add)
            task.preview?.let { setTaskPreview(task.taskId, it) }
        }
        if (firstShow) {
            columns.alpha = 0f
            columns.translationX = dp(10).toFloat()
            renderTaskColumns(animateCards = true)
            columns.animate().alpha(1f).translationX(0f).setDuration(180)
                .setInterpolator(MetroMotion.Decel).start()
        } else {
            renderTaskColumns(animateCards = false, animateReflow = true)
            added.forEach { card ->
                card.alpha = 0f
                card.cardAnim().alpha(1f).setDuration(170).setInterpolator(MetroMotion.Decel).start()
            }
        }
        updateCloseAll()
    }

    /** Applies a task list that arrived while cards were busy, once nothing is moving. */
    private fun applyPendingTasks() {
        if (closingAll || closingTasks.isNotEmpty() || activeDrags > 0) return
        pendingTasks?.let { setTasks(it) }
    }

    private fun renderTaskColumns(animateCards: Boolean, animateReflow: Boolean = false) {
        if (tasks.isEmpty()) {
            showMessage("No recent apps", false)
            return
        }
        val oldPositions = if (animateReflow) cardViews.filterValues { it.isAttachedToWindow }
            .mapValues { (_, card) -> IntArray(2).also(card::getLocationOnScreen) }
        else emptyMap()
        if (animateReflow) cardViews.values.forEach { card ->
            // Measure from the card's resting place; a reflow still in flight would skew the offsets.
            card.cardAnim().cancel()
            card.translationX = 0f
            card.translationY = 0f
        }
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
                        .setDuration(170).setInterpolator(MetroMotion.Decel).start()
                }
                (taskCard.parent as? android.view.ViewGroup)?.removeView(taskCard)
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
                            card.cardAnim().translationX(0f).translationY(0f).setDuration(220)
                                .setInterpolator(MetroMotion.Decel).start()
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
        setOnClickListener {
            if (selecting || closingAll || task.taskId in closingTasks) return@setOnClickListener
            selecting = true
            animateSelection(this)
            onSelect(task)
        }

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
                rightMargin = dp(40)
            })
            if (!task.home) addView(ImageView(context).apply {
                setImageResource(R.drawable.mdl2_cancel)
                setColorFilter(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
                isClickable = true
                isFocusable = true
                contentDescription = "Close ${task.label}"
                // Bigger touch target than the glyph so the X is easy to hit; padding keeps the glyph small.
                setPadding(dp(10), dp(12), dp(4), dp(12))
                setOnClickListener {
                    if (!selecting && !closingAll) dismissTask(task, taskCard)
                }
            }, FrameLayout.LayoutParams(dp(40), LayoutParams.MATCH_PARENT, Gravity.END))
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
        var velocity: VelocityTracker? = null
        fun endDrag() {
            velocity?.recycle()
            velocity = null
            if (dragging) {
                dragging = false
                activeDrags = (activeDrags - 1).coerceAtLeast(0)
            }
        }
        fun springBack(view: View) {
            view.cardAnim().translationY(0f).alpha(1f).setDuration(170)
                .setInterpolator(MetroMotion.Decel).withEndAction { applyPendingTasks() }.start()
        }
        taskCard.setOnTouchListener { view, event ->
            // Only gate new gestures; a drag already under way must still see its UP/CANCEL to clean up.
            if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                (task.home || selecting || closingAll || task.taskId in closingTasks)) {
                endDrag()
                return@setOnTouchListener false
            }
            if (velocity == null && !dragging) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    endDrag()
                    velocity = VelocityTracker.obtain().also { it.addMovement(event) }
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    velocity?.addMovement(event)
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    val topRow = topRow(task)
                    val vertical = dy > dp(10) || topRow && dy < -dp(10)
                    if (!dragging && vertical && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f) {
                        dragging = true
                        activeDrags++
                        view.isPressed = false
                        view.cardAnim().cancel()
                    }
                    if (!dragging) return@setOnTouchListener false
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    // Bottom-row cards can only move down, top-row cards in either direction.
                    view.translationY = if (topRow) dy else dy.coerceAtLeast(0f)
                    view.alpha = (1f - kotlin.math.abs(view.translationY) / (view.height * 1.5f)).coerceAtLeast(0.25f)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val handled = dragging
                    if (dragging) {
                        velocity?.addMovement(event)
                        velocity?.computeCurrentVelocity(1000)
                        val vy = velocity?.yVelocity ?: 0f
                        val travel = view.translationY
                        val flick = kotlin.math.abs(vy) > DISMISS_VELOCITY_DP * density &&
                            kotlin.math.sign(vy) == kotlin.math.sign(travel)
                        endDrag()
                        if (kotlin.math.abs(travel) > dp(DISMISS_DISTANCE_DP) || flick) dismissTask(task, taskCard)
                        else springBack(view)
                    } else endDrag()
                    handled
                }
                MotionEvent.ACTION_CANCEL -> {
                    val handled = dragging
                    endDrag()
                    if (view.translationY != 0f) springBack(view) else applyPendingTasks()
                    handled
                }
                else -> false
            }
        }
        return taskCard
    }

    private fun topRow(task: RecentAppTask) =
        rowCount == 1 || tasks.indexOfFirst { it.taskId == task.taskId } % rowCount == 0

    private fun forgetTask(taskId: Int) {
        removedTaskIds.add(taskId)
        tasks = tasks.filterNot { it.taskId == taskId }
        cardViews.remove(taskId)
        iconTiles.remove(taskId)
        previewViews.remove(taskId)
    }

    private fun dismissTask(task: RecentAppTask, card: View) {
        if (!closingTasks.add(task.taskId)) return
        card.cardAnim().cancel()
        val targetY = if (card.translationY < 0f)
            minOf(card.translationY - dp(60), -dp(DISMISS_DISTANCE_DP).toFloat())
        else maxOf(card.translationY + dp(60), dp(DISMISS_DISTANCE_DP).toFloat())
        // Ask for the close right away and animate at the same time; reflow once both are done.
        var animationDone = false
        var result: Boolean? = null
        fun finish() {
            val removed = result ?: return
            if (!animationDone) return
            closingTasks.remove(task.taskId)
            if (removed) {
                forgetTask(task.taskId)
                renderTaskColumns(animateCards = false, animateReflow = true)
                updateCloseAll()
            } else card.cardAnim().translationY(0f).alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(170).setInterpolator(MetroMotion.Decel).start()
            applyPendingTasks()
        }
        card.cardAnim().translationY(targetY)
            .alpha(0f).scaleX(0.94f).scaleY(0.94f)
            .setDuration(190).setInterpolator(MetroMotion.Accel).withEndAction {
                animationDone = true
                finish()
            }.start()
        onCloseTask(task) { removed -> post { result = removed; finish() } }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0 && h != renderedHeight && tasks.isNotEmpty() && closingTasks.isEmpty() && !closingAll &&
            activeDrags == 0)
            post {
                if (tasks.isNotEmpty() && closingTasks.isEmpty() && !closingAll && activeDrags == 0)
                    renderTaskColumns(animateCards = false)
            }
    }

    private fun updateCloseAll(message: String? = null) {
        val eligible = tasks.count { !it.home }
        closeAll.visibility = if (eligible > 0 || message != null) View.VISIBLE else View.GONE
        closeAll.text = message ?: "close all"
        closeAll.isEnabled = !closingAll && eligible > 0
        closeAll.alpha = if (closeAll.isEnabled || message != null) 1f else 0.5f
    }

    /** Slides every closable card away together, then removes the tasks one at a time. */
    private fun closeAllTasks() {
        if (closingAll || selecting) return
        val targets = tasks.filter { !it.home && it.taskId !in closingTasks }
        if (targets.isEmpty()) return
        closingAll = true
        updateCloseAll("closing\u2026")
        targets.forEachIndexed { index, task ->
            cardViews[task.taskId]?.cardAnim()?.translationY(dp(DISMISS_DISTANCE_DP).toFloat())
                ?.alpha(0f)?.setStartDelay(index * 30L)?.setDuration(190)
                ?.setInterpolator(MetroMotion.Accel)?.start()
        }
        var failed = 0
        fun next(index: Int) {
            if (index >= targets.size || !isAttachedToWindow) {
                closingAll = false
                renderTaskColumns(animateCards = false, animateReflow = true)
                updateCloseAll(if (failed > 0) "couldn't close $failed" else null)
                if (failed > 0) postDelayed({ if (!closingAll) updateCloseAll() }, 2500)
                applyPendingTasks()
                return
            }
            val task = targets[index]
            closingTasks.add(task.taskId)
            onCloseTask(task) { removed ->
                post {
                    closingTasks.remove(task.taskId)
                    if (removed) forgetTask(task.taskId)
                    else {
                        failed++
                        cardViews[task.taskId]?.cardAnim()?.translationY(0f)?.alpha(1f)
                            ?.setDuration(170)?.setInterpolator(MetroMotion.Decel)?.start()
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

    /** Card animator with any stagger delay from an earlier entrance/close-all cleared (delays persist). */
    private fun View.cardAnim() = animate().setStartDelay(0)

    private fun dp(value: Int) = (value * density).toInt()
}
