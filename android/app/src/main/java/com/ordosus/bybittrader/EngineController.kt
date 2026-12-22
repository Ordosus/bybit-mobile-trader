package com.ordosus.bybittrader

import android.content.Context
import org.json.JSONObject

/**
 * Engine state holder.
 *
 * The full trading engine is the Python auto_trader.py running on the PC;
 * the phone is primarily a stats + management + updater client. This flag
 * lets the phone optionally run a minimal local engine loop (heartbeat +
 * position watch) without any external dependencies. The flag lives in
 * SharedPreferences so NotificationService and MainActivity agree on state.
 */
object EngineController {

    private const val PREFS = "engine"
    private const val KEY_RUNNING = "running"
    private const val KEY_HEARTBEAT = "heartbeat_ms"

    @Volatile
    private var thread: Thread? = null

    fun isRunning(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_RUNNING, false)

    fun lastHeartbeat(ctx: Context): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_HEARTBEAT, 0L)

    fun start(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_RUNNING, true).commit()
        if (thread?.isAlive == true) return
        val t = Thread({
            val client = BybitClient(ctx)
            while (isRunning(ctx)) {
                try {
                    // Minimal loop: keep heartbeat fresh, log wallet size.
                    // (A full signal-driven engine stays on the PC; extend here
                    // only if you want the phone to trade standalone.)
                    client.getWalletBalance()
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putLong(KEY_HEARTBEAT, System.currentTimeMillis()).commit()
                } catch (_: Exception) { /* network hiccup — retry next tick */ }
                Thread.sleep(30_000)
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_RUNNING, false).commit()
        }, "bybit-engine")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop(ctx: Context) {
        // The loop notices the flag and exits on its own next tick.
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_RUNNING, false).commit()
    }
}
