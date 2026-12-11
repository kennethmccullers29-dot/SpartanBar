package com.ken1dot.spartanbar

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import rikka.shizuku.Shizuku
import java.io.DataInputStream

internal object ShizukuBridge {
    private val args get() = Shizuku.UserServiceArgs(
        ComponentName("com.ken1dot.spartanbar", ShizukuCommandService::class.java.name)
    ).tag("spartanbar.commands").version(17).processNameSuffix("commands").daemon(false)
    private var remote: IShizukuCommandService? = null
    private val callbacks = mutableListOf<Triple<String, String?, (String) -> Unit>>()
    private val serviceWaiters = mutableListOf<(IShizukuCommandService?) -> Unit>()
    private val handler = Handler(Looper.getMainLooper())
    private var binding = false
    private var bindingAttempt = 0
    private var recentTaskJson = "[]"
    init {
        val resetConnection = {
            remote = null
            binding = false
            bindingAttempt++
            releaseUserService()
            finishPending("Shizuku connection was lost")
        }
        Shizuku.addBinderDeadListener { resetConnection() }
        Shizuku.addBinderReceivedListener { resetConnection() }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            remote = service?.let(IShizukuCommandService.Stub::asInterface)
            binding = false
            bindingAttempt++
            val waiters = serviceWaiters.toList()
            serviceWaiters.clear()
            waiters.forEach { runCatching { it(remote) } }
            val pending = callbacks.toList()
            callbacks.clear()
            pending.forEach { (action, argument, callback) ->
                val commandService = remote
                if (commandService == null) notify(callback, "Privileged service unavailable")
                else dispatch(commandService, action, argument, callback)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remote = null
            binding = false
            bindingAttempt++
            releaseUserService()
            finishPending("Privileged service disconnected")
        }
    }

    private fun releaseUserService() {
        runCatching { Shizuku.unbindUserService(args, connection, true) }
    }

    fun available(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun foregroundFullscreenState(callback: (Pair<String, Boolean>?) -> Unit) {
        if (!available()) { handler.post { callback(null) }; return }
        executeShell(listOf(listOf("sh", "-c",
            "dumpsys window -a | grep -E 'mCurrentFocus=|mSystemUiControllingWindow=|Window #[0-9]+ Window\\{|vsysui=|fl='")), { output ->
            val focus = Regex("mCurrentFocus=Window\\{([0-9a-f]+) u\\d+ ([^}]+)}")
                .find(output) ?: Regex("mSystemUiControllingWindow=Window\\{([0-9a-f]+) u\\d+ ([^}]+)}")
                    .find(output) ?: return@executeShell callback(null)
            val packageName = focus.groupValues[2].substringBefore('/')
            val token = Regex.escape(focus.groupValues[1])
            val window = Regex("Window #\\d+ Window\\{$token[^\\n]*\\}:([\\s\\S]*?)(?=\\n  Window #|\\z)")
                .find(output)?.groupValues?.get(1).orEmpty()
            val visibility = Regex("vsysui=([0-9a-fA-F]+)").find(window)
                ?.groupValues?.get(1)?.toIntOrNull(16) ?: 0
            val windowFlags = Regex("\\bfl=([0-9a-fA-F]+)").find(window)
                ?.groupValues?.get(1)?.toLongOrNull(16) ?: 0L
            val fullscreen = visibility and 0x4 != 0 || windowFlags and 0x400L != 0L
            callback(packageName to fullscreen)
        }, returnOutput = true)
    }

    /**
     * Fetches low-resolution native task snapshots through the persistent Shizuku user service. Each snapshot comes
     * back as a HardwareBuffer (fd-backed, so it doesn't hit the binder size limit), is copied into a small software
     * bitmap off the main thread, and the buffer is closed. Missing/secure/failed snapshots are simply absent.
     */
    /** [liveTaskId] is the app on screen right now: it gets a fresh snapshot, the rest use the cached ones. */
    fun captureTaskSnapshots(context: Context, taskIds: List<Int>, liveTaskId: Int? = null,
                             callback: (Map<Int, Bitmap>) -> Unit) {
        val ids = taskIds.filter { it > 0 }.distinct().take(8)
        if (ids.isEmpty() || !available()) { handler.post { callback(emptyMap()) }; return }
        val done = java.util.concurrent.atomic.AtomicBoolean()
        val finish = { result: Map<Int, Bitmap> -> handler.post { if (done.compareAndSet(false, true)) callback(result) } }
        handler.postDelayed({ if (done.compareAndSet(false, true)) callback(emptyMap()) }, 12_000)
        withService(context) { service ->
            if (service == null) { finish(emptyMap()); return@withService }
            Thread({
                val started = android.os.SystemClock.uptimeMillis()
                val previews = linkedMapOf<Int, Bitmap>()
                val errors = linkedSetOf<String>()
                ids.forEach { id ->
                    val live = if (id == liveTaskId) runCatching { service.takeTaskSnapshot(id) }
                        .onFailure { errors += "live: " + it.javaClass.simpleName }.getOrNull()
                        ?.takeIf { it.containsKey("buffer") || run { it.getString("error")?.let { e -> errors += e }; false } }
                        else null
                    val bundle = live ?: runCatching { service.getTaskSnapshot(id) }
                        .onFailure { errors += it.javaClass.simpleName + ": " + it.message }.getOrNull() ?: return@forEach
                    bundle.getString("error")?.let { errors += it }
                    @Suppress("DEPRECATION")
                    val buffer = bundle.getParcelable<android.hardware.HardwareBuffer>("buffer") ?: return@forEach
                    try {
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, null) ?: return@forEach
                        val copy = try { hardware.copy(Bitmap.Config.ARGB_8888, false) } finally { hardware.recycle() }
                            ?: return@forEach
                        val width = minOf(480, copy.width)
                        val height = (copy.height * width.toFloat() / copy.width).toInt().coerceAtLeast(1)
                        previews[id] = if (width < copy.width)
                            Bitmap.createScaledBitmap(copy, width, height, true).also { if (it !== copy) copy.recycle() }
                        else copy
                    } catch (error: Throwable) {
                        errors += "convert: " + error.javaClass.simpleName
                    } finally {
                        buffer.close()
                    }
                }
                android.util.Log.i("SpartanBarSnapshots", "native snapshots ${previews.size}/${ids.size} in " +
                    "${android.os.SystemClock.uptimeMillis() - started} ms" +
                    if (errors.isEmpty()) "" else " errors=" + errors.joinToString(" | ").take(400))
                finish(previews)
            }, "spartanbar-task-snapshots").apply { isDaemon = true; start() }
        }
    }

    /** Calls [block] on the main thread with the bound service, binding first if needed; null if unavailable. */
    private fun withService(context: Context, block: (IShizukuCommandService?) -> Unit) {
        handler.post {
            remote?.let { block(it); return@post }
            serviceWaiters += block
            if (binding) return@post
            try {
                binding = true
                val attempt = ++bindingAttempt
                Shizuku.bindUserService(args, connection)
                handler.postDelayed({
                    if (binding && bindingAttempt == attempt) {
                        binding = false
                        remote = null
                        bindingAttempt++
                        releaseUserService()
                        finishPending("Timed out starting the privileged command service")
                    }
                }, 12_000)
            } catch (_: Exception) {
                binding = false
                bindingAttempt++
                releaseUserService()
                finishPending("Couldn't start the privileged command service")
            }
        }
    }

    fun setNotificationPopupsHidden(context: Context, hidden: Boolean, callback: (String) -> Unit) {
        if (!available()) { notify(callback, "Shizuku+ or Shizuku access is unavailable"); return }
        val prefs = context.getSharedPreferences("shizuku", Context.MODE_PRIVATE)
        val samsung = android.os.Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        val edgeBackup = "original_edge_lighting_setting"
        val headsUpBackup = "original_heads_up_setting"

        fun update() {
            val commands = buildList {
                val headsUp = if (hidden) "0" else prefs.getString(headsUpBackup, "").orEmpty()
                add(notificationSetting("global", "heads_up_notifications_enabled", headsUp))
                if (samsung && prefs.contains(edgeBackup)) {
                    val edge = if (hidden) "0" else prefs.getString(edgeBackup, "").orEmpty()
                    add(notificationSetting("system", "edge_lighting", edge))
                }
            }
            executeShell(commands, callback)
        }

        if (hidden && samsung && !prefs.contains(edgeBackup)) {
            executeShell(listOf(listOf("settings", "--user", "current", "get", "system", "edge_lighting")), { value ->
                if (value !in setOf("0", "1", "null")) {
                    callback("Couldn't read One UI Edge lighting: ${value.take(120)}")
                } else {
                    prefs.edit().putString(edgeBackup, if (value == "null") "" else value).apply()
                    update()
                }
            }, returnOutput = true)
        } else update()
    }

    private fun notificationSetting(namespace: String, key: String, value: String): List<String> =
        listOf("settings", "--user", "current") + if (value.isEmpty())
            listOf("delete", namespace, key)
        else listOf("put", namespace, key, value)

    fun run(context: Context, action: String, requestedArgument: String? = null, callback: (String) -> Unit) {
        if (!available()) { notify(callback, "Shizuku+ or Shizuku access is unavailable"); return }
        val argument = requestedArgument
        if (action == "recent_tasks") {
            executeShell(listOf(listOf("dumpsys", "activity", "recents")), { result ->
                if (result.startsWith("Unable to")) callback(result)
                else {
                    recentTaskJson = parseRecentTasks(result)
                    callback(recentTaskJson)
                }
            }, returnOutput = true)
            return
        }
        if ((action == "move_task" || action == "remove_task") && isShizukuPlus(context)) {
            val ids = argument.orEmpty().split(',').mapNotNull(String::toIntOrNull)
            val tasks = runCatching { org.json.JSONArray(recentTaskJson) }.getOrNull()
            val task = if (ids.size == 2 && tasks != null) (0 until tasks.length())
                .asSequence().map(tasks::getJSONObject)
                .firstOrNull { it.optInt("taskId") == ids[0] && it.optInt("rootTaskId") == ids[1] }
            else null
            if (task == null) { notify(callback, "Recent task is no longer available"); return }
            if (action == "remove_task" && task.optBoolean("home")) {
                notify(callback, "The home screen cannot be closed here")
                return
            }
            val command = if (action == "remove_task") listOf("cmd", "activity", "stack", "remove", ids[1].toString())
            else {
                val pkg = task.optString("packageName")
                val cls = task.optString("activityName")
                if (cls.matches(Regex("[A-Za-z0-9_.$]+"))) listOf("cmd", "activity", "start-activity",
                    "--activity-reorder-to-front", "-n", "$pkg/$cls")
                else listOf("cmd", "activity", "stack", "move-task", ids[0].toString(), ids[1].toString(), "true")
            }
            executeShell(listOf(command), callback)
            return
        }
        shellCommands(action, argument)?.let { commands ->
            executeShell(commands, callback)
            return
        }
        remote?.let { service ->
            dispatch(service, action, argument, callback)
            return
        }
        callbacks += Triple(action, argument, callback)
        if (!binding) try {
            binding = true
            val attempt = ++bindingAttempt
            Shizuku.bindUserService(args, connection)
            handler.postDelayed({
                if (binding && bindingAttempt == attempt) {
                    binding = false
                    remote = null
                    bindingAttempt++
                    releaseUserService()
                    finishPending("Timed out starting the privileged command service")
                }
            }, 12_000)
        } catch (_: Exception) {
            binding = false
            bindingAttempt++
            releaseUserService()
            callbacks.toList().forEach { notify(it.third, "Couldn't start the privileged command service") }
            callbacks.clear()
        }
    }

    fun runShell(action: String, argument: String? = null, callback: (String) -> Unit) {
        if (!available()) { notify(callback, "Shizuku+ or Shizuku access is unavailable"); return }
        if (action != "click_tile" && argument !in setOf("true", "false")) {
            notify(callback, "Invalid toggle state")
            return
        }
        val enabled = if (argument == "true") "enable" else "disable"
        val command = when (action) {
            "wifi" -> listOf("cmd", "wifi", "set-wifi-enabled", if (argument == "true") "enabled" else "disabled")
            "cellular" -> listOf("svc", "data", enabled)
            "bluetooth" -> listOf("cmd", "bluetooth_manager", enabled)
            "airplane" -> listOf("cmd", "connectivity", "airplane-mode", enabled)
            "location" -> listOf("cmd", "location", "set-location-enabled", argument!!)
            "click_tile" -> {
                val component = argument.orEmpty()
                if (!component.matches(Regex("[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+"))) {
                    notify(callback, "Invalid Quick Settings tile component")
                    return
                }
                listOf("cmd", "statusbar", "click-tile", component)
            }
            else -> { notify(callback, "Unsupported Shizuku shell action"); return }
        }
        Thread({
            val result = runCatching {
                val method = Shizuku::class.java.getDeclaredMethod("newProcess",
                    Array<String>::class.java, Array<String>::class.java, String::class.java)
                method.isAccessible = true
                val process = method.invoke(null, command.toTypedArray(), null, null) as Process
                val errors = StringBuilder()
                val errorReader = Thread {
                    process.errorStream.bufferedReader().useLines { lines ->
                        errors.append(lines.joinToString("\n"))
                    }
                }.apply { start() }
                val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
                val exitCode = process.waitFor()
                errorReader.join()
                process.destroy()
                if (exitCode == 0) "OK" else errors.toString().ifBlank { output }
                    .ifBlank { "Command failed (exit $exitCode)" }.take(180)
            }.getOrElse { it.message ?: "Shizuku command failed" }
            handler.post { notify(callback, result) }
        }, "spartanbar-shell-command").apply { isDaemon = true; start() }
    }

    private fun shellCommands(action: String, argument: String?): List<List<String>>? {
        val enabled = if (argument == "true") "enable" else "disable"
        return when (action) {
            "hide_immersive" -> listOf(listOf("settings", "put", "global", "policy_control", "immersive.status=*"))
            "restore_immersive" -> listOf(if (argument.isNullOrEmpty())
                listOf("settings", "delete", "global", "policy_control")
            else listOf("settings", "put", "global", "policy_control", argument))
            "statusbar_flags" -> {
                val flags = argument.orEmpty().split(',').filter { it.isNotBlank() }
                if (flags.any { it !in setOf("system-icons", "home", "recents", "back", "search") })
                    return listOf(listOf("invalid-statusbar-flag"))
                listOf(listOf("cmd", "statusbar", "send-disable-flag", *flags.toTypedArray()))
            }
            "hide_icons" -> listOf(listOf("cmd", "statusbar", "send-disable-flag", "system-icons"))
            "show_icons" -> listOf(listOf("cmd", "statusbar", "send-disable-flag"))
            "wifi" -> listOf(listOf("cmd", "wifi", "set-wifi-enabled", if (argument == "true") "enabled" else "disabled"))
            "cellular" -> listOf(listOf("svc", "data", enabled))
            "bluetooth" -> listOf(listOf("cmd", "bluetooth_manager", enabled))
            "airplane" -> listOf(listOf("cmd", "connectivity", "airplane-mode", enabled))
            "location" -> listOf(listOf("cmd", "location", "set-location-enabled", argument ?: "false"))
            "click_tile" -> {
                val component = argument.orEmpty()
                if (!component.matches(Regex("[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+")))
                    return listOf(listOf("invalid-quick-settings-tile"))
                listOf(listOf("cmd", "statusbar", "click-tile", component))
            }
            else -> null
        }
    }

    private fun executeShell(commands: List<List<String>>, callback: (String) -> Unit,
                             returnOutput: Boolean = false) {
        Thread({
            val result = runCatching {
                var lastOutput = ""
                commands.forEach { command ->
                    if (command.first().startsWith("invalid-")) return@runCatching "Invalid Shizuku command"
                    val method = Shizuku::class.java.getDeclaredMethod("newProcess",
                        Array<String>::class.java, Array<String>::class.java, String::class.java)
                    method.isAccessible = true
                    val process = method.invoke(null, command.toTypedArray(), null, null) as Process
                    val errors = StringBuilder()
                    val errorReader = Thread {
                        process.errorStream.bufferedReader().useLines { lines -> errors.append(lines.joinToString("\n")) }
                    }.apply { start() }
                    val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
                    lastOutput = output
                    val exitCode = process.waitFor()
                    errorReader.join()
                    process.destroy()
                    if (exitCode != 0) return@runCatching errors.toString().ifBlank { output }
                        .ifBlank { "Command failed (exit $exitCode)" }.take(180)
                }
                if (returnOutput) lastOutput else "OK"
            }.getOrElse { it.message ?: "Shizuku command failed" }
            handler.post { notify(callback, result) }
        }, "spartanbar-shell-command").apply { isDaemon = true; start() }
    }

    private fun isShizukuPlus(context: Context) = runCatching {
        context.packageManager.getLaunchIntentForPackage("af.shizuku.plus.api") != null
    }.getOrDefault(false)

    private fun parseRecentTasks(output: String): String {
        val result = org.json.JSONArray()
        val lines = output.lines()
        val pattern = Regex("\\*\\s+Recent #(\\d+): Task\\{.*?#(\\d+) type=([^\\s]+) A=[^:]+:([^\\s}]+)")
        lines.forEachIndexed { index, line ->
            val match = pattern.find(line.trim()) ?: return@forEachIndexed
            val packageName = match.groupValues[4]
            if (packageName in setOf("com.ken1dot.spartanbar", "com.ken1dot.spartanlock", "com.android.systemui") ||
                !packageName.matches(Regex("[A-Za-z0-9_.]+"))) return@forEachIndexed
            val taskId = match.groupValues[2].toIntOrNull() ?: return@forEachIndexed
            val end = (index + 1 until lines.size).firstOrNull { lines[it].trim().startsWith("* Recent #") } ?: lines.size
            val block = lines.subList(index, end)
            val rootId = block.asSequence().mapNotNull {
                Regex("rootTaskId=(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull()
            }.firstOrNull() ?: taskId
            val component = block.asSequence().mapNotNull {
                Regex("(?:cmp=|ComponentInfo\\{|(?:origActivity|baseActivity)=\\{?)([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)")
                    .find(it)?.groupValues
            }.firstOrNull() ?: block.asSequence().mapNotNull {
                Regex("(?:mActivityComponent=|topActivity=\\{|realActivity=\\{)([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)")
                    .find(it)?.groupValues
            }.firstOrNull()
            result.put(org.json.JSONObject().put("taskId", taskId).put("rootTaskId", rootId)
                .put("packageName", packageName).put("activityName", component?.get(2))
                .put("home", match.groupValues[3] == "home"))
        }
        return result.toString()
    }

    private fun dispatch(
        service: IShizukuCommandService,
        action: String,
        argument: String?,
        callback: (String) -> Unit
    ) {
        val completed = java.util.concurrent.atomic.AtomicBoolean()
        val timeout = Runnable {
            if (completed.compareAndSet(false, true))
                notify(callback, "Privileged command timed out")
        }
        handler.postDelayed(timeout, 15_000)
        Thread({
            val result = runCatching { service.run(action, argument) }
                .getOrElse { it.message ?: "Privileged command failed" }
            handler.post {
                if (completed.compareAndSet(false, true)) {
                    handler.removeCallbacks(timeout)
                    notify(callback, result)
                }
            }
        }, "spartanbar-command").apply { isDaemon = true }.start()
    }

    private fun finishPending(result: String) {
        val waiters = serviceWaiters.toList()
        serviceWaiters.clear()
        waiters.forEach { runCatching { it(null) } }
        val pending = callbacks.toList()
        callbacks.clear()
        pending.forEach { notify(it.third, result) }
    }

    private fun notify(callback: (String) -> Unit, result: String) {
        runCatching { callback(result) }
    }
}
