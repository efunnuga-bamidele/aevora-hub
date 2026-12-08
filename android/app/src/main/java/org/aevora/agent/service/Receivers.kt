package org.aevora.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** The notification's Stop action: the kill switch. */
class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = AgentControl.kill(context)
}

/** Starts the agent after boot, unless the kill switch is on or the device is not paired. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val pending = goAsync()
            Thread {
                try {
                    AgentControl.start(context)
                } finally {
                    pending.finish()
                }
            }.start()
        }
    }
}

/**
 * Starts the agent again after the app is updated (Android stops it for the update), unless the
 * kill switch is on or the device is not paired.
 */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val pending = goAsync()
            Thread {
                try {
                    AgentControl.start(context)
                } finally {
                    pending.finish()
                }
            }.start()
        }
    }
}
