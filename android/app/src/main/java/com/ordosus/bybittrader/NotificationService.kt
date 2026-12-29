package com.ordosus.bybittrader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service that keeps the LAN agent (and the Telegram watcher)
 * alive even when the screen is off (Android would otherwise kill background
 * sockets). Uses a persistent low-priority notification. New builds are
 * installed manually via ADB (user decision 2026-12-25) -- the app never
 * checks GitHub for updates.
 *
 * Started by MainActivity (on resume) and BootReceiver (BOOT_COMPLETED).
 *
 * v26 monitor (user request 2026-12-29): an in-process watchdog runs inside
 * this service and watches the two things that can silently die --
 *   - the trading engine (hung heartbeat / crashed loop -> auto-restart),
 *   - the Telegram watcher scan loop (stalled -> restart attempt).
 * Every intervention raises a persistent in-app notification AND posts a
 * message to the user's dedicated alert Telegram channel (best effort --
 * needs the watcher stack up; the notification is the guaranteed channel).
 * This is the phone-side replacement for PC-side phone-monitor.ps1 (the PC
 * is offline too often; user decision 2026-12-29).
 */
class NotificationService : Service() {

    companion object {
        const val CHANNEL_ID = "bybit_trader_service"
        const val NOTIF_ID = 1000
        const val ALERT_CHANNEL_ID = "bybit_trader_alerts"
        const val ALERT_NOTIF_ID = 1001
        private const val TAG = "NotificationService"

        /** Heartbeat older than this while running => engine hung. */
        private const val ENGINE_HANG_MS = 5 * 60_000L
        /** Only auto-restart engine crashes more recent than this. */
        private const val CRASH_WINDOW_MS = 30 * 60_000L
        /** Watcher scan gap (seconds) => scan loop stalled. */
        private const val WATCHER_STALL_S = 10 * 60L
        /** Same alert text fires at most once per this window. */
        private const val ALERT_THROTTLE_MS = 30 * 60_000L
        /** Engine restarts per hour before the watchdog stops auto-restarting
         *  (crash loop => manual intervention). */
        private const val CRASH_LOOP_LIMIT = 3
    }

    private var lanAgent: LanAgent? = null
    private val watchdogGuard = AtomicBoolean(false)
    private val lastAlertAt = mutableMapOf<String, Long>()
    private val crashRestarts = mutableListOf<Long>()
    private var lastHandledCrash = 0L
    private var prevAuthState: TelegramWatcher.AuthState? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        createAlertChannel()
        startForeground(NOTIF_ID, buildNotification())

        lanAgent = LanAgent(applicationContext).also { it.start() }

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
        watcher.onText = { text, msgId, dateIso ->
            if (EngineController.isRunning(applicationContext)) {
                val rec = JSONObject()
                    .put("text", text)
                    .put("msg_id", msgId)
                    .put("date", dateIso) // freshness guard needs the post date
                EngineController.engine(applicationContext).ingestSignal(rec)
            }
        }
        try {
            watcher.start()
        } catch (e: Exception) {
            Log.w(TAG, "telegram watcher start failed: ${e.message}")
        }

        // v26 monitor: start the watchdog (idempotent per process).
        startWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Redeliver on kill; stay running until explicitly stopped.
        return START_STICKY
    }

    override fun onDestroy() {
        lanAgent?.stop()
        // Release the TDLib client so the DB lock frees up cleanly.
        try { TelegramWatcher.get(applicationContext).stop() } catch (_: Exception) { }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- v26 monitor watchdog

    private fun startWatchdog() {
        if (!watchdogGuard.compareAndSet(false, true)) return
        val ctx = applicationContext
        Thread({
            while (true) {
                try {
                    Thread.sleep(60_000L)
                } catch (_: InterruptedException) {
                    break
                }
                try {
                    checkWatchdog(ctx)
                } catch (e: Exception) {
                    Log.e(TAG, "watchdog check failed: ${e.message}", e)
                }
                MonitorState.lastCheckTs = System.currentTimeMillis()
            }
        }, "monitor-watchdog").apply { isDaemon = true }.start()
    }

    private fun checkWatchdog(ctx: Context) {
        val now = System.currentTimeMillis()

        // ---- trading engine ----
        if (EngineController.isRunning(ctx)) {
            val hb = EngineController.lastHeartbeat(ctx)
            if (hb > 0 && now - hb > ENGINE_HANG_MS) {
                // Hung: heartbeat frozen > 5 min. Stop, give the thread a
                // chance to unwind, then restart.
                EngineController.stop(ctx)
                var waited = 0L
                while (waited < 15_000L) {
                    if (!EngineController.statusJson(ctx).optBoolean("thread_alive", false)) break
                    Thread.sleep(500L)
                    waited += 500L
                }
                val alive = EngineController.statusJson(ctx).optBoolean("thread_alive", false)
                if (!alive) {
                    EngineController.start(ctx)
                    MonitorState.recordEngineRestart()
                    raiseAlert(ctx, "engine hung (heartbeat stale > 5 min) -- auto-restarted")
                } else {
                    raiseAlert(ctx, "engine hung -- thread will not die; manual restart needed")
                }
            }
        } else {
            // Not running: was it a crash (auto-restart) or a user stop?
            val crash = EngineController.lastCrashMs(ctx)
            val lastStop = EngineController.lastStopMs(ctx)
            if (crash > lastStop && crash > now - CRASH_WINDOW_MS && crash != lastHandledCrash) {
                lastHandledCrash = crash
                // Crash-loop guard: max CRASH_LOOP_LIMIT restarts per hour.
                crashRestarts.removeIf { now - it > 3_600_000L }
                if (crashRestarts.size >= CRASH_LOOP_LIMIT) {
                    raiseAlert(ctx, "engine crash loop ($CRASH_LOOP_LIMIT restarts/hour) -- manual intervention needed")
                } else {
                    crashRestarts.add(now)
                    EngineController.start(ctx)
                    MonitorState.recordEngineRestart()
                    raiseAlert(ctx, "engine crashed -- auto-restarted")
                }
            }
        }

        // ---- telegram watcher ----
        val w = TelegramWatcher.get(ctx)
        if (w.isRunning && w.authState == TelegramWatcher.AuthState.READY) {
            val lastScan = w.statsJson().optLong("last_update_ts", 0L) // epoch seconds
            if (lastScan > 0 && now / 1000L - lastScan > WATCHER_STALL_S) {
                // Scan loop stalled (the 2026-12-29 signature: READY but
                // frozen for hours). stop() unwinds the loop; start() spawns
                // a fresh thread when the old one is dead.
                w.stop()
                Thread.sleep(3_000L)
                w.start()
                MonitorState.recordWatcherRestart()
                raiseAlert(ctx, "telegram watcher scan stalled (> 10 min) -- restart attempted")
            }
        }
        // ERROR state: alert once per transition (not every check).
        if (w.authState == TelegramWatcher.AuthState.ERROR &&
            prevAuthState != TelegramWatcher.AuthState.ERROR) {
            raiseAlert(ctx, "telegram watcher error: ${w.lastError ?: "unknown"}")
        }
        prevAuthState = w.authState
    }

    private fun raiseAlert(ctx: Context, text: String) {
        val now = System.currentTimeMillis()
        val last = lastAlertAt[text] ?: 0L
        if (now - last < ALERT_THROTTLE_MS) return
        lastAlertAt[text] = now
        MonitorState.recordAlert(text)
        // 1) in-app notification -- the guaranteed channel.
        val nm = getSystemService(NotificationManager::class.java)
        val n = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Bybit Trader monitor")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setOngoing(true)
            .build()
        nm.notify(ALERT_NOTIF_ID, n)
        // 2) Telegram alert channel -- best effort (needs the watcher stack;
        //    the notification above already covers this alert).
        val sent = TelegramWatcher.get(ctx).sendAlert("Bybit Trader monitor: $text")
        if (!sent) Log.i(TAG, "alert not sent to Telegram (watcher not up): $text")
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, "Trader agent", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(channel)
    }

    private fun createAlertChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID, "Trader alerts", NotificationManager.IMPORTANCE_DEFAULT)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val engineState = if (EngineController.isRunning(this)) " — engine RUNNING" else ""
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_more)
            .setContentTitle("Bybit Trader agent")
            .setContentText("LAN agent on port 18501 -- monitor ON$engineState")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }
}