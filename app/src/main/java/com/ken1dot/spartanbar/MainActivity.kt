package com.ken1dot.spartanbar

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {
    private val selawik = FontFamily(Font(R.font.selawik_regular))
    private var accessibilityEnabled by mutableStateOf(false)
    private var barEnabled by mutableStateOf(true)
    private var windowsNavigationBarEnabled by mutableStateOf(false)
    private var navigationColorMode by mutableStateOf("dark")
    private var signalAccessGranted by mutableStateOf(false)
    private var shizukuRunning by mutableStateOf(false)
    private var shizukuGranted by mutableStateOf(false)
    private val shizukuName get() = if (
        packageManager.getLaunchIntentForPackage("af.shizuku.plus.api") != null
    ) "Shizuku+" else "Shizuku"
    private var systemBarHidden by mutableStateOf(false)
    private var systemBarMode by mutableStateOf("immersive")
    private var notificationPopupsHidden by mutableStateOf(false)
    private var notificationPopupChangePending by mutableStateOf(false)
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshShizukuState()
        if (shizukuGranted && getSharedPreferences("shizuku", MODE_PRIVATE)
                .getBoolean("notification_popups_hidden", false))
            applyNotificationPopupHidden(true)
    }
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener { refreshShizukuState() }
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshShizukuState()
    }
    private val requestSignalAccess = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        signalAccessGranted = hasSignalAccess()
        sendBroadcast(Intent(MetroAccessibilityService.ACTION_UPDATE).setPackage(packageName))
    }

    private fun hasSignalAccess() = listOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.ACCESS_FINE_LOCATION
    ).all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        setContent {
            val type = MaterialTheme.typography
            MaterialTheme(typography = type.copy(
                headlineLarge = type.headlineLarge.copy(fontFamily = selawik),
                bodyLarge = type.bodyLarge.copy(fontFamily = selawik),
                labelLarge = type.labelLarge.copy(fontFamily = selawik)
            )) {
                Column(
                    modifier = Modifier.fillMaxSize().background(Color(0xFF101010)).padding(24.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.Center
                ) {
                    Text("SPARTAN BAR", style = MaterialTheme.typography.headlineLarge, color = Color.White)
                    Spacer(Modifier.height(12.dp))
                    Text("Windows 10 Mobile status bar for Android", color = Color.White)
                    Spacer(Modifier.height(24.dp))
                    Text(
                        "Enable the SpartanBar accessibility service to place the bar over the Android status bar. Swipe down from near the top edge for Action Center. Spartan apps can share their status bar colors directly. Other apps use a black bar.",
                        color = Color.LightGray
                    )
                    Spacer(Modifier.height(24.dp))
                    if (!accessibilityEnabled) {
                        Button(
                            onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Open Accessibility settings")
                        }
                    } else {
                        Button(
                            onClick = {
                                barEnabled = !barEnabled
                                getSharedPreferences("status_bar", MODE_PRIVATE)
                                    .edit().putBoolean("enabled", barEnabled).apply()
                                sendBroadcast(Intent(MetroAccessibilityService.ACTION_UPDATE)
                                    .setPackage(packageName))
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (barEnabled) "Hide status bar" else "Show status bar")
                        }
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Windows 10 Mobile navigation bar", color = Color.White)
                                Text("Needs Shizuku+ or Shizuku and Android's three-button mode. Android keeps the layout space reserved.",
                                    color = Color.LightGray)
                            }
                            Switch(checked = windowsNavigationBarEnabled,
                                enabled = barEnabled && shizukuGranted,
                                onCheckedChange = { enabled ->
                                    windowsNavigationBarEnabled = enabled
                                    getSharedPreferences("status_bar", MODE_PRIVATE).edit()
                                        .putBoolean("windows_navigation_bar", enabled).apply()
                                    applyStatusBarFlags()
                                    sendBroadcast(Intent(MetroAccessibilityService.ACTION_UPDATE)
                                        .setPackage(packageName))
                                })
                        }
                        if (windowsNavigationBarEnabled) {
                            Text("Navigation bar", color = Color.LightGray)
                            listOf("dark" to "always dark", "background" to "match background",
                                "accent" to "match accent color").forEach { (mode, label) ->
                                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                    RadioButton(selected = navigationColorMode == mode, onClick = {
                                        navigationColorMode = mode
                                        getSharedPreferences("status_bar", MODE_PRIVATE).edit()
                                            .putString("navigation_bar_color", mode).apply()
                                        sendBroadcast(Intent(MetroAccessibilityService.ACTION_UPDATE)
                                            .setPackage(packageName))
                                    })
                                    Text(label, color = Color.White)
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        if (!signalAccessGranted) {
                            Button(
                                onClick = {
                                    requestSignalAccess.launch(arrayOf(
                                        Manifest.permission.READ_PHONE_STATE,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                        Manifest.permission.ACCESS_FINE_LOCATION
                                    ))
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Enable live signal bars")
                            }
                            Spacer(Modifier.height(12.dp))
                        }
                        Button(
                            onClick = {
                                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Enable Action Center notifications")
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                    Text(shizukuName.uppercase(), style = MaterialTheme.typography.titleMedium, color = Color.White)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        when {
                            !shizukuRunning -> "$shizukuName isn't running. Start its service to enable system controls. On non-rooted devices, start it again after reboot."
                            !shizukuGranted -> "$shizukuName is running. Grant SpartanBar access once."
                            else -> "$shizukuName is connected and authorized."
                        }, color = Color.LightGray
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = {
                        if (!shizukuRunning) openShizuku()
                        else if (!shizukuGranted) try {
                            Shizuku.requestPermission(1)
                        } catch (_: Exception) { openShizuku() }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (!shizukuRunning) "Open $shizukuName" else if (!shizukuGranted) "Grant $shizukuName access" else "$shizukuName connected")
                    }
                    Text("Shizuku+ users with the standalone build may need its Compat Hub installed for standard Shizuku apps.",
                        color = Color.LightGray)
                    Spacer(Modifier.height(16.dp))
                    Text("Android system status bar", color = Color.White)
                    Text("Choose how the privileged service hides the native bar. This is separate from SpartanBar's overlay.", color = Color.LightGray)
                    Text(
                        if (systemBarMode == "immersive")
                            "Full hide lets apps use the status-bar space. Choose Hide status icons only to keep apps below SpartanBar."
                        else "Hide status icons only keeps the status-bar space reserved for app content.",
                        color = Color.LightGray
                    )
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        RadioButton(selected = systemBarMode == "immersive", enabled = !systemBarHidden,
                            onClick = { systemBarMode = "immersive" })
                        Text("Hide the full status bar", color = Color.White)
                    }
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        RadioButton(selected = systemBarMode == "icons", enabled = !systemBarHidden,
                            onClick = { systemBarMode = "icons" })
                        Text("Hide status icons only", color = Color.White)
                    }
                    Button(onClick = { applySystemBarHidden(!systemBarHidden) },
                        enabled = shizukuGranted, modifier = Modifier.fillMaxWidth()) {
                        Text(when {
                            systemBarHidden -> "Restore Android status bar"
                            systemBarMode == "icons" -> "Hide status icons"
                            else -> "Hide full status bar"
                        })
                    }
                    Spacer(Modifier.height(16.dp))
                    Text("Android notification pop-ups", color = Color.White)
                    Text("Hide Android notification banners and One UI Edge lighting. Notifications still appear in Action Center.",
                        color = Color.LightGray)
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("Hide default pop-ups", color = Color.White,
                            modifier = Modifier.weight(1f))
                        Switch(checked = notificationPopupsHidden,
                            enabled = shizukuGranted && !notificationPopupChangePending,
                            onCheckedChange = ::applyNotificationPopupHidden)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val component = ComponentName(this, MetroAccessibilityService::class.java)
        val manager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        accessibilityEnabled = manager
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.packageName == component.packageName &&
                it.resolveInfo.serviceInfo.name == component.className }
        barEnabled = getSharedPreferences("status_bar", MODE_PRIVATE).getBoolean("enabled", true)
        windowsNavigationBarEnabled = getSharedPreferences("status_bar", MODE_PRIVATE)
            .getBoolean("windows_navigation_bar", true)
        navigationColorMode = getSharedPreferences("status_bar", MODE_PRIVATE).let { preferences ->
            preferences.getString("navigation_bar_color", null)
                ?: if (preferences.getBoolean("navigation_bar_accent", false)) "accent" else "dark"
        }
        signalAccessGranted = hasSignalAccess()
        refreshShizukuState()
        val shizukuPrefs = getSharedPreferences("shizuku", MODE_PRIVATE)
        systemBarHidden = shizukuPrefs.getBoolean("system_bar_hidden", false)
        systemBarMode = shizukuPrefs.getString("system_bar_mode", "immersive") ?: "immersive"
        notificationPopupsHidden = shizukuPrefs.getBoolean("notification_popups_hidden", false)
        if (shizukuGranted && notificationPopupsHidden) applyNotificationPopupHidden(true)
        if (shizukuGranted && ((systemBarHidden && systemBarMode == "icons") ||
                windowsNavigationBarEnabled))
            applyStatusBarFlags()
        sendBroadcast(Intent(StatusBarAppearanceReceiver.ACTION).setPackage(packageName)
            .putExtra("source_package", packageName)
            .putExtra("color", 0xff101010.toInt())
            .putExtra("dark_icons", false))
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        super.onDestroy()
    }

    private fun refreshShizukuState() {
        shizukuRunning = Shizuku.pingBinder()
        shizukuGranted = shizukuRunning && runCatching { ShizukuBridge.available() }.getOrDefault(false)
    }

    private fun openShizuku() {
        val launch = packageManager.getLaunchIntentForPackage("af.shizuku.plus.api")
            ?: packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) startActivity(launch)
        else startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://shizuku.rikka.app/")))
    }

    private fun applySystemBarHidden(hidden: Boolean) {
        val prefs = getSharedPreferences("shizuku", MODE_PRIVATE)
        val mode = if (hidden) systemBarMode else
            prefs.getString("system_bar_mode", systemBarMode) ?: systemBarMode
        if (hidden && mode == "immersive") {
            prefs.edit().putString("original_policy_control",
                Settings.Global.getString(contentResolver, "policy_control") ?: "").apply()
        }
        val argument = if (!hidden && mode == "immersive")
            prefs.getString("original_policy_control", "") else null
        if (!hidden && mode == "immersive") {
            ShizukuBridge.run(this, "restore_immersive", argument) { restored ->
                if (restored != "OK") {
                    runOnUiThread { showShizukuBarError(restored) }
                } else ShizukuBridge.run(this, "statusbar_flags", statusBarFlags(false)) { flagsSet ->
                    runOnUiThread {
                        if (flagsSet != "OK") showShizukuBarError(flagsSet)
                        else saveSystemBarState(prefs, hidden, mode)
                    }
                }
            }
            return
        }
        if (hidden && mode == "immersive") {
            ShizukuBridge.run(this, "hide_immersive") { hiddenResult ->
                if (hiddenResult != "OK") runOnUiThread { showShizukuBarError(hiddenResult) }
                else ShizukuBridge.run(this, "statusbar_flags", statusBarFlags(false)) { flagsSet ->
                    runOnUiThread {
                        if (flagsSet != "OK") showShizukuBarError(flagsSet)
                        else saveSystemBarState(prefs, hidden, mode)
                    }
                }
            }
            return
        }
        val action = if (hidden && mode == "immersive") "hide_immersive" else "statusbar_flags"
        val flags = if (hidden && mode == "icons") statusBarFlags(true)
            else statusBarFlags(false)
        ShizukuBridge.run(this, action, if (action == "statusbar_flags") flags else null) { success -> runOnUiThread {
            if (success != "OK") showShizukuBarError(success) else saveSystemBarState(prefs, hidden, mode)
        } }
    }

    private fun statusBarFlags(
        hideSystemIcons: Boolean
    ): String = buildList {
        if (hideSystemIcons) add("system-icons")
        if (getSharedPreferences("status_bar", MODE_PRIVATE)
                .getBoolean("windows_navigation_bar", true) && hasBottomNavigationInset())
            addAll(listOf("home", "recents", "back", "search"))
    }.joinToString(",")

    private fun hasBottomNavigationInset() = if (android.os.Build.VERSION.SDK_INT >= 30)
        getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars()).bottom > 0
    else resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT

    private fun applyStatusBarFlags() {
        val hideSystemIcons = systemBarHidden && systemBarMode == "icons"
        ShizukuBridge.run(this, "statusbar_flags", statusBarFlags(hideSystemIcons)) { success ->
            if (success != "OK") runOnUiThread { showShizukuBarError(success) }
        }
    }

    private fun applyNotificationPopupHidden(hidden: Boolean) {
        if (notificationPopupChangePending) return
        notificationPopupChangePending = true
        val prefs = getSharedPreferences("shizuku", MODE_PRIVATE)
        if (hidden && !prefs.contains("original_heads_up_setting")) prefs.edit().putString("original_heads_up_setting",
            Settings.Global.getString(contentResolver, "heads_up_notifications_enabled") ?: "").apply()
        ShizukuBridge.setNotificationPopupsHidden(this, hidden) { success ->
            runOnUiThread {
                notificationPopupChangePending = false
                if (success != "OK") showShizukuBarError(success)
                else {
                    notificationPopupsHidden = hidden
                    prefs.edit().putBoolean("notification_popups_hidden", hidden).apply {
                        if (!hidden) remove("original_heads_up_setting").remove("original_edge_lighting_setting")
                    }.apply()
                }
            }
        }
    }

    private fun saveSystemBarState(prefs: android.content.SharedPreferences, hidden: Boolean, mode: String) {
        systemBarHidden = hidden
        prefs.edit().putBoolean("system_bar_hidden", hidden).putString("system_bar_mode", mode).apply()
    }

    private fun showShizukuBarError(reason: String) {
        Toast.makeText(this, "System access: $reason", Toast.LENGTH_LONG).show()
    }

}
