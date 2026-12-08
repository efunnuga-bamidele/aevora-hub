package org.aevora.agent.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import org.aevora.agent.link.ChatGptHandoff
import org.aevora.agent.link.HandoffNotices

/**
 * The hand-off's notifications: one ongoing "waiting" notification per placed prompt, whose
 * Bring back action opens [BringBackActivity] for that hand-off. It names no prompt or reply.
 * [onGrantChange] refreshes the agent's persistent notification, which shows a Full control grant
 * with a countdown; it runs again when the grant expires so the line goes away.
 */
class HandoffNotifier(
    private val context: Context,
    private val expiresAt: () -> Long?,
    private val onGrantChange: () -> Unit,
) : HandoffNotices {
    private val main = Handler(Looper.getMainLooper())
    private val nm get() = context.getSystemService(NotificationManager::class.java)

    override fun waiting(handoffId: String) {
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "ChatGPT hand-off", NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, BringBackActivity::class.java)
            .putExtra(BringBackActivity.EXTRA_HANDOFF_ID, handoffId)
            .setIdentifier(handoffId) // one PendingIntent per hand-off
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val bring = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_send)
            .setContentTitle(WAITING_TEXT)
            .setStyle(Notification.BigTextStyle().bigText(WAITING_TEXT))
            .setContentIntent(bring)
            .setOngoing(true)
            .setTimeoutAfter(ChatGptHandoff.WAIT_S * 1000)
            .addAction(Notification.Action.Builder(null, "Bring back", bring).build())
            .build()
        nm.notify(handoffId, NOTIFICATION_ID, notification)
    }

    override fun dismiss(handoffId: String) = nm.cancel(handoffId, NOTIFICATION_ID)

    override fun grantChanged() {
        main.removeCallbacksAndMessages(EXPIRY)
        main.post { onGrantChange() }
        expiresAt()?.let { at ->
            val delayMs = (at * 1000 - System.currentTimeMillis()).coerceAtLeast(0) + 500
            main.postDelayed({ onGrantChange() }, EXPIRY, delayMs)
        }
    }

    companion object {
        const val WAITING_TEXT = "ChatGPT hand-off waiting — tap Bring back when the reply is ready"
        private const val CHANNEL = "chatgpt_handoff"
        private const val NOTIFICATION_ID = 3
        private val EXPIRY = Any()
    }
}
