package com.ordosus.bybittrader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Foreground service that keeps the LAN agent and the 15-minute update poll
 * alive even when the screen is off (Android would otherwise kill background
 * sockets). Uses a persistent low-priority notification.
 *
 * Started by MainActivity (on resume) and BootReceiver (BOOT_COMPLETED).
 */
class NotificationService : Service() {

    companion object {
        const val CHANNEL_ID = "bybit_trader_service"
        const val NOTIF_ID = 1000
    }

    private var lanAgent: LanAgent? = null
    private var updateManager: UpdateManager? = null
    private var updateThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification())

        val um = UpdateManager(applicationContext)
        updateManager = um
        lanAgent = LanAgent(applicationContext).also { it.start(um) }

        // Update polling loop: every 15 minutes.
        updateThread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    um.pollNow()
                    Thread.sleep(UpdateManager.POLL_INTERVAL_MS)
                } catch (_: InterruptedException) { break }
                catch (_: Exception) {
                    try { Thread.sleep(60_000) } catch (_: InterruptedException) { break }
                }
            }
        }, "update-poll").apply { isDaemon = true; start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Redeliver on kill; stay running until explicitly stopped.
        return START_STICKY
    }

    override fun onDestroy() {
        lanAgent?.stop()
        updateThread?.interrupt()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, "Trader agent", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_more)
            .setContentTitle("Bybit Trader agent")
            .setContentText("LAN agent on port 18501 — update checks every 15 min")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }
}
