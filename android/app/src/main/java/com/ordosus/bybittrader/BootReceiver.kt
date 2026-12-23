package com.ordosus.bybittrader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Starts the foreground agent service after the phone boots, so the LAN
 * agent (port 18501) and the Telegram watcher are back without the user
 * opening the app.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val s = Intent(context, NotificationService::class.java)
            context.startForegroundService(s)
        }
    }
}
