package com.ken1dot.spartanbar

import android.content.Context
import android.content.ComponentName
import android.os.IBinder
import org.json.JSONArray
import org.json.JSONObject

class ShizukuCommandService : IShizukuCommandService.Stub {
    private var statusBarManager: Any? = null

    constructor() : super()

    constructor(context: Context) : super() {
        statusBarManager = context.getSystemService(Context.STATUS_BAR_SERVICE)
    }

    /**
     * Returns a cached low-resolution native snapshot for [taskId] as {"buffer": HardwareBuffer} or {"error": String}.
     * Runs as the Shizuku (shell) identity, which holds READ_FRAME_BUFFER. Never forces a new capture.
     * Method shapes differ between AOSP versions/One UI, so the available overloads are probed by signature.
     */
    // Runs in the Shizuku shell process, where hidden APIs are allowed.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    override fun getTaskSnapshot(taskId: Int): android.os.Bundle {
        val out = android.os.Bundle()
        try {
            val atm = Class.forName("android.app.ActivityTaskManager").getDeclaredMethod("getService").invoke(null)
                ?: return out.apply { putString("error", "ActivityTaskManager service unavailable") }
            val targets = buildList<Any> {
                runCatching { atm.javaClass.getMethod("getTaskSnapshotManager").invoke(atm) }.getOrNull()?.let(::add)
                add(atm)
            }
            val tried = mutableListOf<String>()
            for (target in targets) for (method in target.javaClass.methods.filter { it.name == "getTaskSnapshot" }) {
                val types = method.parameterTypes
                val shape = types.joinToString(",") { it.simpleName }
                val argSets: List<Array<Any?>> = when {
                    types.contentEquals(arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)) ->
                        listOf(arrayOf(taskId, true), arrayOf(taskId, false))
                    types.contentEquals(arrayOf(Int::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType)) -> listOf(arrayOf(taskId, -1L, 2), arrayOf(taskId, -1L, 1))
                    types.contentEquals(arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType)) -> listOf(arrayOf(taskId, true, false))
                    else -> { tried += "skip(" + shape + ")"; emptyList() }
                }
                for (callArgs in argSets) {
                    val snapshot = try { method.invoke(target, *callArgs) } catch (error: java.lang.reflect.InvocationTargetException) {
                        tried += shape + ":" + (error.targetException?.javaClass?.simpleName ?: "error"); null
                    } ?: continue
                    val buffer = snapshotBuffer(snapshot)
                    if (buffer != null && !buffer.isClosed) {
                        out.putParcelable("buffer", buffer)
                        return out
                    }
                    tried += shape + ":nobuffer"
                }
            }
            out.putString("error", "no snapshot for $taskId [" + tried.joinToString(";").take(240) + "]")
        } catch (error: Throwable) {
            out.putString("error", (error.javaClass.simpleName + ": " + error.message).take(240))
        }
        return out
    }

    /**
     * Asks the system to snapshot the task's window now, the way Android's own Recents does for the app
     * you are leaving. Cached snapshots only exist once a task has gone to the background, so this is the
     * only way the app you are in gets a current picture. Shell holds READ_FRAME_BUFFER, which this needs.
     */
    @android.annotation.SuppressLint("BlockedPrivateApi")
    override fun takeTaskSnapshot(taskId: Int): android.os.Bundle {
        val out = android.os.Bundle()
        try {
            val atm = Class.forName("android.app.ActivityTaskManager").getDeclaredMethod("getService").invoke(null)
                ?: return out.apply { putString("error", "ActivityTaskManager service unavailable") }
            val tried = mutableListOf<String>()
            // Android 17 moved snapshots to a separate snapshot manager; older versions keep them on the ATM.
            val targets = buildList<Any> {
                runCatching { atm.javaClass.getMethod("getTaskSnapshotManager").invoke(atm) }.getOrNull()?.let(::add)
                add(atm)
            }
            for (target in targets) for (method in target.javaClass.methods.filter { it.name == "takeTaskSnapshot" }) {
                val types = method.parameterTypes
                val shape = types.joinToString(",") { it.simpleName }
                val argSets: List<Array<Any?>> = when {
                    types.contentEquals(arrayOf(Int::class.javaPrimitiveType)) -> listOf(arrayOf(taskId))
                    types.contentEquals(arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)) ->
                        listOf(arrayOf(taskId, true), arrayOf(taskId, false))
                    // Android 17: (taskId, three undocumented flags). Try every combination, full-resolution-ish first.
                    types.size == 4 && types[0] == Int::class.javaPrimitiveType &&
                        types.drop(1).all { it == Boolean::class.javaPrimitiveType } ->
                        listOf(0b000, 0b100, 0b001, 0b101, 0b010, 0b110, 0b011, 0b111).map { bits ->
                            arrayOf<Any?>(taskId, bits and 0b100 != 0, bits and 0b010 != 0, bits and 0b001 != 0)
                        }
                    else -> { tried += "skip($shape)"; emptyList() }
                }
                for (args in argSets) {
                    val label = shape + "/" + args.drop(1).joinToString()
                    val snapshot = try { method.invoke(target, *args) } catch (error: java.lang.reflect.InvocationTargetException) {
                        tried += label + ":" + (error.targetException?.javaClass?.simpleName ?: "error"); null
                    } ?: run { tried += "$label:null"; null } ?: continue
                    val buffer = snapshotBuffer(snapshot)
                    if (buffer != null && !buffer.isClosed) {
                        android.util.Log.i("SpartanBarSnapshots", "live snapshot ok via $label after " + tried.size + " misses")
                        return out.apply { putParcelable("buffer", buffer) }
                    }
                    tried += "$label:nobuffer"
                }
            }
            if (targets.none { t -> t.javaClass.methods.any { it.name == "takeTaskSnapshot" } })
                tried += "no takeTaskSnapshot in " + targets.joinToString { it.javaClass.simpleName } + "; snapshot methods: " +
                    targets.flatMap { t -> t.javaClass.methods.filter { "napshot" in it.name }
                        .map { it.name + "(" + it.parameterTypes.joinToString(",") { p -> p.simpleName } + ")" } }.distinct()
            out.putString("error", "no live snapshot for $taskId [" + tried.joinToString(";").take(240) + "]")
        } catch (error: Throwable) {
            out.putString("error", (error.javaClass.simpleName + ": " + error.message).take(240))
        }
        return out
    }

    private fun snapshotBuffer(snapshot: Any): android.hardware.HardwareBuffer? = runCatching {
        snapshot.javaClass.getMethod("getHardwareBuffer").invoke(snapshot) as? android.hardware.HardwareBuffer
    }.getOrNull() ?: runCatching {
        // Existing One UI observation: getHardwareBuffer() can be null while the parcelled
        // TaskSnapshot still holds its buffer in mSnapshot.
        snapshot.javaClass.getDeclaredField("mSnapshot").apply { isAccessible = true }
            .get(snapshot) as? android.hardware.HardwareBuffer
    }.getOrNull()

    override fun run(action: String, argument: String?): String {
        return try {
            when (action) {
            "hide_notification_popups" -> {
                val peekResult = setNotificationPeekingDisabled(true)
                if (peekResult != "OK") peekResult
                else runCommand(listOf("settings", "put", "global", "heads_up_notifications_enabled", "0"))
                    .also { if (it != "OK") setNotificationPeekingDisabled(false) }
            }
            "restore_notification_popups" -> {
                val peekResult = setNotificationPeekingDisabled(false)
                if (peekResult != "OK") return peekResult
                val settingResult = if (readSetting("heads_up_notifications_enabled") != "0") "OK"
                else runCommand(if (argument.isNullOrEmpty())
                    listOf("settings", "delete", "global", "heads_up_notifications_enabled")
                else listOf("settings", "put", "global", "heads_up_notifications_enabled", argument))
                if (settingResult != "OK") setNotificationPeekingDisabled(true)
                settingResult
            }
            "recent_tasks" -> listRecentTasks()
            "move_task" -> taskCommand(argument, remove = false)
            "remove_task" -> taskCommand(argument, remove = true)
                else -> runCommand(when (action) {
                    "hide_immersive" -> listOf("settings", "put", "global", "policy_control", "immersive.status=*")
                    "restore_immersive" -> {
                        if (readSetting("policy_control") != "immersive.status=*") return "OK"
                        if (argument.isNullOrEmpty()) listOf("settings", "delete", "global", "policy_control")
                        else listOf("settings", "put", "global", "policy_control", argument)
                    }
                    "hide_icons" -> listOf("cmd", "statusbar", "send-disable-flag", "system-icons")
                    "show_icons" -> listOf("cmd", "statusbar", "send-disable-flag")
                    "statusbar_flags" -> {
                        val flags = argument.orEmpty().split(',').filter { it.isNotBlank() }
                        if (flags.any { it !in setOf(
                                "system-icons", "home", "recents", "back", "search", "notification-peek") })
                            return "Invalid status bar flag"
                        listOf("cmd", "statusbar", "send-disable-flag", *flags.toTypedArray())
                    }
                    "wifi" -> listOf("cmd", "wifi", "set-wifi-enabled", argument.enabled())
                    "cellular" -> listOf("svc", "data", argument.enabled())
                    "bluetooth" -> listOf("cmd", "bluetooth_manager", argument.enabled())
                    "airplane" -> listOf("cmd", "connectivity", "airplane-mode", argument.enabled())
                    "location" -> listOf("cmd", "location", "set-location-enabled", argument ?: "false")
                    "click_tile" -> {
                        val component = argument.orEmpty()
                        if (!component.matches(Regex("[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+")))
                            return "Invalid Quick Settings tile component"
                        listOf("cmd", "statusbar", "click-tile", component)
                    }
                    else -> return "Unsupported Shizuku action"
                })
            }
        } catch (error: Exception) {
            (error.message ?: error.javaClass.simpleName).take(180)
        }
    }

    private fun runCommand(command: List<String>): String {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        val exitCode = process.waitFor()
        return if (exitCode == 0) "OK"
        else output.ifBlank { "Command failed (exit $exitCode)" }.take(180)
    }

    private fun listRecentTasks(): String {
        return try {
            val process = ProcessBuilder("dumpsys", "activity", "recents").redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.waitFor() != 0) return "Unable to read Android recent tasks"
            val result = JSONArray()
            val lines = output.lines()
            val pattern = Regex("\\*\\s+Recent #(\\d+): Task\\{.*?#(\\d+) type=([^\\s]+) A=[^:]+:([^\\s}]+)")
            lines.forEachIndexed { index, line ->
                val match = pattern.find(line.trim()) ?: return@forEachIndexed
                val packageName = match.groupValues[4]
                if (packageName == "com.ken1dot.spartanbar" || packageName == "com.ken1dot.spartanlock" ||
                    packageName == "com.android.systemui" || !packageName.matches(Regex("[A-Za-z0-9_.]+")))
                    return@forEachIndexed
                val taskId = match.groupValues[2].toIntOrNull() ?: return@forEachIndexed
                val blockEnd = (index + 1 until lines.size).firstOrNull {
                    lines[it].trim().startsWith("* Recent #")
                } ?: lines.size
                val rootTaskId = (index + 1 until blockEnd).asSequence()
                    .mapNotNull { Regex("rootTaskId=(\\d+)").find(lines[it])?.groupValues?.get(1)?.toIntOrNull() }
                    .firstOrNull() ?: taskId
                val detailLines = lines.subList(index, blockEnd)
                val component = detailLines.asSequence().mapNotNull {
                    Regex("(?:cmp=|ComponentInfo\\{|(?:origActivity|baseActivity)=\\{?)([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)")
                        .find(it)?.groupValues
                }.firstOrNull() ?: detailLines.asSequence().mapNotNull {
                    Regex("(?:mActivityComponent=|topActivity=\\{|realActivity=\\{)([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)")
                        .find(it)?.groupValues
                }.firstOrNull()
                result.put(JSONObject()
                    .put("taskId", taskId)
                    .put("rootTaskId", rootTaskId)
                    .put("packageName", packageName)
                    .put("activityName", component?.get(2))
                    .put("home", match.groupValues[3] == "home"))
            }
            result.toString()
        } catch (error: Exception) {
            error.message ?: "Unable to read Android recent tasks"
        }
    }

    private fun taskCommand(argument: String?, remove: Boolean): String {
        val ids = argument.orEmpty().split(',').mapNotNull { it.toIntOrNull() }
        if (ids.size != 2) return "Invalid recent task"
        val (taskId, rootTaskId) = ids
        val tasks = runCatching { JSONArray(listRecentTasks()) }.getOrNull()
            ?: return "Unable to verify recent task"
        val knownTask = (0 until tasks.length()).asSequence().map(tasks::getJSONObject)
            .firstOrNull { it.optInt("taskId") == taskId && it.optInt("rootTaskId") == rootTaskId }
            ?: return "Recent task is no longer available"
        if (remove && knownTask.optBoolean("home")) return "The home screen cannot be closed here"
        if (remove) return runCommand(listOf("cmd", "activity", "stack", "remove", rootTaskId.toString()))
        val packageName = knownTask.optString("packageName")
        val activityName = knownTask.optString("activityName")
        if (activityName.matches(Regex("[A-Za-z0-9_.$]+"))) {
            val result = runCommand(listOf("cmd", "activity", "start-activity",
                "--activity-reorder-to-front", "-n", "$packageName/$activityName"))
            if (result == "OK") return result
        }
        return runCommand(listOf("cmd", "activity", "stack", "move-task",
            taskId.toString(), rootTaskId.toString(), "true"))
    }

    private fun setNotificationPeekingDisabled(disabled: Boolean): String = try {
        val manager = statusBarManager ?: return "Shizuku status bar service unavailable"
        manager.javaClass.getMethod("disable", Int::class.javaPrimitiveType)
            .invoke(manager, if (disabled) 0x00040000 else 0)
        "OK"
    } catch (error: Exception) {
        (error.cause?.message ?: error.message ?: "Unable to change notification pop-ups").take(180)
    }

    private fun String?.enabled() = if (this == "true") "enable" else "disable"

    private fun readSetting(name: String): String = try {
        val process = ProcessBuilder("settings", "get", "global", name).redirectErrorStream(true).start()
        val value = process.inputStream.bufferedReader().use { it.readLine().orEmpty() }
        process.waitFor()
        value
    } catch (_: Exception) { "" }

    override fun destroy() = System.exit(0)

}
