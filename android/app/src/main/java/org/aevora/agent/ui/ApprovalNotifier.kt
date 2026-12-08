package org.aevora.agent.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.aevora.agent.guardian.ApprovalCard
import org.aevora.agent.link.Clock

/**
 * Shows the current approval card: a heads-up notification on the "Approvals" channel that opens
 * [ApprovalActivity], with a full-screen intent too when Android allows one. The card itself is
 * never answered from the notification. The notification names no action, app or text, so it
 * shows nothing on the lock screen whatever the owner's lock-screen settings are; the details are
 * in [ApprovalActivity] once the device is unlocked.
 */
class ApprovalNotifier(private val context: Context, private val current: () -> ApprovalCard?) {
    private val state = MutableStateFlow<ApprovalCard?>(null)

    /** The card on screen now, for [ApprovalActivity]. */
    val card: StateFlow<ApprovalCard?> get() = state

    @Synchronized
    fun changed() {
        val next = current()
        state.value = next
        val nm = context.getSystemService(NotificationManager::class.java)
        if (next == null) {
            nm.cancel(NOTIFICATION_ID)
            return
        }
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Approvals", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, ApprovalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val waitMs = (next.deadline - Clock.SYSTEM.now()).coerceAtLeast(1) * 1000
        val title = next.locked(Build.MODEL).title
        val lockScreen = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .build()
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(lockScreen)
            .setContentIntent(open)
            .setOngoing(true)
            .setTimeoutAfter(waitMs)
        if (Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()) builder.setFullScreenIntent(open, true)
        nm.notify(NOTIFICATION_ID, builder.build())
    }

    private companion object {
        const val CHANNEL = "approvals"
        const val NOTIFICATION_ID = 2
    }
}
