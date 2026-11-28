package com.ken1dot.spartanbar

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.content.pm.PackageManager

/** Live overlay availability for companion apps signed with the same key. */
internal object StatusBarBridgeState {
    val URI: Uri = Uri.parse("content://com.ken1dot.spartanbar.state/overlay")
    @Volatile var active = false
        private set

    fun setActive(context: Context, value: Boolean) {
        if (active == value) return
        active = value
        context.contentResolver.notifyChange(URI, null)
    }

    /** Bottom edge (px) of everything SpartanBar draws at the top: bar, plus call/live strip. */
    @Volatile var insetPx = 0
        private set

    fun setInset(context: Context, px: Int) {
        if (insetPx == px) return
        insetPx = px
        context.contentResolver.notifyChange(URI, null)
    }
}

class StatusBarStateProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        if (uri != StatusBarBridgeState.URI) return null
        return MatrixCursor(arrayOf("active", "inset")).apply {
            addRow(arrayOf(if (StatusBarBridgeState.active) 1 else 0, StatusBarBridgeState.insetPx))
            context?.contentResolver?.let { setNotificationUri(it, uri) }
        }
    }
    override fun getType(uri: Uri): String? =
        if (uri == StatusBarBridgeState.URI) "vnd.android.cursor.item/vnd.spartanbar.overlay" else null
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val app = context ?: return null
        if (app.checkCallingPermission("com.ken1dot.spartanbar.permission.SET_APPEARANCE") !=
            PackageManager.PERMISSION_GRANTED) throw SecurityException("Caller is not a Spartan companion app")
        val preferences = app.getSharedPreferences("quick_actions", Context.MODE_PRIVATE)
        val defaults = QuickActions.all.joinToString(",") { it.id }
        return when (method) {
            "get_quick_actions" -> Bundle().apply {
                putString("order", preferences.getString("order", defaults))
                putString("enabled", preferences.getString("enabled", defaults))
                putString("quick_tile_component", preferences.getString("quick_tile_component", ""))
                putString("quick_tile_label", preferences.getString("quick_tile_label", ""))
                putBoolean("configured", preferences.contains("order") || preferences.contains("enabled"))
            }
            "set_quick_tile" -> {
                val component = extras?.getString("component").orEmpty()
                val label = extras?.getString("label").orEmpty()
                val isInstalledTile = component.isNotEmpty() && app.packageManager.queryIntentServices(
                    android.content.Intent("android.service.quicksettings.action.QS_TILE"), 0
                ).any { resolve ->
                    val service = resolve.serviceInfo
                    service.permission == "android.permission.BIND_QUICK_SETTINGS_TILE" &&
                        android.content.ComponentName(service.packageName, service.name).flattenToString() == component
                }
                if (component.isNotEmpty() && !isInstalledTile) return Bundle().apply { putBoolean("saved", false) }
                preferences.edit().putString("quick_tile_component", component)
                    .putString("quick_tile_label", label).apply()
                Bundle().apply { putBoolean("saved", true) }
            }
            "set_quick_actions" -> {
                val order = extras?.getString("order") ?: return null
                val enabled = extras.getString("enabled") ?: return null
                val ids = QuickActions.all.map { it.id }.toSet()
                val orderedIds = order.split(',')
                val enabledIds = enabled.split(',').filter { it.isNotEmpty() }.toSet()
                if (orderedIds.size != ids.size || orderedIds.toSet() != ids ||
                    enabledIds.any { it !in ids }) return Bundle().apply { putBoolean("saved", false) }
                preferences.edit().putString("order", order).putString("enabled", enabled).apply()
                app.contentResolver.notifyChange(Uri.parse("content://com.ken1dot.spartanbar.state/quick_actions"), null)
                Bundle().apply { putBoolean("saved", true) }
            }
            else -> null
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
