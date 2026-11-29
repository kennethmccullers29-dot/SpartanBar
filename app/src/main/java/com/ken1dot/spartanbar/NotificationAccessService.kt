package com.ken1dot.spartanbar

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class NotificationAccessService : NotificationListenerService() {
    private val postedContent = mutableMapOf<String, ToastContent>()

    companion object {
        var instance: NotificationAccessService? = null
            private set
        var onChanged: (() -> Unit)? = null
        var onPosted: ((StatusBarNotification) -> Unit)? = null

        private val mainHandler = Handler(Looper.getMainLooper())
        private fun notifyChanged() {
            mainHandler.post { onChanged?.invoke() }
        }

        fun openNotification(context: Context, sbn: StatusBarNotification): Boolean {
            val intent = sbn.notification.contentIntent ?: return false
            val options = if (Build.VERSION.SDK_INT >= 34) {
                ActivityOptions.makeBasic().apply {
                    pendingIntentBackgroundActivityStartMode =
                        if (Build.VERSION.SDK_INT >= 36) {
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                        } else {
                            @Suppress("DEPRECATION")
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                        }
                }.toBundle()
            } else null
            return try {
                intent.send(context, 0, null, null, null, null, options)
                true
            } catch (_: PendingIntent.CanceledException) {
                false
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        postedContent.clear()
        try {
            activeNotifications.orEmpty().forEach { postedContent[it.key] = ToastContent.from(it.notification) }
        } catch (_: SecurityException) {
            // Access can be revoked during listener startup.
        }
        instance = this
        notifyChanged()
    }

    override fun onListenerDisconnected() {
        instance = null
        postedContent.clear()
        notifyChanged()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) {
            val content = ToastContent.from(sbn.notification)
            val previous = postedContent.put(sbn.key, content)
            val silentUpdate = previous != null &&
                sbn.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0
            if (previous != content && !silentUpdate) onPosted?.invoke(sbn)
        }
        notifyChanged()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null) postedContent.remove(sbn.key)
        notifyChanged()
    }

    private data class ToastContent(val title: String?, val body: String?, val messageTime: Long?) {
        companion object {
            fun from(notification: Notification): ToastContent {
                val extras = notification.extras
                val latestMessage = androidx.core.app.NotificationCompat.MessagingStyle
                    .extractMessagingStyleFromNotification(notification)?.messages?.lastOrNull()
                val body = listOf(Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)
                    .firstNotNullOfOrNull { extras.getCharSequence(it)?.toString()?.takeIf(String::isNotBlank) }
                    ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n")
                return ToastContent(
                    extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                    latestMessage?.text?.toString() ?: body,
                    latestMessage?.timestamp
                )
            }
        }
    }

    fun dismissNotifications(keys: Array<String>) {
        if (keys.isEmpty()) return
        val requested = keys.toSet()
        try {
            val dismissible = activeNotifications.orEmpty().filter {
                it.key in requested && it.packageName != packageName &&
                    NotificationDismissal.canDismiss(it.isClearable, it.notification.flags)
            }.map { it.key }.toTypedArray()
            if (dismissible.isNotEmpty()) cancelNotifications(dismissible)
        } catch (_: SecurityException) {
            // Notification access may have been revoked during a dismissal animation.
        }
    }

    /**
     * Whether a posted notification should drop a banner: it must get through Do Not Disturb and be a channel
     * the app marked as alerting (default importance or higher). Silent/low channels only show in the Action Center.
     */
    fun shouldAlert(sbn: StatusBarNotification): Boolean {
        val ranking = Ranking()
        val found = try {
            currentRanking?.getRanking(sbn.key, ranking) == true
        } catch (_: SecurityException) {
            false
        }
        if (!found) return true
        if (!ranking.matchesInterruptionFilter()) return false
        val importance = ranking.importance
        return importance == android.app.NotificationManager.IMPORTANCE_UNSPECIFIED ||
            importance >= android.app.NotificationManager.IMPORTANCE_DEFAULT
    }

    fun liveActivityNotifications(): List<StatusBarNotification> =
        try {
            activeNotifications.orEmpty().filter { it.packageName != packageName }
        } catch (_: SecurityException) {
            emptyList()
        }

    fun visibleNotifications(): List<StatusBarNotification> =
        try {
            activeNotifications.orEmpty()
                .filter {
                    it.packageName != packageName &&
                        it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY == 0
                }
                .sortedByDescending { it.postTime }
        } catch (_: SecurityException) {
            emptyList()
        }
}
