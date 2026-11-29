package com.ken1dot.spartanbar

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.service.notification.StatusBarNotification
import android.text.InputType
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Windows 10 Mobile toast with an accent strip and inline notification actions.
 */
internal class MetroNotificationToastView(
    context: Context,
    notification: StatusBarNotification,
    allowReply: Boolean,
    onOpen: () -> Unit,
    private val onDismiss: () -> Unit,
    private val onActionCompleted: () -> Unit,
    private val onExpandedChanged: (Boolean) -> Unit,
    private val onReplyRequested: () -> Unit
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private var touchStartY = 0f
    private var dragging = false
    private var expanded = false
    private var accent = Color.rgb(0, 120, 215)
    private var focusRequestGeneration = 0

    private val titleView: android.widget.TextView
    private val bodyView: android.widget.TextView?
    private val iconView: ImageView
    private val replyRow: LinearLayout?
    private val replyField: EditText?
    private val sendView: ImageView?
    private val handleStrip: FrameLayout
    private val chevron: ImageView
    private val replyAction =
        if (allowReply) NotificationReply.action(notification.notification) else null
    private val actions = if (allowReply) notification.notification.actions.orEmpty().filter {
        it.actionIntent != null && it.remoteInputs.isNullOrEmpty() && !it.title.isNullOrBlank() &&
            (Build.VERSION.SDK_INT < 31 || !it.isAuthenticationRequired)
    }.take(3) else emptyList()
    private val expandedText = notification.notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
        ?.takeIf { it.isNotBlank() }
    private val canExpand get() = replyAction != null || actions.isNotEmpty() || expandedText != null ||
        bodyView?.layout?.let { layout ->
            layout.lineCount > 0 && layout.getEllipsisCount(layout.lineCount - 1) > 0
        } == true
    private val actionsRow = LinearLayout(context).apply {
        visibility = GONE
        setPadding(dp(10), 0, dp(10), dp(8))
    }
    private val compactText: CharSequence?

    init {
        orientation = VERTICAL
        isClickable = true
        isFocusable = false
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        elevation = 0f

        val appName = try {
            context.packageManager.getApplicationLabel(
                context.packageManager.getApplicationInfo(notification.packageName, 0)
            ).toString()
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            notification.packageName.substringAfterLast('.')
        }
        val title = notification.notification.extras
            .getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?.takeIf { it.isNotBlank() } ?: appName
        val message = messageText(notification)?.takeUnless { it == title }
        compactText = message

        val body = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(10), dp(8), dp(12), dp(6))
        }

        iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            val drawable = try {
                notification.notification.smallIcon?.loadDrawable(context)?.mutate()
            } catch (_: RuntimeException) {
                null
            } ?: context.getDrawable(R.drawable.metro_message)?.mutate()
            setImageDrawable(drawable)
        }
        body.addView(iconView, LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) })

        val textColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.TOP
        }
        titleView = android.widget.TextView(context).apply {
            text = title
            textSize = 16f
            typeface = MetroFont.semibold(context)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textColumn.addView(titleView, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bodyView = message?.let { bodyText ->
            android.widget.TextView(context).apply {
                text = bodyText
                textSize = 15f
                typeface = MetroFont.light(context)
                includeFontPadding = false
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(dp(1).toFloat(), 1f)
            }.also {
                textColumn.addView(it, LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(1) })
            }
        }
        body.addView(textColumn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        if (replyAction != null) {
            val field = EditText(context).apply {
                // Flat white W10M field: no Material underline/ripple chrome.
                setBackgroundColor(Color.TRANSPARENT)
                backgroundTintList = null
                setTextColor(Color.BLACK)
                setHintTextColor(Color.rgb(120, 120, 120))
                hint = "Type a message"
                textSize = 17f
                typeface = MetroFont.regular(context)
                includeFontPadding = false
                isSingleLine = true
                maxLines = 1
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                    InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE
                imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                isLongClickable = true
                if (Build.VERSION.SDK_INT >= 29) {
                    textCursorDrawable = ColorDrawable(Color.BLACK)
                    textSelectHandle?.mutate()?.setTint(accent)
                }
                importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
                contentDescription = "Reply"
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEND) {
                        submit()
                        true
                    } else false
                }
                setOnClickListener { requestReplyFocus() }
            }
            replyField = field
            val fieldChrome = FrameLayout(context).apply {
                setBackgroundColor(Color.WHITE)
                minimumHeight = dp(44)
                addView(field, FrameLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
            }
            val send = ImageView(context).apply {
                setImageResource(R.drawable.metro_message)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(0, 0, 0, 0)
                isClickable = true
                contentDescription = "Send reply"
                setOnClickListener { submit() }
            }
            sendView = send
            replyRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(2), dp(10), dp(6))
                visibility = GONE
                addView(fieldChrome, LayoutParams(0, dp(44), 1f))
                addView(send, LayoutParams(dp(28), dp(28)).apply { leftMargin = dp(12) })
            }
            addView(replyRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        } else {
            replyField = null
            sendView = null
            replyRow = null
        }

        actions.forEachIndexed { index, action ->
            actionsRow.addView(TextView(context).apply {
                text = action.title
                textSize = 14f
                typeface = MetroFont.regular(context)
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(63, 63, 63))
                gravity = Gravity.CENTER
                minHeight = dp(44)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(4), dp(4), dp(4), dp(4))
                setOnClickListener {
                    try {
                        action.actionIntent.send()
                        onActionCompleted()
                    } catch (_: PendingIntent.CanceledException) {
                        onDismiss()
                    }
                }
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = dp(4)
            })
        }
        addView(actionsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        chevron = ImageView(context).apply {
            setImageResource(R.drawable.metro_chevron_up)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            rotation = 180f
        }
        handleStrip = FrameLayout(context).apply {
            addView(chevron, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
            setOnClickListener {
                if (!canExpand) return@setOnClickListener
                if (expanded) collapse() else expand(focus = replyAction != null)
            }
            setOnTouchListener { _, event -> handleGesture(event) }
        }
        addView(handleStrip, LayoutParams(LayoutParams.MATCH_PARENT, dp(20)))

        contentDescription = "$appName notification: $title${message?.let { ", $it" } ?: ""}"
        applyAccent(accent)
        setOnClickListener { if (!expanded) onOpen() }
        setOnTouchListener { _, event -> handleGesture(event) }
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            setPadding(cutout.left, 0, cutout.right, 0)
            insets
        }
        updateHandleMark()
        bodyView?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateHandleMark() }
    }

    private fun handleGesture(event: MotionEvent): Boolean {
        // Never steal touches aimed at the reply field / send control.
        if (expanded && touchOnReplyChrome(event)) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> {
                onDismiss()
                return true
            }
            MotionEvent.ACTION_DOWN -> {
                touchStartY = event.rawY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.rawY - touchStartY
                if (!dragging && kotlin.math.abs(dy) > dp(8)) dragging = true
            }
            MotionEvent.ACTION_UP -> {
                val dy = event.rawY - touchStartY
                if (dragging) {
                    when {
                        dy > dp(28) && canExpand && !expanded -> {
                            expand(focus = replyAction != null)
                            return true
                        }
                        dy < -dp(24) && expanded -> {
                            collapse()
                            return true
                        }
                        dy < -dp(24) && !expanded -> {
                            onDismiss()
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    private fun touchOnReplyChrome(event: MotionEvent): Boolean {
        val row = replyRow ?: return false
        if (row.visibility != VISIBLE) return false
        val loc = IntArray(2)
        row.getLocationOnScreen(loc)
        val x = event.rawX
        val y = event.rawY
        return x >= loc[0] && x <= loc[0] + row.width &&
            y >= loc[1] && y <= loc[1] + row.height
    }

    fun expand(focus: Boolean) {
        if (expanded || !canExpand) return
        animateExpansion(expand = true)
        expanded = true
        bodyView?.apply {
            text = expandedText ?: compactText
            maxLines = if (replyAction != null) 4 else 8
        }
        actionsRow.visibility = if (actions.isEmpty()) GONE else VISIBLE
        replyRow?.visibility = VISIBLE
        updateHandleMark()
        onExpandedChanged(true)
        if (focus && replyAction != null) requestReplyFocus()
    }

    fun collapse() {
        if (!expanded) return
        animateExpansion(expand = false)
        expanded = false
        hideKeyboard()
        replyField?.clearFocus()
        bodyView?.apply {
            text = compactText
            maxLines = 2
        }
        actionsRow.visibility = GONE
        replyRow?.visibility = GONE
        updateHandleMark()
        onExpandedChanged(false)
    }

    private fun animateExpansion(expand: Boolean) {
        val duration = 220L
        TransitionManager.beginDelayedTransition(this, TransitionSet().apply {
            addTransition(ChangeBounds())
            addTransition(Fade().apply {
                replyRow?.let(::addTarget)
                addTarget(actionsRow)
            })
            setDuration(duration)
            setInterpolator(MetroMotion.ToastSlide)
        })
        chevron.animate().rotation(if (expand) 0f else 180f)
            .setDuration(duration).setInterpolator(MetroMotion.ToastSlide).start()
    }

    fun requestReplyFocus() {
        val field = replyField ?: return
        if (!expanded) expand(focus = false)
        onReplyRequested()
        val generation = ++focusRequestGeneration
        // Window flags update in onExpandedChanged; wait a couple frames before IME.
        field.post {
            field.post {
                if (generation != focusRequestGeneration || !isAttachedToWindow) return@post
                field.requestFocus()
                context.getSystemService(InputMethodManager::class.java)
                    .showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    fun releaseInput() {
        focusRequestGeneration++
        val field = replyField
        field?.clearFocus()
        clearFocus()
        val token = field?.windowToken ?: windowToken ?: return
        context.getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(token, 0)
    }

    private fun hideKeyboard() = releaseInput()

    private fun submit() {
        val action = replyAction ?: return
        val text = replyField?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            requestReplyFocus()
            return
        }
        releaseInput()
        if (NotificationReply.send(context, action, text)) onActionCompleted()
    }

    fun setAccentColor(color: Int) {
        accent = Color.rgb(Color.red(color), Color.green(color), Color.blue(color))
        applyAccent(accent)
    }

    private fun applyAccent(color: Int) {
        val foreground = contrastColor(color)
        setBackgroundColor(color)
        titleView.setTextColor(foreground)
        bodyView?.setTextColor(foreground)
        iconView.setColorFilter(foreground)
        sendView?.setColorFilter(foreground)

        val stripColor = ColorUtils.blendARGB(color, Color.BLACK, 0.28f)
        chevron.setColorFilter(contrastColor(stripColor))
        handleStrip.setBackgroundColor(stripColor)
        for (index in 0 until actionsRow.childCount) {
            val button = actionsRow.getChildAt(index) as TextView
            button.setBackgroundColor(stripColor)
            button.setTextColor(contrastColor(stripColor))
        }
    }

    private fun contrastColor(background: Int) =
        if (Color.luminance(background) > 0.179f) Color.BLACK else Color.WHITE

    private fun updateHandleMark() {
        val expandable = expanded || canExpand
        chevron.visibility = if (expandable) VISIBLE else INVISIBLE
        handleStrip.isClickable = expandable
        handleStrip.contentDescription = when {
            expanded -> "Collapse notification"
            expandable -> "Expand notification"
            else -> null
        }
    }

    private fun dp(value: Int) = (value * density).toInt()

    companion object {
        private fun messageText(notification: StatusBarNotification): String? {
            val extras = notification.notification.extras
            return listOf(Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)
                .firstNotNullOfOrNull { key ->
                    extras.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }
                }
                ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                    ?.joinToString("\n")?.takeIf { it.isNotBlank() }
        }
    }
}
