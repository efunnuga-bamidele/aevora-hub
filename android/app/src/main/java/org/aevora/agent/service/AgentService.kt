package org.aevora.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import org.aevora.agent.AgentApplication
import org.aevora.agent.MainActivity
import org.aevora.agent.device.AndroidDeviceStatus
import org.aevora.agent.link.Clock
import org.aevora.agent.link.ExecutorScheduler
import org.aevora.agent.link.HubLink
import org.aevora.agent.link.LinkSlot
import org.aevora.agent.link.LinkState
import org.aevora.agent.link.OkHttpSockets

/**
 * Foreground service holding the [HubLink], in a [LinkSlot] so that a Stop or kill arriving while
 * the link is still starting leaves no link open. Refuses to run while the kill switch is on.
 */
class AgentService : Service() {
    private var slot: LinkSlot? = null
    private var scheduler: ExecutorScheduler? = null
    private val app get() = application as AgentApplication

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService() requires startForeground() promptly, even when we then refuse.
        val shown = build(this, app.linkState.value)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, shown, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, shown)
        }
        if (slot != null) return START_STICKY
        val worker = ExecutorScheduler()
        scheduler = worker
        val next = LinkSlot { makeLink(worker) }
        slot = next
        app.linkSlot = next
        worker.schedule(0) { startLink(next) }
        return START_STICKY
    }

    private fun startLink(slot: LinkSlot) {
        if (app.store.kill || app.store.pairing == null) {
            Log.i(TAG, "not starting: kill switch on or not paired")
            stopSelf()
            return
        }
        app.deviceKey // load the Keystore key before taking the slot's lock
        if (!slot.open()) stopSelf()
    }

    private fun makeLink(worker: ExecutorScheduler): HubLink {
        val key = app.deviceKey
        return HubLink(
            app.store, key.signer, key.path, app.guardian, OkHttpSockets(), worker, Clock.SYSTEM,
            AndroidDeviceStatus(this), app.appVersion, app.approvals, app.notifications, app.screen, app.files, app.audit,
            log = { Log.i(TAG, it) },
            handoff = app.handoff,
            onState = { state ->
                app.linkState.value = state
                if (state != LinkState.STOPPED) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(this, state))
            },
        )
    }

    override fun onDestroy() {
        // Off the main thread: closing waits for a start in progress or an action holding the
        // link's lock, then stops that link; its scheduler goes only after, so nothing is left to it.
        val worker = scheduler
        slot?.let { app.killSwitch.close(it) { worker?.shutdown() } } ?: worker?.shutdown()
        if (app.linkSlot === slot) app.linkSlot = null
        slot = null
        scheduler = null
        app.linkState.value = LinkState.STOPPED
        super.onDestroy()
    }

    companion object {
        /**
         * The persistent notification. While a Full control grant is active it says so, with a
         * countdown to its end; Stop (the kill switch) ends the grant too.
         */
        private fun build(context: Context, state: LinkState): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Agent link", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val stop = PendingIntent.getBroadcast(
                context, 0, Intent(context, StopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
            )
            val text = if (state == LinkState.CONNECTED) "Aevora Agent connected" else "Aevora Agent reconnecting"
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(text)
                .setContentText("Stop turns the agent off until you turn it on in the app.")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            (context.applicationContext as AgentApplication).handoff.activeGrant()?.let { grant ->
                builder.setContentTitle("$text \u00b7 ChatGPT Full control on")
                    .setContentText("Full control (daily limit ${grant.dailyLimit}) ends when the timer runs out. Stop ends it now.")
                    .setWhen(grant.expiresAt * 1000)
                    .setShowWhen(true)
                    .setUsesChronometer(true)
                    .setChronometerCountDown(true)
            }
            return builder.build()
        }

        /** Shows the current grant (or its end) in the persistent notification, if the agent is running. */
        fun refresh(context: Context) {
            val app = context.applicationContext as AgentApplication
            if (app.linkSlot == null) return
            context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(context, app.linkState.value))
        }

        const val TAG = "AevoraAgent"
        private const val CHANNEL = "agent_link"
        private const val NOTIFICATION_ID = 1
    }
}
