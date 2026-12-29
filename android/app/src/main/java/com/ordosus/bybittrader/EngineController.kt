package com.ordosus.bybittrader

import android.content.Context
import org.json.JSONObject

/**
 * Engine host for the native TradingEngine (Kotlin port of the PC
 * src/bybit/auto_trader.py 15-s loop).
 *
 * One daemon thread per app process; the thread dies cleanly when the
 * running flag clears (checked every tick, plus interruptible sleeps).
 * All engine state lives in SharedPreferences prefs "engine" with the
 * original keys ("running", "heartbeat_ms") so NotificationService and
 * MainActivity keep working unchanged.
 *
 * v26 monitor: crash/stop timestamps are recorded so NotificationService's
 * watchdog can tell an unexpected engine death (auto-restart + alert) from
 * a user-initiated stop (never auto-restarted).
 */
object EngineController {

    private const val PREFS = "engine"
    private const val KEY_RUNNING = "running"
    private const val KEY_HEARTBEAT = "heartbeat_ms"
    private const val KEY_LAST_CRASH = "engine_last_crash_ms"
    private const val KEY_LAST_STOP = "engine_last_stop_ms"

    @Volatile private var engine: TradingEngine? = null
    @Volatile private var thread: Thread? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isRunning(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_RUNNING, false)

    fun lastHeartbeat(ctx: Context): Long = prefs(ctx).getLong(KEY_HEARTBEAT, 0L)

    /** v26 watchdog input: when the engine loop died from an exception
     *  (NOT a clean user stop). */
    fun lastCrashMs(ctx: Context): Long = prefs(ctx).getLong(KEY_LAST_CRASH, 0L)

    /** v26 watchdog input: when stop() was last called (user/LAN stop). */
    fun lastStopMs(ctx: Context): Long = prefs(ctx).getLong(KEY_LAST_STOP, 0L)

    /** Called by TradingEngine.runLoop on every tick (and on exit) so the
     *  dashboard / LAN agent can judge staleness. */
    fun touchHeartbeat(ctx: Context) {
        prefs(ctx).edit().putLong(KEY_HEARTBEAT, System.currentTimeMillis()).apply()
    }

    /** Accessor for the LAN agent: the TradingEngine instance that ingests
     *  signals (created on demand so `signal` works before first start). */
    fun engine(ctx: Context): TradingEngine = engine ?: TradingEngine(ctx).also { engine = it }

    /** Start the trading engine: set the flag, then spawn the daemon thread
     *  if none is alive. Safe to call repeatedly. */
    fun start(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_RUNNING, true).commit()
        val eng = engine ?: TradingEngine(ctx).also { engine = it }
        if (thread?.isAlive == true) return
        val t = Thread({
            try { eng.runLoop() } catch (e: Exception) {
                android.util.Log.e("EngineController", "engine loop died: ${e.message}", e)
                // v26 monitor input: record the crash so the watchdog can
                // auto-restart unexpected deaths (user stops leave no marker).
                prefs(ctx).edit().putLong(KEY_LAST_CRASH, System.currentTimeMillis()).commit()
            }
            prefs(ctx).edit().putBoolean(KEY_RUNNING, false).commit()
        }, "bybit-trader")
        t.isDaemon = true
        thread = t
        t.start()
    }

    /** Signal the loop to stop. It exits on its own next tick (≤ 15 s),
     *  saves state and clears the running flag. */
    fun stop(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_RUNNING, false).commit()
        prefs(ctx).edit().putLong(KEY_LAST_STOP, System.currentTimeMillis()).commit()
        val t = thread
        if (t != null && t.isAlive) t.interrupt()
    }

    /** JSON snapshot for the LAN agent `engine_status` action and the
     *  dashboard: running flag, heartbeat age, wallet, open positions. */
    fun statusJson(ctx: Context): JSONObject {
        val now = System.currentTimeMillis()
        val o = JSONObject()
        o.put("running", isRunning(ctx))
        val hb = lastHeartbeat(ctx)
        o.put("heartbeat_ms", hb)
        o.put("heartbeat_age_ms", if (hb > 0) now - hb else -1L)
        o.put("thread_alive", thread?.isAlive ?: false)
        o.put("last_crash_ms", prefs(ctx).getLong(KEY_LAST_CRASH, 0L))
        o.put("last_stop_ms", prefs(ctx).getLong(KEY_LAST_STOP, 0L))
        return o
    }
}