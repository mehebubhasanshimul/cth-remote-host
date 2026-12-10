package com.mehebub.remotehost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Reboot auto-connect: if Host was enabled and the
 * "Reboot-এর পর auto-connect" setting is ON (default), start the visible
 * foreground HostService right after boot so relay/control/camera/
 * notifications/device-info come up immediately. Screen capture still
 * needs one Android MediaProjection consent tap on the notification —
 * that is an Android rule and cannot be bypassed.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON"
        ) return
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("host_enabled", false)) return
        if (!prefs.getBoolean("boot_auto_connect", true)) return
        // Preset default code/PIN (hidden settings may override).
        if (HostConfig.code(context).length < 6 ||
            HostConfig.pin(context).length < 4) return
        HostService.startAfterBoot(context)
    }
}
