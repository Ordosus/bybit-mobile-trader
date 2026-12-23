package com.ordosus.bybittrader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONObject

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

        // Resume trading if the engine was left running (e.g. after service
        // restart or reboot) — the running flag is the single source of truth.
        if (EngineController.isRunning(applicationContext)) {
            EngineController.start(applicationContext)
        }

        // Standalone Telegram watcher: TDLib session persists in the app's
        // private dir, so after the one-time login this just reconnects and
        // feeds parsed channel signals straight into the engine. Signals are
        // only ingested while the engine is running (same semantics as the
        // PC pipeline, where the trader consumes the log only when alive).
        val watcher = TelegramWatcher.get(applicationContext)
        watcher.onSignal = { parsed ->
            if (EngineController.isRunning(applicationContext)) {
                val wrapped = JSONObject()
                    .put("signal", parsed)
                    .put("msg_id", parsed.optLong("msg_id", 0L))
                EngineController.engine(applicationContext).ingestSignal(wrapped)
            }
        }
        // Non-signal posts (CLOSE / TAKE / stop updates / channel chatter):
        // the engine classifies them itself, exactly like the PC trader which
        // consumes every channel record.
        watcher.onText = { text, msgId ->
            if (EngineController.isRunning(applicationContext)) {
                val rec = JSONObject()
                    .put("text", text)
                    .put("msg_id", msgId)
                EngineController.engine(applicationContext).ingestSignal(rec)
            }
        }
        try {
            watcher.start()
        } catch (e: Exception) {
            android.util.Log.w("NotificationService", "telegram watcher start failed: ${e.message}")
        }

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
        // Release the TDLib client so the DB lock frees up cleanly.
        try { TelegramWatcher.get(applicationContext).stop() } catch (_: Exception) { }
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, "Trader agent", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val engineState = if (EngineController.isRunning(this)) " — engine RUNNING" else ""
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_more)
            .setContentTitle("Bybit Trader agent")
            .setContentText("LAN agent on port 18501, update checks every 15 min$engineState")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }
}
