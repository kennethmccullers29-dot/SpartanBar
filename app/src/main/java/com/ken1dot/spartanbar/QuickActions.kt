package com.ken1dot.spartanbar

import android.content.Context
import android.provider.Settings

internal data class QuickAction(
    val id: String,
    val label: String,
    val action: String,
    val icon: Int
)

internal object QuickActions {
    val all = listOf(
        QuickAction("airplane", "Airplane mode", Settings.ACTION_AIRPLANE_MODE_SETTINGS, R.drawable.metro_action_airplane),
        QuickAction("cellular", "Cellular data", Settings.ACTION_WIRELESS_SETTINGS, R.drawable.metro_signal),
        QuickAction("wifi", "Wi-Fi", Settings.ACTION_WIFI_SETTINGS, R.drawable.metro_wifi),
        QuickAction("quiet", "Quiet hours", "android.settings.ZEN_MODE_SETTINGS", R.drawable.metro_action_quiet),
        QuickAction("vibrate", "Vibrate", Settings.ACTION_SOUND_SETTINGS, R.drawable.mdl2_vibrate),
        QuickAction("hotspot", "Mobile hotspot", "android.settings.TETHER_SETTINGS", R.drawable.mdl2_internet_sharing),
        QuickAction("rotation", "Rotation lock", Settings.ACTION_DISPLAY_SETTINGS, R.drawable.metro_action_rotation),
        QuickAction("bluetooth", "Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS, R.drawable.metro_action_bluetooth),
        QuickAction("location", "Location", Settings.ACTION_LOCATION_SOURCE_SETTINGS, R.drawable.metro_action_location),
        QuickAction("brightness", "Brightness", Settings.ACTION_DISPLAY_SETTINGS, R.drawable.metro_action_lightbulb),
        QuickAction("battery_saver", "Battery saver", Settings.ACTION_BATTERY_SAVER_SETTINGS, R.drawable.metro_battery_saver_3),
        QuickAction("flashlight", "Flashlight", android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, R.drawable.mdl2_flashlight),
        QuickAction("camera", "Camera", android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, R.drawable.metro_action_camera),
        QuickAction("connect", "Connect", Settings.ACTION_BLUETOOTH_SETTINGS, R.drawable.metro_action_connect),
        QuickAction("project", "Project", "android.settings.CAST_SETTINGS", R.drawable.mdl2_screen_cast),
        QuickAction("third_party_tile", "Third-party tile", "third_party_tile", R.drawable.metro_action_settings),
        QuickAction("settings", "All settings", Settings.ACTION_SETTINGS, R.drawable.metro_action_settings)
    )

    private val defaults = all.map { it.id }.filter { it != "third_party_tile" }
    private val preferences = "quick_actions"

    fun ordered(context: Context): List<QuickAction> {
        val stored = context.getSharedPreferences(preferences, Context.MODE_PRIVATE)
            .getString("order", null)?.split(',').orEmpty()
        val byId = all.associateBy { it.id }
        return (stored + defaults).distinct().mapNotNull(byId::get)
    }

    fun enabledIds(context: Context): Set<String> = context
        .getSharedPreferences(preferences, Context.MODE_PRIVATE)
        .getString("enabled", null)?.split(',')?.toSet() ?: defaults.toSet()

    fun save(context: Context, order: List<String>, enabled: Set<String>) {
        context.getSharedPreferences(preferences, Context.MODE_PRIVATE).edit()
            .putString("order", order.joinToString(","))
            .putString("enabled", enabled.joinToString(","))
            .apply()
    }

    fun visible(context: Context): List<QuickAction> {
        val enabled = enabledIds(context)
        return ordered(context).filter { it.id in enabled }
    }
}
