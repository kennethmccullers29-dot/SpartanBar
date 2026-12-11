package com.ken1dot.spartanbar

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.BitmapDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.telephony.SignalStrength
import android.telephony.PhoneStateListener
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.accessibility.AccessibilityEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.Executors

/** Experiment: false = native TaskSnapshot previews only (no full-display screenshot previews). */
private const val SCREENSHOT_TASK_PREVIEWS = false

class MetroAccessibilityService : AccessibilityService() {
    companion object {
        const val ACTION_UPDATE = "com.ken1dot.spartanbar.UPDATE"
        const val ACTION_DEBUG_CALL_STRIP = "com.ken1dot.spartanbar.DEBUG_CALL_STRIP"
        private const val LOCK_SCREEN_PACKAGE = "com.ken1dot.spartanlock"
        private val TRANSIENT_PACKAGES = setOf("com.sec.android.app.launcher", "com.android.launcher3",
        "com.google.android.apps.nexuslauncher", "com.samsung.android.app.cocktailbarservice",
        "com.samsung.android.honeyboard", "com.google.android.inputmethod.latin")
    private val LAUNCHER_ACCENT_URI =
            Uri.parse("content://com.ken1dot.spartanlauncher.accent/color")
        private val DEFAULT_ACCENT = Color.rgb(0, 120, 215)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val accentExecutor = Executors.newSingleThreadExecutor()
    private lateinit var windowManager: WindowManager
    private var bar: MetroBarView? = null
    private var navigationBar: MetroNavigationBarView? = null
    private var appSwitcherView: AppSwitcherView? = null
    private var recentTasksJson: String? = null
    private var cachedRecentTasks = emptyList<RecentAppTask>()
    private val taskPreviews = LinkedHashMap<String, Bitmap>(12, 0.75f, true)
    private val previewCaptureAt = mutableMapOf<String, Long>()
    private var captureController: ActionCenterCaptureController? = null
    private var actionCenter: ActionCenterView? = null
    private var actionCenterVisible = false
    private var pullingActionCenter = false
    private var notificationToast: MetroNotificationToastView? = null
    private var liveActivity: MetroLiveActivity? = null
    private var volumeMusic: MetroLiveActivity? = null
    private var toastTimeout: Runnable? = null
    private var accentColor = DEFAULT_ACCENT
    /** SpartanLauncher's Classic (WP8.1) style; refreshed with the accent so opening the switcher stays instant. */
    private var classicStyle = false
    private var lastToastContent: String? = null
    private var lastToastAt = 0L
    private var lockScreenVisible = false
    private var glanceScreenVisible = false
    private var fullscreenHidden = false
    private var appRequestsFullscreen = false
    private var fullscreenCheckPending = false
    private var fullscreenConfigurationGeneration = 0
    private var callStrip: CallStripView? = null
    private var activeCall: MetroLiveActivity? = null
    private var debugCall: CallStripData? = null
    /** Call notifications posted before this are treated as ended (stale). */
    private var callEndedAt = 0L
    private var notInCallTicks = 0
    private val callEndedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            android.util.Log.d("SpartanBarCall", "CALL_ENDED from phone")
            markCallEnded()
        }
    }

    private fun markCallEnded() {
        callEndedAt = System.currentTimeMillis()
        notInCallTicks = 0
        activeCall = null
        updateCallStrip()
    }

    /** Sanity check once a second: strip up but audio no longer in a call for 5s -> stale. */
    private fun checkCallStale() {
        if (activeCall == null || debugCall != null) { notInCallTicks = 0; return }
        val mode = (getSystemService(AUDIO_SERVICE) as? android.media.AudioManager)?.mode
        val inCall = mode == android.media.AudioManager.MODE_IN_CALL ||
            mode == android.media.AudioManager.MODE_IN_COMMUNICATION ||
            mode == android.media.AudioManager.MODE_RINGTONE ||
            (Build.VERSION.SDK_INT >= 33 && mode == android.media.AudioManager.MODE_CALL_SCREENING)
        notInCallTicks = if (inCall) 0 else notInCallTicks + 1
        if (notInCallTicks >= 5) {
            android.util.Log.d("SpartanBarCall", "audio mode $mode for 5s, hiding stale call strip")
            markCallEnded()
        }
    }
    private val clearDebugCall = Runnable { debugCall = null; updateCallStrip() }
    private val debugCallReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // --es left "Song - Artist" --es right "Spotify" previews the live-activity strip.
            debugCall = if (intent.getBooleanExtra("show", true)) CallStripData(
                left = intent.getStringExtra("left"),
                right = intent.getStringExtra("right"),
                name = intent.getStringExtra("name").orEmpty(),
                startedAtMillis = System.currentTimeMillis() - intent.getIntExtra("seconds", 38) * 1000L,
                held = intent.getBooleanExtra("held", false),
                carrier = intent.getStringExtra("carrier").orEmpty(),
            ) else null
            // Debug preview never lingers: auto-clears after 20s.
            mediaHandler.removeCallbacks(clearDebugCall)
            if (debugCall != null) mediaHandler.postDelayed(clearDebugCall, 20_000L)
            updateCallStrip()
        }
    }
    private var foregroundPackage: String? = null
    private var cachedHomePackage: String? = null
    private var homePackageCached = false
    private var colorGeneration = 0
    private fun isVideoApp() = foregroundPackage?.let {
        it == "com.google.android.youtube" || it == "com.google.android.youtube.tv" ||
            it.contains("youtube", ignoreCase = true)
    } == true
    private var statusBarHeightPx = 0
    private var sampleInFlight = false
    private var lastSampleAt = 0L
    private var sampleBurstUntil = 0L
    private var matchedAppColor: Int? = null
    private var scrollingUntil = 0L
    private val colorFilter = StatusBarColorFilter()
    private val sampleColor = Runnable { captureStatusBarColor() }
    /** App whose content the transparent bar's icon colour was last sampled from. */
    private var iconsSampledFor: String? = null
    private val refresh = object : Runnable {
        override fun run() {
            restoreOverlayVisibility()
            bar?.invalidate()
            if (activeCall == null && debugCall == null && liveActivity != null) updateCallStrip()
            else callStrip?.invalidate()
            checkCallStale()
            checkForegroundFullscreen()
            actionCenter?.tickNowPlaying()
            handler.postDelayed(this, 1000)
        }
    }
    private val updateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            updateBar()
            if (navigationColorMode() == "accent") requestAccentRefresh()
            handler.removeCallbacks(refresh)
            if (bar != null) handler.post(refresh)
            colorGeneration++
            scheduleColorSample()
        }
    }

    private fun keyguardLocked(): Boolean = try {
        getSystemService(KeyguardManager::class.java).isKeyguardLocked
    } catch (_: Exception) { false }

    // Re-evaluate the music/live strip when the screen locks or unlocks so it never shows on the lock screen.
    private val keyguardReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (keyguardLocked() || intent?.action == Intent.ACTION_SCREEN_OFF) {
                removeAppSwitcherImmediately()
                captureController?.releaseFocus()
                hideVolumePanel()
            }
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                setGlanceScreenVisible(false)
                updateNavigationBar()
            }
            updateCallStrip()
            handler.postDelayed({ updateCallStrip() }, 600L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        ContextCompat.registerReceiver(this, keyguardReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        ContextCompat.registerReceiver(
            this, updateReceiver, IntentFilter(ACTION_UPDATE), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        AppSwitcherView.preloadLauncherWallpaper(this)
        updateBar()
        handler.removeCallbacks(refresh)
        if (bar != null) {
            handler.post(refresh)
            checkForegroundFullscreen()
        }
        scheduleColorSample()
        // Sent by Spartan Phone the moment a call ends (only hides the strip, so no permission needed).
        ContextCompat.registerReceiver(this, callEndedReceiver,
            IntentFilter("com.example.spartanphone.CALL_ENDED"), ContextCompat.RECEIVER_EXPORTED)
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            // adb shell am broadcast -a com.ken1dot.spartanbar.DEBUG_CALL_STRIP [--es name X --ei seconds N --ez held true --ez show false]
            ContextCompat.registerReceiver(this, debugCallReceiver,
                IntentFilter(ACTION_DEBUG_CALL_STRIP), ContextCompat.RECEIVER_EXPORTED)
            // adb shell am broadcast -a com.ken1dot.spartanbar.DEBUG_SWITCHER [--ez classic true]
            // Opens the switcher with a few launchable apps standing in for recents (no Shizuku needed).
            ContextCompat.registerReceiver(this, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    classicStyle = intent.getBooleanExtra("classic", classicStyle)
                    val apps = packageManager.queryIntentActivities(
                        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0).take(4)
                    debugRecentTasks = apps.mapIndexed { i, info ->
                        RecentAppTask(9000 + i, 9000 + i, info.activityInfo.packageName, info.activityInfo.name,
                            info.loadLabel(packageManager).toString(), info.loadIcon(packageManager), false, null)
                    }
                    removeAppSwitcherImmediately()
                    openAppSwitcher()
                }
            }, IntentFilter("com.ken1dot.spartanbar.DEBUG_SWITCHER"), ContextCompat.RECEIVER_EXPORTED)
        }
    }
    private var debugRecentTasks: List<RecentAppTask>? = null

    /** W10M in-call status bar: accent top row (MetroBarView call mode) + CallStripView row. */
    private fun updateCallStrip() {
        val currentBar = bar
        val call = activeCall
        val callPackage = call?.notification?.packageName
        val activity = liveActivity?.takeIf { call == null }
        val ownerPackage = callPackage ?: activity?.notification?.packageName
        val data = debugCall ?: call?.let {
            val detail = it.detail
            CallStripData(
                name = it.title,
                startedAtMillis = it.startedAtMillis,
                held = detail.equals("On hold", ignoreCase = true),
                carrier = it.notification.notification.extras
                    .getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString().orEmpty(),
            )
        } ?: activity?.let { activityStripData(it) }
        val onCallScreen = debugCall == null && ownerPackage != null && foregroundPackage == ownerPackage
        val canShow = currentBar != null && !onCallScreen && !lockScreenVisible &&
            !(activity != null && call == null && keyguardLocked()) && !actionCenterVisible &&
            notificationToast == null && volumePanel == null &&
            !fullscreenHidden
        if (!canShow || data == null) {
            currentBar?.setCallAccent(null)
            callStrip?.let { strip -> try { windowManager.removeView(strip) } catch (_: Exception) { } }
            callStrip = null
            StatusBarBridgeState.setInset(this,
                if (currentBar != null && !fullscreenHidden) statusBarHeightPx else 0)
            return
        }
        StatusBarBridgeState.setInset(this, statusBarHeightPx + callRowHeight())
        currentBar?.setCallAccent(accentColor)
        val strip = callStrip ?: CallStripView(this) {
            val target = activeCall ?: liveActivity
            if (target != null) NotificationAccessService.openNotification(this, target.notification)
        }.also { view ->
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                callRowHeight(),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP
                y = statusBarHeightPx
                if (Build.VERSION.SDK_INT >= 28) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            try { windowManager.addView(view, params); callStrip = view } catch (_: Exception) { }
        }
        strip.accent = accentColor
        strip.data = data
    }

    /** Second-row text for a live activity, W10M call-strip style. */
    private fun activityStripData(a: MetroLiveActivity): CallStripData {
        val appName = try {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(a.notification.packageName, 0)).toString()
        } catch (_: Exception) { "" }
        val left = when (a.kind) {
            MetroLiveActivity.Kind.MUSIC ->
                listOf(a.title, a.detail).filter { it.isNotBlank() }.joinToString(" - ")
            MetroLiveActivity.Kind.TIMER -> a.compactText() + "  Timer"
            MetroLiveActivity.Kind.STOPWATCH -> a.compactText() + "  Stopwatch"
            MetroLiveActivity.Kind.ALARM -> "Alarm  " + a.compactText()
            MetroLiveActivity.Kind.CALL -> a.title
        }
        return CallStripData(name = "", startedAtMillis = null, held = false, carrier = "",
            left = left, right = appName)
    }

    /** W10M strip = 0.157 x screen width in total (measured on a Lumia 650 frame); this is the part below the normal bar. */
    private fun callRowHeight(): Int {
        val w = resources.displayMetrics.widthPixels
        return ((w * 0.157f).toInt() - statusBarHeightPx).coerceAtLeast((26 * resources.displayMetrics.density).toInt())
    }

    /** Density the overlays were built with; a change means they must be rebuilt. */
    private var builtDensityDpi = 0

    private fun updateBar() {
        val enabled = getSharedPreferences("status_bar", MODE_PRIVATE).getBoolean("enabled", true)
        if (!enabled) {
            removeBar()
            return
        }
        if (glanceScreenVisible) {
            restoreOverlayVisibility()
            updateNavigationBar()
            return
        }
        if (bar != null) {
            restoreOverlayVisibility()
            bar?.refreshSignalAccess()
            bar?.setBatteryPercentageVisible(getSharedPreferences("status_bar", MODE_PRIVATE)
                .getBoolean("show_battery_percentage", true))
            updateNavigationBar()
            return
        }

        val fallbackHeight = (24 * resources.displayMetrics.density).toInt()
        val statusBarHeight = if (Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
                .takeIf { it > 0 } ?: fallbackHeight
        } else {
            resources.getIdentifier("status_bar_height", "dimen", "android")
                .takeIf { it != 0 }?.let { resources.getDimensionPixelSize(it) } ?: fallbackHeight
        }
        statusBarHeightPx = statusBarHeight
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            statusBarHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        bar = MetroBarView(this, { distance, released -> handlePull(distance, released) },
            ::showLowBattery).apply {
            setLockScreenMode(lockScreenVisible)
            setBatteryPercentageVisible(getSharedPreferences("status_bar", MODE_PRIVATE)
                .getBoolean("show_battery_percentage", true))
        }

        windowManager.addView(bar, params)
        builtDensityDpi = resources.configuration.densityDpi
        StatusBarBridgeState.setActive(this, true)
        attachActionCenterCapture()
        showActionCenter()
        updateNavigationBar()
        handler.post(refresh)
        scheduleColorSample()
    }

    private fun removeBar() {
        StatusBarBridgeState.setActive(this, false)
        NotificationAccessService.onChanged = null
        NotificationAccessService.onPosted = null
        dismissNotificationToast(false)
        liveActivity = null
        volumeMusic = null
        hideVolumePanel()
        captureController?.close()
        captureController = null
        actionCenter?.let { windowManager.removeView(it) }
        actionCenter = null
        navigationBar?.let { windowManager.removeView(it) }
        navigationBar = null
        removeAppSwitcherImmediately()
        clearTaskPreviews()
        val barPrefs = getSharedPreferences("shizuku", MODE_PRIVATE)
        val statusIconsHidden = barPrefs.getBoolean("system_bar_hidden", false) &&
            barPrefs.getString("system_bar_mode", "immersive") == "icons"
        if (ShizukuBridge.available()) ShizukuBridge.run(this, "statusbar_flags",
            if (statusIconsHidden) "system-icons" else "") { }
        actionCenterVisible = false
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(sampleColor)
        fullscreenHidden = false
        appRequestsFullscreen = false
        fullscreenCheckPending = false
        bar?.let { windowManager.removeView(it) }
        bar = null
    }

    private fun handlePull(distancePx: Float, released: Boolean, velocityPxPerSecond: Float = 0f) {
        if (bar == null || fullscreenHidden) return
        if (distancePx > 0f && !actionCenterVisible) {
            pullingActionCenter = true
            dismissNotificationToast(false)
            requestAccentRefresh()
            actionCenterVisible = true
            updateCallStrip()
            colorGeneration++
            handler.removeCallbacks(sampleColor)
            bar?.setAppIconBrightness(null)
            bar?.setBarColor(Color.BLACK)
        }
        if (!pullingActionCenter) return
        actionCenter?.setDragDistance(distancePx)
        if (released) {
            pullingActionCenter = false
            val panel = actionCenter ?: return
            val open = distancePx >= 24f * resources.displayMetrics.density
            if (open) {
                val params = panel.layoutParams as WindowManager.LayoutParams
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                windowManager.updateViewLayout(panel, params)
            }
            panel.settle(open, velocityPxPerSecond) { if (!open) closeActionCenter() }
        }
    }

    private fun handleCapturedPull(distancePx: Float, released: Boolean, velocityPxPerSecond: Float) =
        handlePull(distancePx, released, velocityPxPerSecond)

    private fun attachActionCenterCapture() {
        if (bar == null || captureController != null) return
        val density = resources.displayMetrics.density
        val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val resourceHeight = if (resourceId != 0) resources.getDimensionPixelSize(resourceId) else 0
        val inset = if (Build.VERSION.SDK_INT >= 30) windowManager.currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top else 0
        val cutoutTop = if (Build.VERSION.SDK_INT >= 28)
            bar?.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0 else 0
        val nativeHeight = NativeBarGeometry.height(
            inset, resourceHeight, cutoutTop, (24 * density).toInt())
        captureController = ActionCenterCaptureController(
            service = this,
            canCapture = { bar != null && notificationToast == null && !fullscreenHidden && !keyguardLocked() },
            onDrag = ::handleCapturedPull
        ).also { it.attach(nativeHeight) }
    }

    private fun actionCenterHeight(): Int = if (Build.VERSION.SDK_INT >= 30) {
        val metrics = windowManager.currentWindowMetrics
        val navigation = metrics.windowInsets
            .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars())
        (metrics.bounds.height() - statusBarHeightPx - navigation.bottom).coerceAtLeast(1)
    } else (resources.displayMetrics.heightPixels - statusBarHeightPx).coerceAtLeast(1)

    private fun updateNavigationBar() {
        val enabled = getSharedPreferences("status_bar", MODE_PRIVATE)
            .getBoolean("windows_navigation_bar", true)
        val buttonNavigation = android.provider.Settings.Secure.getInt(
            contentResolver, "navigation_mode", -1) == 0
        val height = if (Build.VERSION.SDK_INT >= 30)
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars()).bottom
        else resources.getIdentifier("navigation_bar_height", "dimen", "android")
            .takeIf { it != 0 }?.let { resources.getDimensionPixelSize(it) } ?: 0
        val hideNativeButtons = enabled && buttonNavigation && height > 0
        val shizukuPrefs = getSharedPreferences("shizuku", MODE_PRIVATE)
        val flags = buildList {
            if (shizukuPrefs.getBoolean("system_bar_hidden", false) &&
                shizukuPrefs.getString("system_bar_mode", "immersive") == "icons")
                add("system-icons")
            if (hideNativeButtons) addAll(listOf("home", "recents", "back", "search"))
        }.joinToString(",")
        if (ShizukuBridge.available())
            ShizukuBridge.run(this, "statusbar_flags", flags) { }
        if (!hideNativeButtons || bar == null || glanceScreenVisible) {
            navigationBar?.let { windowManager.removeView(it) }
            navigationBar = null
            return
        }
        navigationBar?.let { view ->
            view.setLockScreenMode(lockScreenVisible)
            view.setBarBackground(navigationBackground())
            val params = view.layoutParams as WindowManager.LayoutParams
            if (params.height != height) {
                params.height = height
                windowManager.updateViewLayout(view, params)
            }
            return
        }
        val view = MetroNavigationBarView(this,
            onBack = { if (appSwitcherView != null) closeAppSwitcher() else performGlobalAction(GLOBAL_ACTION_BACK) },
            onHome = {
                if (lockScreenVisible) {
                    try {
                        startActivity(Intent().setClassName("com.ken1dot.spartanlock",
                            "com.ken1dot.spartanlock.MainActivity")
                            .setAction("com.ken1dot.spartanlock.ACTION_NAVBAR_HOME")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    } catch (_: ActivityNotFoundException) {
                        android.widget.Toast.makeText(this, "SpartanLock is unavailable",
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                } else if (appSwitcherView != null) {
                    closeAppSwitcher()
                } else {
                    closeAppSwitcher { performGlobalAction(GLOBAL_ACTION_HOME) }
                }
            },
            onSearch = {
                closeAppSwitcher {
                    try {
                        startActivity(Intent(android.app.SearchManager.INTENT_ACTION_GLOBAL_SEARCH)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: ActivityNotFoundException) {
                        android.widget.Toast.makeText(this, "System search is unavailable",
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onCamera = {
                try {
                    startActivity(Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: ActivityNotFoundException) {
                    android.widget.Toast.makeText(this, "Camera is unavailable",
                        android.widget.Toast.LENGTH_SHORT).show()
                }
            },
            onBackLongPress = ::openAppSwitcher
            ).also {
                it.setLockScreenMode(lockScreenVisible)
                it.setBarBackground(navigationBackground())
            }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        try {
            windowManager.addView(view, params)
            navigationBar = view
        } catch (_: WindowManager.BadTokenException) { }
    }

    private fun openAppSwitcher() {
        if (lockScreenVisible || keyguardLocked() || appSwitcherView != null || bar == null) return
        closeActionCenter()
        hideVolumePanel()
        dismissNotificationToast(false)
        colorGeneration++
        handler.removeCallbacks(sampleColor)
        bar?.setAppIconBrightness(false)
        bar?.setBarColor(Color.TRANSPARENT)
        val classic = classicStyle
        if (classic) bar?.setBarColor(accentColor)
        else bar?.setSwitcherWallpaper(null, actionCenterHeight() + statusBarHeightPx)
        val view = AppSwitcherView(this,
            onSelect = { task ->
                if (task.home) {
                    closeAppSwitcher()
                } else ShizukuBridge.run(this, "move_task", "${task.taskId},${task.rootTaskId}") { result ->
                    handler.post {
                        if (result == "OK") closeAppSwitcher()
                        else android.widget.Toast.makeText(this, result,
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onCloseTask = { task, onComplete ->
                ShizukuBridge.run(this, "remove_task", "${task.taskId},${task.rootTaskId}") { result ->
                    handler.post {
                        if (result == "OK") {
                            cachedRecentTasks = cachedRecentTasks.filterNot { it.taskId == task.taskId }
                            onComplete(true)
                        }
                        else {
                            android.widget.Toast.makeText(this, result,
                                android.widget.Toast.LENGTH_SHORT).show()
                            onComplete(false)
                        }
                    }
                }
            },
            onCloseSwitcher = ::closeAppSwitcher,
            onOpenSystemRecents = {
                closeAppSwitcher { performGlobalAction(GLOBAL_ACTION_RECENTS) }
            },
            onWallpaperLoaded = { bitmap ->
                bar?.setSwitcherWallpaper(bitmap, actionCenterHeight() + statusBarHeightPx)
            },
            accentColor = accentColor,
            classic = classic
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            actionCenterHeight(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            y = statusBarHeightPx
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        try {
            windowManager.addView(view, params)
            appSwitcherView = view
            updateCallStrip()
            requestAccentRefresh()
            val debugTasks = debugRecentTasks.also { debugRecentTasks = null }
            if (debugTasks != null) view.setTasks(debugTasks)
            else if (cachedRecentTasks.isNotEmpty()) view.setTasks(cachedRecentTasks)
            view.animateIn()
            if (debugTasks == null) refreshRecentTasks(view)
        } catch (_: WindowManager.BadTokenException) { }
    }

    private fun closeAppSwitcher() = closeAppSwitcher(null)

    private fun closeAppSwitcher(afterClose: (() -> Unit)?) {
        val view = appSwitcherView ?: run { afterClose?.invoke(); return }
        appSwitcherView = null
        view.animateOut {
            try { windowManager.removeView(view) } catch (_: Exception) { }
            bar?.clearSwitcherWallpaper()
            updateCallStrip()
            scheduleColorSample()
            afterClose?.invoke()
        }
    }

    private fun removeAppSwitcherImmediately() {
        val view = appSwitcherView ?: return
        appSwitcherView = null
        view.animate().cancel()
        try { windowManager.removeView(view) } catch (_: Exception) { }
        bar?.clearSwitcherWallpaper()
        scheduleColorSample()
    }

    private fun refreshRecentTasks(view: AppSwitcherView, attempt: Int = 0) {
        if (!ShizukuBridge.available()) {
            retryRecentTasks(view, attempt)
            return
        }
        ShizukuBridge.run(this, "recent_tasks") { result ->
            handler.post {
                if (appSwitcherView !== view) return@post
                if (!result.startsWith("[")) {
                    retryRecentTasks(view, attempt)
                    return@post
                }
                recentTasksJson = result
                val previewCache = taskPreviews.toMap()
                Thread({
                    val tasks = buildRecentTaskCards(result, previewCache)
                    handler.post {
                        if (appSwitcherView !== view) return@post
                        cachedRecentTasks = tasks
                        view.setTasks(tasks)
                        // Native task snapshots only, keyed by task id. Drop cache entries for tasks that are gone
                        // (no recycle: a card may still be drawing them; GC reclaims them).
                        val liveKeys = tasks.map { previewKey(it.taskId) }.toSet()
                        taskPreviews.keys.retainAll(liveKeys)
                        val previewTasks = tasks.filterNot { it.home }.take(8)
                        // Recent #0 is the app you opened the switcher from (unless that was Start).
                        val liveTaskId = tasks.firstOrNull()?.takeUnless { it.home }?.taskId
                        ShizukuBridge.captureTaskSnapshots(this, previewTasks.map { it.taskId }, liveTaskId) { previews ->
                            if (appSwitcherView !== view) return@captureTaskSnapshots
                            previewTasks.forEach { task ->
                                val preview = previews[task.taskId] ?: return@forEach
                                taskPreviews[previewKey(task.taskId)] = preview
                                view.setTaskPreview(task.taskId, preview)
                            }
                            while (taskPreviews.size > 12) taskPreviews.remove(taskPreviews.keys.first())
                            cachedRecentTasks = cachedRecentTasks.map { task ->
                                task.copy(preview = taskPreviews[previewKey(task.taskId)] ?: task.preview)
                            }
                        }
                    }
                }, "spartanbar-recent-tasks").start()
            }
        }
    }

    private fun retryRecentTasks(view: AppSwitcherView, attempt: Int) {
        if (attempt >= 4) {
            view.showUnavailable()
            return
        }
        handler.postDelayed({
            if (appSwitcherView === view) refreshRecentTasks(view, attempt + 1)
        }, 500L)
    }

    /** Icons resolved through binder/provider calls are cached so reopening the switcher stays cheap. */
    private val recentIconCache = android.util.LruCache<String, Drawable>(48)

    private fun buildRecentTaskCards(
        json: String,
        previews: Map<String, Bitmap> = taskPreviews
    ): List<RecentAppTask> = try {
        val tasks = org.json.JSONArray(json)
        (0 until tasks.length()).mapNotNull { index ->
            runCatching {
                val task = tasks.getJSONObject(index)
                val packageName = task.getString("packageName")
                val app = packageManager.getApplicationInfo(packageName, 0)
                val activityName = task.optString("activityName").takeIf { it.isNotBlank() }
                RecentAppTask(
                    taskId = task.getInt("taskId"),
                    rootTaskId = task.getInt("rootTaskId"),
                    packageName = packageName,
                    activityName = activityName,
                    label = if (packageName == "com.ken1dot.spartanlauncher") "Start"
                        else packageManager.getApplicationLabel(app).toString(),
                    icon = (recentIconCache.get("$packageName/$activityName")
                        ?: (activityName?.let { launcherIcon(packageName, it) }
                        ?: (activityName?.let { name ->
                            runCatching { packageManager.getActivityIcon(android.content.ComponentName(packageName, name)) }
                                .getOrNull()
                        } ?: packageManager.getApplicationIcon(app)))
                            .also { recentIconCache.put("$packageName/$activityName", it) })
                        .let { it.constantState?.newDrawable(resources)?.mutate() ?: it },
                    home = task.optBoolean("home"),
                    preview = previews[previewKey(task.getInt("taskId"))]
                )
            }.getOrNull()
        }
    } catch (_: Exception) { emptyList() }

    private fun launcherIcon(packageName: String, activityName: String): Drawable? = runCatching {
        contentResolver.query(Uri.parse("content://com.ken1dot.spartanlauncher.accent/app-icon"),
            arrayOf("icon"), null, arrayOf(packageName, activityName), null)?.use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) null
            else cursor.getBlob(0)?.let { bytes ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { BitmapDrawable(resources, it) }
            }
        }
    }.getOrNull()

    private fun previewKey(taskId: Int) = "task:$taskId"

    private fun scheduleTaskPreview(packageName: String) {
        // Switcher previews now come only from native task snapshots; full-screen screenshot polling is off.
        if (!SCREENSHOT_TASK_PREVIEWS) return
        if (Build.VERSION.SDK_INT < 30 || packageName == this.packageName ||
            packageName == "com.android.systemui" || keyguardLocked()) return
        listOf(1500L, 3000L).forEach { delay -> handler.postDelayed({
            if (foregroundPackage == packageName && appSwitcherView == null && !keyguardLocked())
                captureTaskPreview(packageName)
        }, delay) }
    }

    /** Visible on-screen rect of one of our overlay windows, or null when it is hidden/detached. */
    private fun overlayRect(view: View?): android.graphics.Rect? {
        val v = view?.takeIf { it.isAttachedToWindow && it.isShown && it.alpha > 0.01f && it.width > 0 && it.height > 0 }
            ?: return null
        val pos = IntArray(2)
        v.getLocationOnScreen(pos)
        return android.graphics.Rect(pos[0], pos[1], pos[0] + v.width, pos[1] + v.height)
    }

    /**
     * Full-display screenshots include SpartanBar's status bar/navbar overlays and any visible system bars.
     * Crop exactly those edges, measured right now, mapped into screenshot pixels.
     */
    private fun cropScreenshotChrome(shot: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT < 30) return shot
        val metrics = windowManager.currentWindowMetrics
        val bounds = metrics.bounds
        if (bounds.width() <= 0 || bounds.height() <= 0) return shot
        val system = metrics.windowInsets.getInsets(
            android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.navigationBars())
        var left = system.left; var top = system.top; var right = system.right; var bottom = system.bottom
        overlayRect(bar)?.let { if (it.top <= bounds.top) top = maxOf(top, it.bottom - bounds.top) }
        overlayRect(navigationBar)?.let { if (it.bottom >= bounds.bottom) bottom = maxOf(bottom, bounds.bottom - it.top) }
        val sx = shot.width.toFloat() / bounds.width()
        val sy = shot.height.toFloat() / bounds.height()
        return PreviewCrop.crop(shot, (left * sx).toInt(), (top * sy).toInt(),
            (right * sx).toInt(), (bottom * sy).toInt())
    }

    private fun captureTaskPreview(packageName: String) {
        if (Build.VERSION.SDK_INT < 30 || keyguardLocked()) return
        val now = SystemClock.uptimeMillis()
        if (now - (previewCaptureAt[packageName] ?: 0L) < 1_000L) return
        previewCaptureAt[packageName] = now
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val hardwareBuffer = screenshot.hardwareBuffer
                    val hardwareBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                    val fullBitmap = try { hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false) }
                    finally {
                        hardwareBitmap?.recycle()
                        hardwareBuffer.close()
                    } ?: return
                    val bitmap = cropScreenshotChrome(fullBitmap)
                    if (bitmap !== fullBitmap) fullBitmap.recycle()
                    val scale = minOf(1f, 720f / bitmap.width)
                    val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
                    val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
                    val preview = Bitmap.createScaledBitmap(bitmap, width, height, true)
                    if (preview !== bitmap) bitmap.recycle()
                    if (foregroundPackage != packageName || appSwitcherView != null || keyguardLocked()) {
                        preview.recycle()
                        return
                    }
                    taskPreviews.remove(packageName)
                    taskPreviews[packageName] = preview
                    while (taskPreviews.size > 8) {
                        val oldest = taskPreviews.entries.iterator().next()
                        taskPreviews.remove(oldest.key)
                    }
                }

                override fun onFailure(errorCode: Int) = Unit
            })
    }

    private fun clearTaskPreviews() {
        // Previews may still be shown by cards; let GC reclaim them.
        taskPreviews.clear()
        cachedRecentTasks = emptyList()
        recentIconCache.evictAll()
        previewCaptureAt.clear()
        recentTasksJson = null
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (bar == null) return
        if (newConfig.densityDpi != builtDensityDpi) {
            // Screen resolution or zoom changed: the views keep the density they were built with,
            // so rebuild them instead of only resizing their windows.
            callStrip?.let { try { windowManager.removeView(it) } catch (_: Exception) { } }
            callStrip = null
            removeBar()
            updateBar()
            updateCallStrip()
            return
        }
        fullscreenConfigurationGeneration++
        appRequestsFullscreen = false
        statusBarHeightPx = if (Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
                .coerceAtLeast((24 * resources.displayMetrics.density).toInt())
        } else (24 * resources.displayMetrics.density).toInt()
        bar?.let {
            val params = it.layoutParams as WindowManager.LayoutParams
            params.height = statusBarHeightPx
            windowManager.updateViewLayout(it, params)
        }
        notificationToast?.let { toast ->
            val params = toast.layoutParams as WindowManager.LayoutParams
            params.y = statusBarHeightPx
            windowManager.updateViewLayout(toast, params)
        }
        actionCenter?.let {
            val params = it.layoutParams as WindowManager.LayoutParams
            params.y = statusBarHeightPx
            params.height = actionCenterHeight()
            windowManager.updateViewLayout(it, params)
        }
        appSwitcherView?.let {
            val params = it.layoutParams as WindowManager.LayoutParams
            params.y = statusBarHeightPx
            params.height = actionCenterHeight()
            windowManager.updateViewLayout(it, params)
        }
        updateNavigationBar()
        restoreOverlayVisibility()
        checkForegroundFullscreen()
        captureController?.close()
        captureController = null
        attachActionCenterCapture()
    }

    private fun showActionCenter() {
        if (actionCenter != null || bar == null) return
        val panel = ActionCenterView(this, ::closeActionCenter) { action ->
            closeActionCenter()
            try {
                startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {
                // The setting is unavailable on this device.
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            actionCenterHeight(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP
            y = statusBarHeightPx
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        actionCenter = panel
        windowManager.addView(panel, params)
        requestAccentRefresh()
        NotificationAccessService.onChanged = {
            panel.refreshNotifications()
            updateLiveActivity()
        }
        NotificationAccessService.onPosted = { showNotificationToast(it) }
        updateLiveActivity()
    }

    // Music strip only for local sessions that are actually PLAYING/BUFFERING (not cast/remote,
    // not stale paused notifications). Paused/stopped hides after a short grace period.
    private val mediaHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val mediaControllers = HashMap<android.media.session.MediaSession.Token, android.media.session.MediaController>()
    private val lastPlayingAt = HashMap<android.media.session.MediaSession.Token, Long>()
    private val mediaWatch = object : android.media.session.MediaController.Callback() {
        override fun onPlaybackStateChanged(state: android.media.session.PlaybackState?) { scheduleMediaRecheck() }
        override fun onAudioInfoChanged(info: android.media.session.MediaController.PlaybackInfo) { scheduleMediaRecheck() }
        override fun onSessionDestroyed() { scheduleMediaRecheck() }
    }
    private val mediaRecheck = Runnable { updateLiveActivity() }
    private fun scheduleMediaRecheck() {
        mediaHandler.removeCallbacks(mediaRecheck)
        mediaHandler.post(mediaRecheck)
    }
    private fun musicReallyPlaying(a: MetroLiveActivity): Boolean {
        val token = a.notification.notification.extras.let {
            if (android.os.Build.VERSION.SDK_INT >= 33)
                it.getParcelable(android.app.Notification.EXTRA_MEDIA_SESSION, android.media.session.MediaSession.Token::class.java)
            else @Suppress("DEPRECATION") it.getParcelable(android.app.Notification.EXTRA_MEDIA_SESSION)
        } ?: return false
        val c = mediaControllers.getOrPut(token) {
            try { android.media.session.MediaController(this, token).also { it.registerCallback(mediaWatch, mediaHandler) } }
            catch (_: Exception) { return false }
        }
        val st = c.playbackState?.state
        val playing = (st == android.media.session.PlaybackState.STATE_PLAYING ||
            st == android.media.session.PlaybackState.STATE_BUFFERING) &&
            c.playbackInfo?.playbackType == android.media.session.MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL
        val now = android.os.SystemClock.uptimeMillis()
        if (playing) { lastPlayingAt[token] = now; return true }
        val last = lastPlayingAt[token] ?: return false
        val left = 3000L - (now - last)
        if (left <= 0) { lastPlayingAt.remove(token); return false }
        mediaHandler.postDelayed(mediaRecheck, left + 50)
        return true
    }

    private fun updateLiveActivity() {
        val candidates = NotificationAccessService.instance?.liveActivityNotifications()
            ?.mapNotNull { MetroLiveActivity.from(it, this) }.orEmpty()
        activeCall = candidates.filter {
            it.kind == MetroLiveActivity.Kind.CALL && it.notification.postTime > callEndedAt
        }
            .maxByOrNull { it.notification.postTime }
        // Priority (Kenneth): call > alarm/timer > stopwatch > music, one at a time.
        val selected = candidates.filter { it.kind == MetroLiveActivity.Kind.ALARM }
            .maxByOrNull { it.notification.postTime }
            ?: candidates.filter { it.kind == MetroLiveActivity.Kind.TIMER }
                .minByOrNull { it.endsAtMillis ?: Long.MAX_VALUE }
            ?: candidates.filter { it.kind == MetroLiveActivity.Kind.STOPWATCH }
                .maxByOrNull { it.notification.postTime }
            ?: candidates.filter { it.kind == MetroLiveActivity.Kind.MUSIC && musicReallyPlaying(it) }
                .maxByOrNull { it.notification.postTime }
        liveActivity = selected?.takeUnless { it.kind == MetroLiveActivity.Kind.MUSIC }
        updateCallStrip()
        volumeMusic = selected?.takeIf { it.kind == MetroLiveActivity.Kind.MUSIC }
            ?: candidates.filter { it.kind == MetroLiveActivity.Kind.MUSIC }
                .maxByOrNull { it.notification.postTime }
        actionCenter?.setNowPlaying(volumeMusic, accentColor)
        volumePanel?.setMusic(volumeMusic.takeUnless { lockScreenVisible || keyguardLocked() })
    }

    private fun showLowBattery(percent: Int) {
        val notification = Notification.Builder(this, "battery_alert")
            .setSmallIcon(R.drawable.metro_battery_0)
            .setContentTitle("Battery low")
            .setContentText("$percent% remaining · Connect your charger")
            .setContentIntent(PendingIntent.getActivity(this, 90,
                Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .build()
        val sbn = StatusBarNotification(packageName, packageName, 90, "battery",
            android.os.Process.myUid(), 0, 0, notification,
            android.os.Process.myUserHandle(), System.currentTimeMillis())
        showNotificationToast(sbn, internalAlert = true)
    }

    private fun showNotificationToast(sbn: StatusBarNotification, internalAlert: Boolean = false) {
        // Full-screen apps hide the bar, but banners still drop in (from the top edge); Glance stays quiet.
        if (bar == null || actionCenterVisible || glanceScreenVisible) return
        if (!internalAlert && System.currentTimeMillis() - sbn.postTime > 30_000L) return
        val notification = sbn.notification
        if (MetroLiveActivity.from(sbn, this) != null) return
        if ((!internalAlert && sbn.packageName == packageName) || notification.contentIntent == null ||
            notification.flags and (Notification.FLAG_ONGOING_EVENT or
                Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_GROUP_SUMMARY) != 0) return
        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)
        val message = listOf(Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)
            .firstNotNullOfOrNull { key ->
                extras.getCharSequence(key)?.takeIf { it.isNotBlank() }
            } ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.joinToString("\n")?.takeIf { it.isNotBlank() }
        if (title.isNullOrBlank() && message.isNullOrBlank()) return
        val now = SystemClock.uptimeMillis()
        val toastContent = "${sbn.key}\u0000$title\u0000$message"
        if (lastToastContent == toastContent && now - lastToastAt < 8000L) return
        lastToastContent = toastContent
        lastToastAt = now

        dismissNotificationToast(false)
        requestAccentRefresh()
        val onLockScreen = lockScreenVisible ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val toast = MetroNotificationToastView(this, sbn, !onLockScreen,
            onOpen = {
                if (NotificationAccessService.openNotification(this, sbn)) {
                    NotificationAccessService.instance?.dismissNotifications(arrayOf(sbn.key))
                }
                dismissNotificationToast(true)
            },
            onDismiss = { dismissNotificationToast(true) },
            onActionCompleted = { dismissNotificationToast(animated = true, actionCompleted = true) },
            onExpandedChanged = { expanded ->
                if (expanded) {
                    toastTimeout?.let { handler.removeCallbacks(it) }
                    toastTimeout = null
                } else {
                    notificationToast?.let { current ->
                        val layout = current.layoutParams as WindowManager.LayoutParams
                        layout.flags = layout.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        windowManager.updateViewLayout(current, layout)
                    }
                    restartToastTimeout()
                }
            },
            onReplyRequested = ::enableToastInput
        ).apply { setAccentColor(accentColor) }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP
            y = toastTop()
            setTitle("SpartanBar notification")
            windowAnimations = 0
            if (Build.VERSION.SDK_INT >= 30) fitInsetsTypes = 0
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode =
                if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        toast.alpha = 0f
        notificationToast = toast
        colorGeneration++
        handler.removeCallbacks(sampleColor)
        updateCallStrip()
        try {
            windowManager.addView(toast, params)
        } catch (_: WindowManager.BadTokenException) {
            notificationToast = null
            bar?.setToastBackdrop(null)
            updateCallStrip()
            scheduleColorSample()
            return
        }
        toast.doOnPreDraw {
            if (notificationToast === toast) {
                toast.translationY = -toast.height.toFloat()
                toast.alpha = 1f
                bar?.setToastBackdrop(accentColor)
                toast.animate().translationY(0f).setDuration(MetroMotion.DropdownEnterDuration)
                    .setInterpolator(MetroMotion.Decel).withLayer().start()
            }
        }
        restartToastTimeout()
    }

    /** Below the bar normally; with the bar hidden for a full-screen app, at the top edge, clear of the camera cutout. */
    private fun toastTop(): Int = when {
        !fullscreenHidden -> statusBarHeightPx
        Build.VERSION.SDK_INT >= 30 ->
            windowManager.currentWindowMetrics.windowInsets.displayCutout?.safeInsetTop ?: 0
        else -> 0
    }

    private fun restartToastTimeout() {
        toastTimeout?.let { handler.removeCallbacks(it) }
        val timeout = Runnable { dismissNotificationToast(true) }
        toastTimeout = timeout
        handler.postDelayed(timeout, 4500L)
    }

    private fun enableToastInput() {
        val toast = notificationToast ?: return
        toastTimeout?.let { handler.removeCallbacks(it) }
        toastTimeout = null
        // Accessibility overlays start NOT_FOCUSABLE; reply needs a focusable window + IME.
        // Prefer ADJUST_RESIZE only — STATE_VISIBLE sticks the IME after the overlay is gone.
        val params = toast.layoutParams as WindowManager.LayoutParams
        params.flags = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() and
            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()) or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        @Suppress("DEPRECATION")
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        toast.isFocusable = true
        toast.isFocusableInTouchMode = true
        windowManager.updateViewLayout(toast, params)
    }

    private fun dismissNotificationToast(animated: Boolean, actionCompleted: Boolean = false) {
        toastTimeout?.let { handler.removeCallbacks(it) }
        toastTimeout = null
        val toast = notificationToast ?: return
        notificationToast = null
        toast.releaseInput()
        try {
            val params = toast.layoutParams as WindowManager.LayoutParams
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            toast.isFocusable = false
            toast.isFocusableInTouchMode = false
            if (toast.parent != null) {
                windowManager.updateViewLayout(toast, params)
                // Hide again after the window is no longer focusable so IME detaches cleanly.
                toast.releaseInput()
            }
        } catch (_: RuntimeException) { }
        fun finish() {
            toast.releaseInput()
            if (toast.parent != null) windowManager.removeView(toast)
            if (notificationToast == null) {
                bar?.setToastBackdrop(null)
                scheduleColorSample()
            }
            updateCallStrip()
        }
        toast.animate().cancel()
        if (animated && actionCompleted) {
            toast.pivotX = toast.width / 2f
            toast.pivotY = 0f
            toast.cameraDistance = toast.resources.displayMetrics.density * 1600f
            toast.animate().rotationX(88f).alpha(0f)
                .setDuration(260L).setInterpolator(MetroMotion.ToastEntrance)
                .withLayer().withEndAction { finish() }.start()
        } else if (animated) {
            toast.animate().translationY(-toast.height.toFloat())
                .setDuration(MetroMotion.DropdownExitDuration).setInterpolator(MetroMotion.Accel)
                .withLayer().withEndAction { finish() }.start()
        } else finish()
    }

    /** "dark", "background" or "accent", like Windows 10 Mobile's navigation bar setting. */
    private fun navigationColorMode(): String {
        val preferences = getSharedPreferences("status_bar", MODE_PRIVATE)
        return preferences.getString("navigation_bar_color", null)
            ?: if (preferences.getBoolean("navigation_bar_accent", false)) "accent" else "dark"
    }

    /** Package and colour last sampled just above the navigation bar, for "match background". */
    private var navigationSample: Pair<String?, Int>? = null

    /** Navigation bar fill; null means the default black. */
    private fun navigationBackground(): Int? = when (navigationColorMode()) {
        "accent" -> accentColor
        "background" -> navigationSample?.takeIf { it.first == foregroundPackage }?.second
            ?: foregroundPackage?.let { app ->
                getSharedPreferences("shared_bar_appearance", MODE_PRIVATE)
                    .takeIf { it.contains("$app.color") }?.getInt("$app.color", Color.BLACK)
            }
        else -> null
    }

    private fun requestAccentRefresh() {
        accentExecutor.execute {
            val color = try {
                contentResolver.query(LAUNCHER_ACCENT_URI, arrayOf("color"),
                    null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(cursor.getColumnIndexOrThrow("color"))
                    else null
                } ?: DEFAULT_ACCENT
            } catch (_: RuntimeException) {
                DEFAULT_ACCENT
            }
            val classic = runCatching {
                contentResolver.query(Uri.parse("content://com.ken1dot.spartanlauncher.accent/start-style"),
                    null, null, null, null)?.use { cursor ->
                    cursor.moveToFirst() && cursor.getString(0) == "WindowsPhone81"
                }
            }.getOrNull() ?: classicStyle
            handler.post {
                classicStyle = classic
                accentColor = color
                updateCallStrip()
                navigationBar?.setBarBackground(navigationBackground())
                volumePanel?.let { panel ->
                    panel.accent = color
                    panel.setMusic(volumeMusic.takeUnless { lockScreenVisible || keyguardLocked() })
                    panel.invalidate()
                }
                actionCenter?.setAccentColor(color)
                appSwitcherView?.setAccentColor(color)
                if (appSwitcherView != null && classicStyle) bar?.setBarColor(color)
                notificationToast?.let {
                    it.setAccentColor(color)
                    bar?.setToastBackdrop(color)
                }
            }
        }
    }

    private fun closeActionCenter() {
        actionCenterVisible = false
        updateCallStrip()
        pullingActionCenter = false
        colorGeneration++
        actionCenter?.let { panel ->
            panel.setDragDistance(0f)
            val params = panel.layoutParams as WindowManager.LayoutParams
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            windowManager.updateViewLayout(panel, params)
        }
        scheduleColorSample()
    }

    /** Home (Spartan Launcher / default home) always gets a transparent bar. */
    private fun isHome(): Boolean = foregroundPackage != null &&
        (foregroundPackage == "com.ken1dot.spartanlauncher" || foregroundPackage == defaultHomePackage())

    private fun applySharedAppearance(): Boolean {
        val app = foregroundPackage ?: return false
        val preferences = getSharedPreferences("shared_bar_appearance", MODE_PRIVATE)
        if (!preferences.contains("$app.color")) return false
        android.util.Log.i("SpartanBarShared", "apply app=$app color=${Integer.toHexString(preferences.getInt("$app.color", 0))}")
        bar?.setAppIconBrightness(if (preferences.contains("$app.dark_icons"))
            preferences.getBoolean("$app.dark_icons", false) else null)
        bar?.setBarColor(if (transparentBackgroundEnabled()) Color.TRANSPARENT
            else preferences.getInt("$app.color", Color.BLACK))
        return true
    }

    private fun transparentBackgroundEnabled() = getSharedPreferences("status_bar", MODE_PRIVATE)
        .getBoolean("transparent_background", false) || foregroundPackage?.let { app ->
            getSharedPreferences("shared_bar_appearance", MODE_PRIVATE)
                .getBoolean("$app.transparent_background", false)
        } == true

    private fun defaultHomePackage(): String? {
        if (homePackageCached) return cachedHomePackage
        cachedHomePackage = packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName
        homePackageCached = true
        return cachedHomePackage
    }

    private fun scheduleColorSample() {
        handler.removeCallbacks(sampleColor)
        navigationBar?.setBarBackground(navigationBackground())
        if (bar == null || actionCenterVisible || appSwitcherView != null ||
            lockScreenVisible || notificationToast != null) return
        if (transparentBackgroundEnabled()) {
            val app = foregroundPackage
            val preferences = getSharedPreferences("shared_bar_appearance", MODE_PRIVATE)
            val darkIcons = app?.takeIf { preferences.contains("$it.dark_icons") }?.let {
                preferences.getBoolean("$it.dark_icons", false)
            }
            // Don't carry the last app's sampled icon colour into a new app before it's been sampled.
            if (darkIcons != null || iconsSampledFor != app) bar?.setAppIconBrightness(darkIcons)
            bar?.setBarColor(Color.TRANSPARENT)
            if (Build.VERSION.SDK_INT >= 30 && !isHome() && !isVideoApp()) {
                sampleBurstUntil = SystemClock.uptimeMillis() + 1200L
                handler.postDelayed(sampleColor, 100L)
            }
            return
        }
        if (applySharedAppearance()) return
        // A transparent overlay belongs on Home; other apps get a stable black background.
        val isHome = isHome()
        val darkIcons = if (isHome) {
            val preferences = getSharedPreferences("shared_bar_appearance", MODE_PRIVATE)
            foregroundPackage?.let { app ->
                if (preferences.contains("$app.dark_icons"))
                    preferences.getBoolean("$app.dark_icons", false) else null
            }
        } else null
        bar?.setAppIconBrightness(darkIcons)
        bar?.setBarColor(if (isHome) Color.TRANSPARENT else Color.BLACK)
        if (!isHome && Build.VERSION.SDK_INT >= 30 && !isVideoApp()) {
            sampleBurstUntil = maxOf(sampleBurstUntil, SystemClock.uptimeMillis() + 3000L)
            handler.postDelayed(sampleColor, 100L)
        }
    }

    private fun captureStatusBarColor() {
        if (Build.VERSION.SDK_INT < 30 || bar == null || actionCenterVisible ||
            appSwitcherView != null || lockScreenVisible || notificationToast != null ||
            isVideoApp() || isHome()) return
        if (applySharedAppearance() || sampleInFlight ||
            SystemClock.uptimeMillis() < scrollingUntil) return
        val generation = colorGeneration
        val sampledBar = bar
        sampleInFlight = true
        lastSampleAt = SystemClock.uptimeMillis()
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    sampleInFlight = false
                    val buffer = result.hardwareBuffer
                    try {
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        val bitmap = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        hardware?.recycle()
                        if (bitmap != null) {
                            try {
                                if (generation == colorGeneration && bar === sampledBar &&
                                    !actionCenterVisible && !lockScreenVisible &&
                                    notificationToast == null && !isVideoApp() && !isHome() &&
                                    SystemClock.uptimeMillis() >= scrollingUntil &&
                                    !applySharedAppearance()) {
                                    // Match the actual system-bar background, not scrolling app content.
                                    val x = ((sampledBar?.width ?: bitmap.width) * MetroBarView.SAMPLE_X_FRACTION)
                                        .toInt()
                                    val y = (sampledBar?.height ?: statusBarHeightPx) / 2
                                    val colors = IntArray(9) { index ->
                                        bitmap.getPixel((x + index % 3 - 1).coerceIn(0, bitmap.width - 1),
                                            (y + index / 3 - 1).coerceIn(0, bitmap.height - 1))
                                    }
                                    val rawColor = StatusBarColorFilter.median(colors)
                                    sampleNavigationColor(bitmap)
                                    val color = colorFilter.sample(rawColor, SystemClock.uptimeMillis(), generation)
                                    if (color != null) {
                                        // Only a stable sample flips icons, not a frame of the open animation.
                                        if (transparentBackgroundEnabled()) {
                                            sampledBar?.setAppIconBrightness(Color.luminance(color) > 0.5f)
                                            iconsSampledFor = foregroundPackage
                                        } else {
                                            android.util.Log.d("SpartanBarColor",
                                                "matched package=$foregroundPackage color=${Integer.toHexString(color)}")
                                            matchedAppColor = color
                                            sampledBar?.setBarColor(color)
                                        }
                                        handler.removeCallbacks(sampleColor)
                                    }
                                }
                            } finally { bitmap.recycle() }
                        }
                    } catch (_: RuntimeException) {
                        // Retain the last color on secure screens or failed captures.
                    } finally {
                        buffer.close()
                        continueSampleBurst()
                    }
                }
                override fun onFailure(errorCode: Int) {
                    sampleInFlight = false
                    continueSampleBurst()
                }
            })
        } catch (_: SecurityException) { sampleInFlight = false }
    }

    /** For "match background": the app colour just above the navigation bar, from the same screenshot. */
    private fun sampleNavigationColor(bitmap: Bitmap) {
        val navigation = navigationBar ?: return
        if (navigationColorMode() != "background" || navigation.height == 0) return
        val x = bitmap.width / 2
        val y = (bitmap.height - navigation.height - (4 * resources.displayMetrics.density).toInt())
            .coerceIn(1, bitmap.height - 2)
        val colors = IntArray(9) { index ->
            bitmap.getPixel((x + index % 3 - 1).coerceIn(0, bitmap.width - 1), y + index / 3 - 1)
        }
        navigationSample = foregroundPackage to StatusBarColorFilter.median(colors)
        navigation.setBarBackground(navigationBackground())
    }

    /**
     * Next screenshot of the current burst. Posting directly (not via scheduleColorSample) keeps the burst from
     * extending itself forever, and the gap respects the system's screenshot rate limit so a sample isn't wasted.
     */
    private fun continueSampleBurst() {
        if (SystemClock.uptimeMillis() >= sampleBurstUntil) return
        handler.removeCallbacks(sampleColor)
        handler.postDelayed(sampleColor, 350L)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val eventPackage = event.packageName?.toString() ?: return
        // Our notification and live-activity overlays are not foreground app changes.
        if (eventPackage == "android" ||
            (eventPackage == packageName && event.className?.toString() != MainActivity::class.java.name)) return
        // Overlay windows (e.g. a companion app's floating call UI) also fire window-state events;
        // only real activities change the foreground app, so they can't steal the bar color.
        val isActivityWindow = event.className?.toString()?.let { cls ->
            try { packageManager.getActivityInfo(android.content.ComponentName(eventPackage, cls), 0); true }
            catch (_: Exception) { false }
        } ?: false
        if (isActivityWindow) android.util.Log.d("SpartanBarColor", "window event $eventPackage/${event.className}")
        else android.util.Log.d("SpartanBarColor", "ignored non-activity window $eventPackage/${event.className}")
        // Recents / Samsung overlay launchers are transient: they must not replace Home or the app.
        val transient = eventPackage in TRANSIENT_PACKAGES && eventPackage != defaultHomePackage()
        val isForegroundActivity = isActivityWindow && !transient && eventPackage != "com.android.systemui"
        if (eventPackage == LOCK_SCREEN_PACKAGE && event.className?.toString() == "$LOCK_SCREEN_PACKAGE.GlanceActivity") {
            setGlanceScreenVisible(true)
        } else if (isForegroundActivity) {
            setGlanceScreenVisible(false)
        }
        if (isForegroundActivity && eventPackage != foregroundPackage) {
            android.util.Log.d("SpartanBarColor", "foreground=$eventPackage previous=$foregroundPackage")
            foregroundPackage = eventPackage
            appRequestsFullscreen = false
            homePackageCached = false
            colorGeneration++
            matchedAppColor = null
            scrollingUntil = 0L
            sampleBurstUntil = SystemClock.uptimeMillis() + 3000L
            handler.removeCallbacks(sampleColor)
            updateCallStrip()
        }
        restoreOverlayVisibility()
        if (eventPackage == LOCK_SCREEN_PACKAGE || glanceScreenVisible) {
            setLockScreenVisible(true)
        } else if (eventPackage != "com.android.systemui") {
            setLockScreenVisible(false)
        }
        if (isActivityWindow && eventPackage == foregroundPackage) scheduleTaskPreview(eventPackage)
        // Same-app window changes keep the current foreground package.
        checkForegroundFullscreen()
        scheduleColorSample()
    }

    private fun restoreOverlayVisibility() {
        val wasHidden = fullscreenHidden
        fullscreenHidden = glanceScreenVisible || (!lockScreenVisible && !keyguardLocked() &&
            (appRequestsFullscreen || isLandscapeMediaOrGame()) && !isHome() &&
            foregroundPackage != LOCK_SCREEN_PACKAGE)
        captureController?.setEnabled(!fullscreenHidden && !keyguardLocked())
        val currentBar = bar ?: return
        if (fullscreenHidden) {
            currentBar.visibility = View.GONE
            if (!wasHidden && !glanceScreenVisible) {
                closeActionCenter()
                hideVolumePanel()
            }
            if (!wasHidden) moveToastToTop()
            return
        }
        currentBar.alpha = 1f
        currentBar.visibility = View.VISIBLE
        val params = currentBar.layoutParams as? WindowManager.LayoutParams
        if (params != null &&
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            windowManager.updateViewLayout(currentBar, params)
        }
        if (wasHidden) {
            moveToastToTop()
            scheduleColorSample()
            updateCallStrip()
        }
    }

    /** Keeps a banner that is on screen attached to the bar (or the top edge) when full screen toggles. */
    private fun moveToastToTop() {
        val toast = notificationToast?.takeIf { it.parent != null } ?: return
        val params = toast.layoutParams as WindowManager.LayoutParams
        val top = toastTop()
        if (params.y == top) return
        params.y = top
        try { windowManager.updateViewLayout(toast, params) } catch (_: IllegalArgumentException) { }
    }

    private fun checkForegroundFullscreen() {
        val activePackage = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (activePackage != null && activePackage != "com.android.systemui" &&
            activePackage !in TRANSIENT_PACKAGES && activePackage != packageName &&
            activePackage != foregroundPackage) {
            foregroundPackage = activePackage
            appRequestsFullscreen = false
            homePackageCached = false
            colorGeneration++
            matchedAppColor = null
        }
        if (isLandscapeMediaOrGame()) {
            restoreOverlayVisibility()
            return
        }
        val shellAvailable = ShizukuBridge.available()
        if (bar == null || lockScreenVisible || keyguardLocked() || !shellAvailable) {
            if (appRequestsFullscreen) setAppRequestsFullscreen(false)
            return
        }
        if (fullscreenCheckPending) return
        fullscreenCheckPending = true
        val configurationGeneration = fullscreenConfigurationGeneration
        val checkedBar = bar
        ShizukuBridge.foregroundFullscreenState { state ->
            if (bar !== checkedBar) return@foregroundFullscreenState
            fullscreenCheckPending = false
            if (configurationGeneration != fullscreenConfigurationGeneration)
                return@foregroundFullscreenState
            if (lockScreenVisible || keyguardLocked()) return@foregroundFullscreenState
            val (focusedPackage, fullscreen) = state ?: run {
                setAppRequestsFullscreen(false)
                return@foregroundFullscreenState
            }
            if (focusedPackage == "com.android.systemui" || focusedPackage in TRANSIENT_PACKAGES) {
                setAppRequestsFullscreen(false)
                return@foregroundFullscreenState
            }
            if (foregroundPackage != focusedPackage) {
                foregroundPackage = focusedPackage
                homePackageCached = false
                colorGeneration++
                matchedAppColor = null
                scheduleColorSample()
                updateCallStrip()
            }
            val shouldHide = fullscreen && focusedPackage != LOCK_SCREEN_PACKAGE && !isHome()
            setAppRequestsFullscreen(shouldHide)
        }
    }

    private fun setAppRequestsFullscreen(fullscreen: Boolean) {
        appRequestsFullscreen = fullscreen
        restoreOverlayVisibility()
    }

    private fun isLandscapeMediaOrGame(): Boolean =
        resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
            (isVideoApp() || isGameApp())

    private fun isGameApp(): Boolean = foregroundPackage?.let { app ->
        runCatching { packageManager.getApplicationInfo(app, 0).category == android.content.pm.ApplicationInfo.CATEGORY_GAME }
            .getOrDefault(false)
    } ?: false

    private fun setLockScreenVisible(visible: Boolean) {
        if (lockScreenVisible == visible) return
        lockScreenVisible = visible
        restoreOverlayVisibility()
        updateNavigationBar()
        updateCallStrip()
        bar?.setLockScreenMode(visible)
        if (visible) {
            removeAppSwitcherImmediately()
            captureController?.releaseFocus()
            closeActionCenter()
            handler.removeCallbacks(sampleColor)
            dismissNotificationToast(false)
        } else scheduleColorSample()
    }

    private fun setGlanceScreenVisible(visible: Boolean) {
        if (glanceScreenVisible == visible) return
        glanceScreenVisible = visible
        updateBar()
        updateCallStrip()
    }
    private var volumePanel: VolumePanelView? = null
    private val hideVolume = Runnable { hideVolumePanel() }

    private fun pokeVolumeTimer() {
        handler.removeCallbacks(hideVolume)
        handler.postDelayed(hideVolume, 3_000L)
    }

    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        val code = event.keyCode
        if (code != android.view.KeyEvent.KEYCODE_VOLUME_UP && code != android.view.KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val audio = getSystemService(android.media.AudioManager::class.java) ?: return false
        // Calls and alarms keep the system behaviour.
        if (audio.mode == android.media.AudioManager.MODE_IN_CALL || audio.mode == android.media.AudioManager.MODE_IN_COMMUNICATION) return false
        if (event.action != android.view.KeyEvent.ACTION_DOWN) return true
        val stream = if (audio.isMusicActive) android.media.AudioManager.STREAM_MUSIC else android.media.AudioManager.STREAM_RING
        val dir = if (code == android.view.KeyEvent.KEYCODE_VOLUME_UP) android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER
        try {
            audio.adjustStreamVolume(stream, dir, 0)
        } catch (_: SecurityException) {
            // Do Not Disturb blocks ringer changes without policy access: let the system handle it.
            return false
        }
        showVolumePanel(stream)
        return true
    }

    private fun showVolumePanel(stream: Int) {
        val music = volumeMusic.takeUnless { lockScreenVisible || keyguardLocked() }
        volumePanel?.let {
            it.focusStream = stream
            it.accent = accentColor
            it.setMusic(music)
            it.invalidate()
            pokeVolumeTimer()
            return
        }
        val inset = 0 // the panel window starts under the bar, which stays on top
        lateinit var panel: VolumePanelView
        panel = VolumePanelView(this, inset, accentColor, stream, ::pokeVolumeTimer, onOpenMusic = { activity ->
            if (NotificationAccessService.openNotification(this, activity.notification)) hideVolumePanel()
        }) { h ->
            (panel.layoutParams as? WindowManager.LayoutParams)?.let { p ->
                p.height = h
                try { windowManager.updateViewLayout(panel, p) } catch (_: Exception) { }
            }
        }
        panel.setMusic(music)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            panel.panelHeight(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP
            y = statusBarHeightPx
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        panel.setOnTouchListener { _, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE) { hideVolumePanel(); true } else false
        }
        try { windowManager.addView(panel, params); volumePanel = panel } catch (_: Exception) { return }
        updateCallStrip()
        // W10M keeps the status bar visible above the volume panel. The panel window begins
        // below the bar, so the bar never has to be re-added (no flicker); it just fades to the panel grey.
        bar?.setVolumeBackdrop(Color.rgb(0x2b, 0x2b, 0x2b))
        pokeVolumeTimer()
    }

    private fun hideVolumePanel() {
        handler.removeCallbacks(hideVolume)
        val panel = volumePanel ?: return
        volumePanel = null
        panel.slideAway {
            if (volumePanel == null) bar?.setVolumeBackdrop(null)
            try { windowManager.removeView(panel) } catch (_: Exception) { }
            updateCallStrip()
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        try { unregisterReceiver(keyguardReceiver) } catch (_: IllegalArgumentException) { }
        unregisterReceiver(updateReceiver)
        try { unregisterReceiver(debugCallReceiver) } catch (_: IllegalArgumentException) { }
        try { unregisterReceiver(callEndedReceiver) } catch (_: IllegalArgumentException) { }
        callStrip?.let { try { windowManager.removeView(it) } catch (_: Exception) { } }
        callStrip = null
        mediaHandler.removeCallbacksAndMessages(null)
        mediaControllers.values.forEach { try { it.unregisterCallback(mediaWatch) } catch (_: Exception) { } }
        mediaControllers.clear()
        volumePanel?.let { try { windowManager.removeView(it) } catch (_: Exception) { } }
        volumePanel = null
        removeBar()
        accentExecutor.shutdownNow()
        super.onDestroy()
    }
}

internal class MetroBarView(
    context: Context,
    private val onDrag: (Float, Boolean) -> Unit,
    private val onLowBattery: (Int) -> Unit
) : View(context) {
    companion object {
        const val SIGNAL_X = 22f
        const val SLOT_DP = 25f
        // W10M glyphs read ~55% of bar height (measured from reference frames).
        const val ICON_SCALE = 1f
        // Keep the transparent sample pixel clear of the live chip and camera cutout.
        const val SAMPLE_X_FRACTION = 0.7f
    }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backgroundPaint = Paint()
    private val sampleClearPaint = Paint().apply {
        xfermode = android.graphics.PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val switcherWallpaperPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val switcherDimPaint = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val signalIcons = listOf(
        R.drawable.mdl2_signal_0, R.drawable.mdl2_signal_1, R.drawable.mdl2_signal_2,
        R.drawable.mdl2_signal_3, R.drawable.mdl2_signal_4
    ).map { requireNotNull(ContextCompat.getDrawable(context, it)) }
    private val wifiIcons = listOf(
        R.drawable.mdl2_wifi_0, R.drawable.mdl2_wifi_1,
        R.drawable.mdl2_wifi_2, R.drawable.mdl2_wifi_3
    ).map { requireNotNull(ContextCompat.getDrawable(context, it)) }
    private val vibrateIcon = requireNotNull(ContextCompat.getDrawable(context, R.drawable.mdl2_vibrate))
    private val muteIcon = requireNotNull(ContextCompat.getDrawable(context, R.drawable.mdl2_mute))
    private val wifiIcon = requireNotNull(ContextCompat.getDrawable(context, R.drawable.metro_wifi))
    private val fourGIcon = requireNotNull(ContextCompat.getDrawable(context, R.drawable.metro_4g))
    private val chargingIcons = listOf(
        R.drawable.metro_battery_charging, R.drawable.metro_battery_charging_1,
        R.drawable.metro_battery_charging_2, R.drawable.metro_battery_charging_3
    ).map { requireNotNull(ContextCompat.getDrawable(context, it)) }
    private val batteryIcons = listOf(
        R.drawable.metro_battery_0, R.drawable.metro_battery_1,
        R.drawable.metro_battery_2, R.drawable.metro_battery_3
    ).map { requireNotNull(ContextCompat.getDrawable(context, it)) }
    private val batterySaverIcons = listOf(
        R.drawable.metro_battery_saver_0, R.drawable.metro_battery_saver_1,
        R.drawable.metro_battery_saver_2, R.drawable.metro_battery_saver_3
    ).map { requireNotNull(ContextCompat.getDrawable(context, it)) }
    private var barColor = Color.BLACK
    private var switcherWallpaper: Bitmap? = null
    private var switcherWallpaperHeight = 0
    private var switcherWallpaperMode = false
    private var showBatteryPercentage = true
    private var iconColor = Color.WHITE
    private var callAccent: Int? = null

    /** W10M in-call mode: solid accent bar, white icons, no live chip. */
    fun setCallAccent(accent: Int?) {
        val c = accent?.let { Color.rgb(Color.red(it), Color.green(it), Color.blue(it)) }
        if (callAccent == c) return
        callAccent = c
        updateIconColor()
        invalidate()
    }
    private var lockScreenMode = false
    private var appDarkIcons: Boolean? = null
    fun setAppIconBrightness(darkIcons: Boolean?) {
        if (appDarkIcons == darkIcons) return
        appDarkIcons = darkIcons
        updateIconColor()
        invalidate()
    }

    private fun updateIconColor() {
        iconColor = when {
            toastBackdrop != null -> if (Color.luminance(toastBackdrop!!) > 0.179f) Color.BLACK else Color.WHITE
            lockScreenMode -> Color.WHITE
            callAccent != null -> Color.WHITE
            volumeBackdrop != null -> Color.WHITE
            else -> if (appDarkIcons ?: (Color.luminance(barColor) > 0.5)) Color.BLACK else Color.WHITE
        }
    }

    fun setLockScreenMode(enabled: Boolean) {
        if (lockScreenMode == enabled) return
        lockScreenMode = enabled
        updateIconColor()
        invalidate()
    }

    /** Volume panel colour shown behind the status icons while the panel is open. */
    private var volumeBackdrop: Int? = null
    private var toastBackdrop: Int? = null

    fun setToastBackdrop(color: Int?) {
        val opaque = color?.let { Color.rgb(Color.red(it), Color.green(it), Color.blue(it)) }
        if (toastBackdrop == opaque) return
        toastBackdrop = opaque
        updateIconColor()
        invalidate()
    }

    fun setVolumeBackdrop(color: Int?) {
        if (volumeBackdrop == color) return
        volumeBackdrop = color
        updateIconColor()
        fadeBackground()
    }

    /** Background actually painted; eases toward the target instead of snapping. */
    private var shownBackground: Int? = null
    private var backgroundAnimator: android.animation.ValueAnimator? = null
    private fun fadeBackground() {
        val target = volumeBackdrop ?: barColor
        val from = shownBackground
        backgroundAnimator?.cancel()
        if (from == null || from == target || !isAttachedToWindow) {
            shownBackground = target; invalidate(); return
        }
        backgroundAnimator = android.animation.ValueAnimator.ofArgb(from, target).apply {
            duration = 200L
            interpolator = MetroMotion.Decel
            addUpdateListener { shownBackground = it.animatedValue as Int; invalidate() }
            start()
        }
    }

    fun setBarColor(color: Int) {
        val target = color
        if (barColor == target) return
        android.util.Log.d("SpartanBarColor",
            "color=${Integer.toHexString(target)} caller=" +
                Throwable().stackTrace.getOrNull(1)?.methodName)
        barColor = target
        updateIconColor()
        fadeBackground()
    }

    fun setSwitcherWallpaper(bitmap: Bitmap?, contentHeight: Int) {
        switcherWallpaperMode = true
        switcherWallpaper = bitmap
        switcherWallpaperHeight = contentHeight
        invalidate()
    }

    fun clearSwitcherWallpaper() {
        switcherWallpaperMode = false
        switcherWallpaper = null
        invalidate()
    }

    fun setBatteryPercentageVisible(visible: Boolean) {
        if (showBatteryPercentage == visible) return
        showBatteryPercentage = visible
        invalidate()
    }
    private val clock = SimpleDateFormat("h:mm", Locale.getDefault())
    private val date = Date()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
    private var cellularLevel: Int? = null
    private var batteryLevel = 0
    private var pluggedIn = false
    private var powerSave = power.isPowerSaveMode
    private val audio = context.getSystemService(android.media.AudioManager::class.java)
    private val bluetoothIcon = requireNotNull(ContextCompat.getDrawable(context,
        R.drawable.metro_action_bluetooth))
    private val airplaneIcon = requireNotNull(ContextCompat.getDrawable(context,
        R.drawable.metro_action_airplane))
    private val quietIcon = requireNotNull(ContextCompat.getDrawable(context,
        R.drawable.metro_action_quiet))
    private val batteryWarnings = context.getSharedPreferences("battery_warnings", Context.MODE_PRIVATE)
    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                powerSave = power.isPowerSaveMode
            invalidate()
        }
    }
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            batteryLevel = (intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale)
                .coerceIn(0, 100)
            pluggedIn = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            val warned = batteryWarnings.getInt("threshold", 100)
            val threshold = when {
                pluggedIn || batteryLevel > 20 -> 100
                batteryLevel <= 5 -> 5
                batteryLevel <= 15 -> 15
                else -> warned
            }
            if (threshold != warned) {
                batteryWarnings.edit().putInt("threshold", threshold).apply()
                if (threshold < warned) post { onLowBattery(batteryLevel) }
            }
            invalidate()
        }
    }

    private var dragStartY = 0f


    init {
        isClickable = true
        contentDescription = "Swipe down for action center"
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartY = event.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val distance = (event.rawY - dragStartY).coerceAtLeast(0f)
                onDrag(distance, false)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val distance = (event.rawY - dragStartY).coerceAtLeast(0f)
                val quickFlick = distance >= 10f * density &&
                    event.eventTime - event.downTime <= 350L
                onDrag(if (quickFlick) maxOf(distance, 32f * density) else distance, true)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                onDrag(0f, true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private var mobileGeneration: String? = null
    private val telephonyCallback = if (Build.VERSION.SDK_INT >= 31) {
        object : TelephonyCallback(), TelephonyCallback.SignalStrengthsListener {
            override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                cellularLevel = signalStrength.level.coerceIn(0, 4)
                invalidate()
            }

        }
    } else null

    private val displayCallback = if (Build.VERSION.SDK_INT >= 31) {
        object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
            override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                mobileGeneration = when {
                    info.networkType == TelephonyManager.NETWORK_TYPE_NR ||
                        info.overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA ||
                        info.overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> "5G"
                    info.networkType == TelephonyManager.NETWORK_TYPE_LTE -> "4G"
                    else -> null
                }
                invalidate()
            }
        }
    } else null

    private val legacySignalListener = object : PhoneStateListener() {
        override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
            cellularLevel = signalStrength.level.coerceIn(0, 4)
            invalidate()
        }
    }
    private var telephonyRegistered = false
    private var displayRegistered = false
    private val wifiNetworks = mutableMapOf<android.net.Network, NetworkCapabilities>()
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
            post { wifiNetworks[network] = caps; invalidate() }
        }
        override fun onLost(network: android.net.Network) {
            post { wifiNetworks.remove(network); invalidate() }
        }
    }

    fun refreshSignalAccess() {
        if (!isAttachedToWindow) return
        if (Build.VERSION.SDK_INT >= 31 && !displayRegistered) {
            try {
                displayCallback?.let {
                    telephony.registerTelephonyCallback(context.mainExecutor, it)
                    displayRegistered = true
                }
            } catch (_: SecurityException) { }
        }
        if (telephonyRegistered) return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                telephonyCallback?.let {
                    telephony.registerTelephonyCallback(context.mainExecutor, it)
                    telephonyRegistered = true
                }
            } else {
                telephony.listen(legacySignalListener, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS)
                telephonyRegistered = true
            }
        } catch (_: SecurityException) {
            // Signal strength remains unavailable until phone access is granted.
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        powerSave = power.isPowerSaveMode
        val filter = IntentFilter(android.media.AudioManager.RINGER_MODE_CHANGED_ACTION).apply {
            addAction("android.bluetooth.adapter.action.STATE_CHANGED")
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction(WifiManager.RSSI_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(android.app.NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33)
            context.registerReceiver(statusReceiver, filter, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(statusReceiver, filter)
        connectivity.registerNetworkCallback(android.net.NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), networkCallback)
        refreshSignalAccess()
    }

    override fun onDetachedFromWindow() {
        context.unregisterReceiver(batteryReceiver)
        context.unregisterReceiver(statusReceiver)
        connectivity.unregisterNetworkCallback(networkCallback)
        if (Build.VERSION.SDK_INT >= 31 && displayRegistered) {
            displayCallback?.let { telephony.unregisterTelephonyCallback(it) }
            displayRegistered = false
        }
        if (telephonyRegistered) {
            if (Build.VERSION.SDK_INT >= 31) {
                telephonyCallback?.let { telephony.unregisterTelephonyCallback(it) }
            } else {
                telephony.listen(legacySignalListener, PhoneStateListener.LISTEN_NONE)
            }
            telephonyRegistered = false
        }
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val h = height.toFloat()
        val centerY = h / 2f
        if (switcherWallpaperMode) {
            canvas.drawColor(Color.BLACK)
            switcherWallpaper?.let { bitmap ->
                val scale = maxOf(width.toFloat() / bitmap.width,
                    switcherWallpaperHeight.toFloat() / bitmap.height)
                val imageWidth = bitmap.width * scale
                val imageHeight = bitmap.height * scale
                val left = (width - imageWidth) / 2f
                val top = (switcherWallpaperHeight - imageHeight) / 2f
                canvas.drawBitmap(bitmap, null,
                    RectF(left, top, left + imageWidth, top + imageHeight), switcherWallpaperPaint)
            }
            canvas.drawRect(0f, 0f, width.toFloat(), h, switcherDimPaint)
        } else if (!lockScreenMode || toastBackdrop != null) {
            backgroundPaint.color = toastBackdrop ?: callAccent ?: shownBackground ?: volumeBackdrop ?: barColor
            // Solid fill. Put the 3x3 clear at SAMPLE_X_FRACTION back before
            // captureStatusBarColor is scheduled again, or it samples this overlay.
            canvas.drawRect(0f, 0f, width.toFloat(), h, backgroundPaint)
        }
        if (!lockScreenMode && !switcherWallpaperMode && toastBackdrop == null &&
            callAccent == null && volumeBackdrop == null) {
            val sampleX = width * SAMPLE_X_FRACTION
            canvas.drawRect(sampleX - 1f, centerY - 1f, sampleX + 2f, centerY + 2f, sampleClearPaint)
        }
        paint.color = iconColor
        paint.style = Paint.Style.FILL
        paint.typeface = MetroFont.regular(context)
        paint.textSize = 13f * density
        date.time = System.currentTimeMillis()
        val time = clock.format(date)
        val baseline = centerY - (paint.ascent() + paint.descent()) / 2f
        val right = width - 14f * density
        val timeWidth = if (lockScreenMode) 0f else paint.measureText(time)
        if (!lockScreenMode) canvas.drawText(time, right - timeWidth, baseline, paint)

        val capabilities = wifiNetworks.values.firstOrNull {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
        val wifi = capabilities != null
        val airplane = android.provider.Settings.Global.getInt(context.contentResolver,
            android.provider.Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        val cellular = !airplane && telephony.simState == TelephonyManager.SIM_STATE_READY
        if (airplane) drawIcon(canvas, airplaneIcon, SIGNAL_X * density, centerY, 28f, true)
        else drawIcon(canvas, signalIcons[if (cellular) cellularLevel?.coerceIn(0, 4) ?: 0 else 0],
            SIGNAL_X * density, centerY, 34f, cellular)
        val wifiInfo = if (Build.VERSION.SDK_INT >= 29) {
            capabilities?.transportInfo as? WifiInfo
        } else null
        val wifiRssi = wifiInfo?.rssi?.takeIf { it in -100..-1 }
            ?: if (wifi) wifiManager.connectionInfo?.rssi?.takeIf { it in -100..-1 }
            else null
        val wifiLevel = wifiRssi?.let { WifiManager.calculateSignalLevel(it, 4) + 1 } ?: 1
        // Kenneth: connectivity (cellular, then Wi-Fi/network type) always leads; extras follow.
        var slot = SIGNAL_X + SLOT_DP * 2
        for (extra in leftExtras()) {
            when (extra) {
                Extra.BLUETOOTH -> drawIcon(canvas, bluetoothIcon, slot * density, centerY, 34f, true)
                Extra.QUIET -> drawIcon(canvas, quietIcon, slot * density, centerY, 30f, true)
                Extra.VIBRATE -> drawIcon(canvas, vibrateIcon, slot * density, centerY, 36f, true)
                Extra.MUTE -> drawIcon(canvas, muteIcon, slot * density, centerY, 36f, true)
            }
            slot += SLOT_DP
        }
        val netX = (SIGNAL_X + SLOT_DP) * density
        when {
            wifi -> drawWifiSignal(canvas, netX, centerY, wifiLevel)
            cellular && mobileGeneration == "4G" ->
                drawIcon(canvas, fourGIcon, netX, centerY, 30f, true)
            cellular && mobileGeneration == "5G" -> {
                paint.typeface = MetroFont.semibold(context)
                paint.textSize = 12f * density
                paint.color = iconColor
                val label = "5G"
                val labelBaseline = centerY - (paint.ascent() + paint.descent()) / 2f
                canvas.drawText(label, netX - paint.measureText(label) / 2f,
                    labelBaseline, paint)
            }
            else -> drawIcon(canvas, wifiIcon, netX, centerY, 36f, false)
        }
        val charging = pluggedIn || battery.isCharging
        val batteryIndex = when {
            batteryLevel < 20 -> 0
            batteryLevel < 50 -> 1
            batteryLevel < 80 -> 2
            else -> 3
        }
        val batteryIcon = when {
            charging -> chargingIcons[batteryIndex]
            powerSave -> batterySaverIcons[batteryIndex]
            else -> batteryIcons[batteryIndex]
        }
        val batteryCenterX = if (lockScreenMode) right - 10f * density else
            right - timeWidth - 22f * density
        val savedColor = iconColor
        if (batteryLevel <= 15 && !charging && !powerSave) iconColor = Color.rgb(240, 65, 65)
        paint.color = iconColor
        paint.textSize = 13f * density
        paint.typeface = MetroFont.regular(context)
        if (showBatteryPercentage) {
            val batteryPercentage = "$batteryLevel%"
            canvas.drawText(batteryPercentage,
                batteryCenterX - 18f * density - paint.measureText(batteryPercentage), baseline, paint)
        }
        drawIcon(canvas, batteryIcon, batteryCenterX, centerY, 50f, true)
        iconColor = savedColor
    }

    private enum class Extra { BLUETOOTH, QUIET, VIBRATE, MUTE }

    // W10M keeps every status glyph in the left cluster after the signal bars;
    // only battery and clock sit on the right.
    private fun leftExtras(): List<Extra> {
        if (lockScreenMode) return emptyList()
        val out = ArrayList<Extra>(3)
        if (android.provider.Settings.Global.getInt(context.contentResolver, "bluetooth_on", 0) != 0)
            out += Extra.BLUETOOTH
        val filter = context.getSystemService(android.app.NotificationManager::class.java)
            ?.currentInterruptionFilter ?: android.app.NotificationManager.INTERRUPTION_FILTER_ALL
        if (filter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL &&
            filter != android.app.NotificationManager.INTERRUPTION_FILTER_UNKNOWN) out += Extra.QUIET
        when (audio.ringerMode) {
            android.media.AudioManager.RINGER_MODE_VIBRATE -> out += Extra.VIBRATE
            android.media.AudioManager.RINGER_MODE_SILENT -> out += Extra.MUTE
        }
        return out
    }


    private fun drawWifiSignal(canvas: Canvas, x: Float, y: Float, level: Int) {
        drawIcon(canvas, wifiIcon, x, y, 36f, false)
        drawIcon(canvas, wifiIcons[(level - 1).coerceIn(0, 3)], x, y, 36f, true)
    }

    private fun drawIcon(
        canvas: Canvas, icon: Drawable, centerX: Float, centerY: Float,
        sizeDp: Float, active: Boolean
    ) {
        val size = sizeDp * ICON_SCALE * density
        icon.setTint(if (active) iconColor else Color.GRAY)
        icon.setBounds(
            (centerX - size / 2f).toInt(), (centerY - size / 2f).toInt(),
            (centerX + size / 2f).toInt(), (centerY + size / 2f).toInt()
        )
        icon.draw(canvas)
    }
}
