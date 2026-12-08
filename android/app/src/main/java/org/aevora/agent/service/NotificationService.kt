package org.aevora.agent.service

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import org.aevora.agent.link.DeviceNotification
import org.aevora.agent.link.NotificationAccess
import org.aevora.agent.link.NotificationSource

/**
 * Notification access for `list_notifications`. It only reads the active notifications when the
 * tool runs; it keeps nothing and reacts to no posting.
 */
class NotificationService : NotificationListenerService() {
    override fun onListenerConnected() {
        connected = this
    }

    override fun onListenerDisconnected() {
        if (connected === this) connected = null
    }

    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var connected: NotificationService? = null
            private set

        fun component(context: Context) = ComponentName(context, NotificationService::class.java)

        fun accessGranted(context: Context): Boolean =
            context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component(context))

        /** Off, granted but unbound, or on; does not ask Android to rebind. */
        fun state(context: Context): NotificationAccess = when {
            !accessGranted(context) -> NotificationAccess.OFF
            connected == null -> NotificationAccess.NOT_STARTED
            else -> NotificationAccess.ON
        }

        fun restart(context: Context) = NotificationListenerService.requestRebind(component(context))
    }
}

class AndroidNotificationSource(private val context: Context) : NotificationSource {
    override fun state(): NotificationAccess {
        if (!NotificationService.accessGranted(context)) return NotificationAccess.OFF
        if (NotificationService.connected == null) {
            NotificationListenerService.requestRebind(NotificationService.component(context))
            return NotificationAccess.NOT_STARTED
        }
        return NotificationAccess.ON
    }

    override fun active(): List<DeviceNotification> {
        val service = NotificationService.connected ?: return emptyList()
        val pm = context.packageManager
        val labels = HashMap<String, String>()
        return service.activeNotifications.orEmpty()
            .filter { it.packageName != context.packageName } // our own link and approval notifications
            .map { sbn ->
                val extras = sbn.notification.extras
                val label = labels.getOrPut(sbn.packageName) {
                    try {
                        pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
                    } catch (e: PackageManager.NameNotFoundException) {
                        sbn.packageName
                    }
                }
                DeviceNotification(
                    packageName = sbn.packageName,
                    appLabel = label,
                    postedAt = sbn.postTime / 1000,
                    title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
                    text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
                        ?.toString().orEmpty(),
                    key = sbn.key,
                )
            }
    }
}
