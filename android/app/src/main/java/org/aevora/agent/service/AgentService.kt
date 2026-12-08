package org.aevora.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import org.aevora.agent.link.LinkState
import org.aevora.agent.link.OkHttpSockets

/** Foreground service holding the [HubLink]. Refuses to run while the kill switch is on. */
class AgentService : Service() {
    private var link: HubLink? = null
    private var scheduler: ExecutorScheduler? = null
    private val app get() = application as AgentApplication

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService() requires startForeground() promptly, even when we then refuse.
        val shown = notification(app.linkState.value)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, shown, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, shown)
        }
        if (link != null) return START_STICKY
        val worker = ExecutorScheduler()
        scheduler = worker
        worker.schedule(0) { startLink() }
        return START_STICKY
    }

    private fun startLink() {
        if (app.store.kill || app.store.pairing == null) {
            Log.i(TAG, "not starting: kill switch on or not paired")
            stopSelf()
            return
        }
        val key = app.deviceKey
        val next = HubLink(
            app.store, key.signer, key.path, app.guardian, OkHttpSockets(), scheduler!!, Clock.SYSTEM,
            AndroidDeviceStatus(this), app.appVersion,
            log = { Log.i(TAG, it) },
            onState = { state ->
                app.linkState.value = state
                if (state != LinkState.STOPPED) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(state))
            },
        )
        link = next
        if (!next.start()) stopSelf()
    }

    override fun onDestroy() {
        link?.stop()
        link = null
        scheduler?.shutdown()
        scheduler = null
        app.linkState.value = LinkState.STOPPED
        super.onDestroy()
    }

    private fun notification(state: LinkState): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Agent link", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getBroadcast(
            this, 0, Intent(this, StopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (state == LinkState.CONNECTED) "Aevora Agent connected" else "Aevora Agent reconnecting"
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(text)
            .setContentText("Stop turns the agent off until you turn it on in the app.")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        const val TAG = "AevoraAgent"
        private const val CHANNEL = "agent_link"
        private const val NOTIFICATION_ID = 1
    }
}
