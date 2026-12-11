package com.ken1dot.spartanbar

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Entry point launched with Shizuku's shell identity; stdout is a binary task-id/length/JPEG stream. */
object TaskSnapshotShell {
    // Runs as `app_process` under the shell user, where hidden APIs are allowed.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    @JvmStatic
    fun main(args: Array<String>) {
        val output = DataOutputStream(System.out)
        try {
            val taskIds = args.firstOrNull().orEmpty().split(',').mapNotNull(String::toIntOrNull).take(8)
            val activityTaskManager = Class.forName("android.app.ActivityTaskManager")
            val service = activityTaskManager.getDeclaredMethod("getService").invoke(null)
            val snapshotManager = service.javaClass.getMethod("getTaskSnapshotManager").invoke(service)
            val methods = snapshotManager.javaClass.methods.filter { it.name.contains("Snapshot", true) }
            val carouselSnapshot = methods.firstOrNull {
                it.name == "getTaskSnapshotForCarousel" && it.parameterTypes.contentEquals(
                    arrayOf(Int::class.javaPrimitiveType))
            }
            val getSnapshot = methods.firstOrNull {
                it.name == "getTaskSnapshot" && it.parameterTypes.size == 3
            } ?: error("TaskSnapshot API is unavailable")
            taskIds.forEach { id ->
                val snapshot = runCatching { getSnapshot.invoke(snapshotManager, id, -1L, 2) }.getOrNull()
                    ?.takeIf(::hasValidBuffer)
                    ?: runCatching { getSnapshot.invoke(snapshotManager, id, -1L, 1) }.getOrNull()
                        ?.takeIf(::hasValidBuffer)
                    ?: carouselSnapshot?.let { runCatching { it.invoke(snapshotManager, id) }.getOrNull() }
                val jpeg = runCatching { snapshotJpeg(snapshot) }.getOrNull()
                output.writeInt(id)
                output.writeInt(jpeg?.size ?: 0)
                jpeg?.let(output::write)
            }
        } catch (error: Throwable) {
            System.err.println(error.message ?: error.javaClass.simpleName)
        } finally {
            output.writeInt(-1)
            output.flush()
        }
    }

    private fun hasValidBuffer(snapshot: Any) = runCatching {
        snapshot.javaClass.getMethod("isBufferValid").invoke(snapshot) as Boolean
    }.getOrDefault(false)

    private fun snapshotJpeg(snapshot: Any?): ByteArray? {
        snapshot ?: return null
        // One UI can leave getHardwareBuffer() null while its TaskSnapshot still owns a live buffer.
        val buffer = (snapshot.javaClass.getMethod("getHardwareBuffer").invoke(snapshot) as? HardwareBuffer)
            ?: runCatching {
                snapshot.javaClass.getDeclaredField("mSnapshot").apply { isAccessible = true }
                    .get(snapshot) as? HardwareBuffer
            }.getOrNull() ?: return null
        val colorSpace = snapshot.javaClass.getMethod("getColorSpace").invoke(snapshot) as? ColorSpace
        val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
        val rawBitmap = try { hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false) }
        finally { hardwareBitmap?.recycle(); buffer.close() } ?: return null
        // Native snapshots contain only the app window (no SpartanBar overlays). Content insets are not a reliable
        // "chrome" signal for edge-to-edge apps, so keep the whole snapshot rather than cutting app content.
        val bitmap = rawBitmap
        val width = minOf(480, bitmap.width)
        val height = (bitmap.height * width.toFloat() / bitmap.width).toInt().coerceAtLeast(1)
        val scaled = if (width < bitmap.width) Bitmap.createScaledBitmap(bitmap, width, height, true) else bitmap
        try {
            return ByteArrayOutputStream().use { bytes ->
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 80, bytes)) null else bytes.toByteArray()
            }
        } finally {
            if (scaled !== bitmap) bitmap.recycle()
            scaled.recycle()
        }
    }
}
