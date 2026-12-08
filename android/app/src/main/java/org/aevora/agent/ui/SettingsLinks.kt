package org.aevora.agent.ui

import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import org.aevora.agent.service.NotificationService

/** Settings pages the main screen and the setup checklist open; each falls back where a device lacks the direct page. */
object SettingsLinks {
    /**
     * Opens [first], else [fallback], else the main Settings page. Some direct pages need a permission
     * only system apps hold (ACCESSIBILITY_DETAILS_SETTINGS throws SecurityException for us), so any
     * refusal falls through rather than crashing the app.
     */
    private fun open(context: Context, first: Intent, fallback: Intent) {
        for (intent in listOf(first, fallback, Intent(Settings.ACTION_SETTINGS))) {
            try {
                context.startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                continue
            }
        }
    }

    fun notificationAccess(context: Context) = open(
        context,
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, NotificationService.component(context).flattenToString()),
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
    )

    /** Straight to the agent's accessibility page where Android has one, else the accessibility list. */
    fun accessibility(context: Context) = open(
        context,
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
        Intent(Settings.ACTION_SETTINGS),
    )

    fun screenLock(context: Context) =
        open(context, Intent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD), Intent(Settings.ACTION_SECURITY_SETTINGS))

    /** The battery optimisation list (no permission needed), where the owner picks Aevora Agent. */
    fun batteryOptimisation(context: Context) =
        open(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), Intent(Settings.ACTION_SETTINGS))

    /** A store page (F-Droid or Play) in whatever app handles the link; Android then asks the owner to tap Install. */
    fun storePage(context: Context, url: String): Boolean = try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}
