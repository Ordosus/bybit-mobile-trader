package com.ordosus.bybittrader

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.net.Socket

/**
 * Tiny LAN control agent — no external dependencies.
 *
 * Runs a raw ServerSocket on the phone's Wi-Fi IP, port 18501 (same port the
 * PC-side supervisor/launcher uses to talk to the phone). The PC Telegram
 * watcher (or any trusted LAN device) can POST commands:
 *
 *   POST http://<phone-ip>:18501/command
 *   Header: X-Agent-Secret: <shared secret>
 *   Body:   {"action": "ping" | "status" | "restart_engine" |
 *            "start_engine" | "stop_engine" | "engine_status" | "signal" |
 *            "watcher_status" | "watcher_probe" | "engine_diag" | "app_version" |
 *            "place_order" | "cancel_order" | "orders" | "set_stop" |
 *            "adopt_positions" | "set_channel_invite" | "set_alert_channel" |
 *            "monitor_status"}
 *
 * New app builds are installed manually via ADB (user decision 2026-12-25):
 * there is no in-app update machinery and no "update" action.
 *
 * "signal" carries {"action":"signal","signal":{...parsed signal...}} or
 * {"action":"signal","text":"<raw channel post>"}; the engine queues it and
 * processes it on its next 15-s tick (Telegram/Telethon cannot run natively
 * on Android, so the PC watcher forwards signals over this socket).
 *
 * The secret is compared against <filesDir>/agent_secret.txt (set via the
 * in-app Settings screen). Requests without a matching secret get 403.
 * Responses are JSON: {"ok": true, ...} or {"ok": false, "error": "..."}.
 *
 * Lives inside NotificationService (foreground service) so Android keeps it
 * alive while the screen is off; started at boot via BootReceiver.
 */
class LanAgent(private val ctx: Context) {

    companion object {
        const val PORT = 18501
        private const val TAG = "LanAgent"
    }

    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null

    fun start() {
        if (running) return
        running = true
        val srv = try {
            ServerSocket(PORT)
        } catch (e: Exception) {
            Log.w(TAG, "cannot bind port $PORT: ${e.message}")
            running = false
            return
        }
        server = srv
        val t = Thread({
            while (running && !srv.isClosed) {
                try {
                    val socket = srv.accept()
                    // Serve in its own short-lived thread; one connection at a time is plenty.
                    Thread { handleConnection(socket) }.apply {
                        isDaemon = true
                        name = "lan-agent-conn"
                        start()
                    }
                } catch (_: Exception) { if (running) continue else break }
            }
        }, "lan-agent").apply { isDaemon = true; start() }
        acceptThread = t
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) { }
    }

    private fun handleConnection(socket: Socket) {
        socket.use { s ->
            // java.net.Socket exposes raw streams only — wrap them explicitly.
            val reader = s.getInputStream().bufferedReader(Charsets.UTF_8)
            val out = s.getOutputStream()

            // Read request line + headers (simple line protocol).
            val headers = mutableMapOf<String, String>()
            val firstLine = reader.readLine() ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }

            val parts = firstLine.split(" ")
            val method = parts.getOrElse(0) { "" }
            val path = parts.getOrElse(1) { "" }
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (contentLength > 0) {
                val buf = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(buf, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                String(buf, 0, read)
            } else ""

            val response = if (method == "POST" && path == "/command") {
                handleCommand(headers, body)
            } else {
                """{"ok": false, "error": "method or path not allowed"}"""
            }

            val bodyBytes = response.toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${bodyBytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.UTF_8))
            out.write(bodyBytes)
            out.flush()
        }
    }

    private fun handleCommand(headers: Map<String, String>, body: String): String {
        // --- secret check (constant-time-ish compare via MessageDigest) ---
        val secretFile = File(ctx.filesDir, "agent_secret.txt")
        if (!secretFile.exists()) return """{"ok": false, "error": "agent secret not configured"}"""
        val expected = secretFile.readText().trim()
        val given = headers["x-agent-secret"] ?: return """{"ok": false, "error": "missing X-Agent-Secret"}"""
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        if (!digest.digest(given.toByteArray()).contentEquals(digest.digest(expected.toByteArray()))) {
            return """{"ok": false, "error": "bad agent secret"}"""
        }

        val action = try { JSONObject(body).optString("action") } catch (_: Exception) { "" }
        return when (action) {
            "ping" -> """{"ok": true, "action": "ping", "ts": ${System.currentTimeMillis()}}"""
            "restart_engine" -> {
                if (EngineController.isRunning(ctx)) {
                    EngineController.stop(ctx)
                }
                EngineController.start(ctx)
                """{"ok": true, "action": "restart_engine"}"""
            }
            "start_engine" -> {
                EngineController.start(ctx)
                """{"ok": true, "action": "start_engine", "running": true}"""
            }
            "stop_engine" -> {
                EngineController.stop(ctx)
                """{"ok": true, "action": "stop_engine", "running": false}"""
            }
            "engine_status" -> {
                // Engine liveness + wallet + open positions summary (no trading
                // actions triggered here — read-only).
                try {
                    val client = BybitClient(ctx)
                    val wallet = client.getWalletBalance()
                    val positions = client.getPositions()
                    val out = JSONObject()
                        .put("ok", true)
                        .put("action", "engine_status")
                        .put("engine", EngineController.statusJson(ctx))
                        .put("wallet", JSONObject()
                            .put("total_equity", wallet.optString("totalEquity"))
                            .put("available_balance", wallet.optString("totalAvailableBalance")))
                    val arr = org.json.JSONArray()
                    for (p in positions) {
                        arr.put(JSONObject()
                            .put("symbol", p.optString("symbol"))
                            .put("side", p.optString("side"))
                            .put("size", p.optString("size"))
                            .put("entry_price", p.optString("avgPrice"))
                            .put("pnl", p.optString("unrealisedPnl"))
                            .put("realized_pnl", p.optString("cumRealisedPnl")))
                    }
                    out.put("positions", arr)
                    return out.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "engine_status")
                        .put("error", msg)
                        .toString()
                }
            }
            "signal" -> {
                // The PC watcher POSTs parsed signals (or raw update-post
                // text) here; the engine ingests them on its next 15-s tick.
                // Non-blocking: returns as soon as the record is queued.
                try {
                    val rec = JSONObject(body)
                    EngineController.engine(ctx).ingestSignal(rec)
                    JSONObject()
                        .put("ok", true)
                        .put("action", "signal")
                        .put("message", "signal queued")
                        .toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    JSONObject()
                        .put("ok", false)
                        .put("action", "signal")
                        .put("error", msg)
                        .toString()
                }
            }
            "watcher_status" -> {
                // Telegram watcher chain state -- previously invisible from the
                // PC (the 2026-12-24 "signal arrived but no position" blind
                // spot). Reports the shared watcher instance: auth state,
                // running flag, last error, newest processed message id, and
                // whether the engine is running (signals are only ingested
                // while it is). Read-only.
                try {
                    val w = TelegramWatcher.get(ctx)
                    val stats = w.statsJson()
                    val out = JSONObject()
                        .put("ok", true)
                        .put("action", "watcher_status")
                        .put("auth_state", w.authState.name)
                        .put("is_running", w.isRunning)
                        .put("last_error", w.lastError ?: "")
                        .put("last_id", w.lastProcessedId())
                        .put("updates_received", stats.optLong("updates_received", 0L))
                        .put("last_update_ts", stats.optLong("last_update_ts", 0L))
                        .put("last_update_type", stats.optString("last_update_type", ""))
                        .put("engine_running", EngineController.isRunning(ctx))
                        .put("ts", System.currentTimeMillis())
                    return out.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "watcher_status")
                        .put("error", msg)
                        .toString()
                }
            }
            "watcher_probe" -> {
                // v12 live diagnostic: ask TDLib for the newest messages of the
                // watched channel RIGHT NOW. ok + history_msg_count > 0 proves
                // the TDLib->channel chain is alive (then last_id=0 is purely a
                // baseline bug); an error or empty history proves TDLib cannot
                // see the channel at all (session/subscription issue). Blocking
                // with a 15 s cap -- diagnostics only, never the trading path.
                try {
                    val out = TelegramWatcher.get(ctx).probeChannel()
                    out.put("action", "watcher_probe")
                    out.put("ts", System.currentTimeMillis())
                    return out.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    JSONObject()
                        .put("ok", false)
                        .put("action", "watcher_probe")
                        .put("error", msg)
                        .toString()
                }
            }
            "engine_diag" -> {
                // Engine internals: audit-log tail (entry_placed / signal_error /
                // record_error / post_* lines), signal-queue depth, tracked
                // positions, state-file presence. Read-only.
                try {
                    val out = JSONObject()
                        .put("ok", true)
                        .put("action", "engine_diag")
                        .put("diag", EngineController.engine(ctx).diagJson())
                    return out.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "engine_diag")
                        .put("error", msg)
                        .toString()
                }
            }
            "app_version" -> {
                // Installed version only (ground truth from the package manager;
                // versionCode is manifest-driven). Updates are manual via ADB,
                // so there is no update state to report (user decision
                // 2026-12-25).
                try {
                    val pkg = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                    val out = JSONObject()
                        .put("ok", true)
                        .put("action", "app_version")
                        .put("installed_version", pkg.versionCode)
                        .put("version_name", pkg.versionName ?: "unknown")
                        .put("ts", System.currentTimeMillis())
                    return out.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "app_version")
                        .put("error", msg)
                        .toString()
                }
            }
            "place_order" -> {
                // Manual order placement over LAN (user request 2026-12-24 --
                // lets the PC open/manage positions through the phone while
                // the PC pipeline is stopped). Body adds: symbol, side
                // (Buy/Sell), order_type (Market/Limit), qty, price (Limit),
                // reduce_only, cancel_after_hours (optional auto-cancel watch).
                try {
                    val rec = JSONObject(body)
                    val out = EngineController.engine(ctx).placeOrderRequest(rec)
                    return out.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "place_order")
                        .put("error", msg)
                        .toString()
                }
            }
            "cancel_order" -> {
                // Body adds: symbol, order_id.
                try {
                    val rec = JSONObject(body)
                    val out = EngineController.engine(ctx).cancelOrderRequest(rec)
                    return out.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "cancel_order")
                        .put("error", msg)
                        .toString()
                }
            }
            "orders" -> {
                // Open orders listing. Body: optional {"symbol": "XXX"};
                // without it, all tracked-position + watched-order symbols.
                try {
                    val rec = JSONObject(body)
                    val out = EngineController.engine(ctx).openOrdersRequest(rec)
                    return out.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "orders")
                        .put("error", msg)
                        .toString()
                }
            }
            "status" -> {
                try {
                    val client = BybitClient(ctx)
                    val wallet = client.getWalletBalance()
                    val positions = client.getPositions()
                    val out = JSONObject()
                        .put("ok", true)
                        .put("action", "status")
                        .put("engine_running", EngineController.isRunning(ctx))
                        .put("wallet", JSONObject()
                            .put("total_equity", wallet.optString("totalEquity"))
                            .put("available_balance", wallet.optString("totalAvailableBalance")))
                    val arr = org.json.JSONArray()
                    for (p in positions) {
                        arr.put(JSONObject()
                            .put("symbol", p.optString("symbol"))
                            .put("side", p.optString("side"))
                            .put("size", p.optString("size"))
                            .put("entry_price", p.optString("avgPrice"))
                            .put("pnl", p.optString("unrealisedPnl"))
                            .put("realized_pnl", p.optString("cumRealisedPnl")))
                    }
                    out.put("positions", arr)
                    return out.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "status")
                        .put("error", msg)
                        .toString()
                }
            }
            "set_stop" -> {
                // Move a position's trading-stop SL and/or TP (user directive
                // 2026-12-24: stop changes made while the PC pipeline is
                // stopped go through the phone). Body adds "symbol" plus
                // "sl"/"tp" (at least one required).
                val req = JSONObject(body)
                try {
                    val resp = EngineController.engine(ctx).setStopRequest(req)
                    return resp.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "set_stop")
                        .put("error", msg)
                        .toString()
                }
            }
            "adopt_positions" -> {
                // v13: rebuild tracked-position state after a fresh install
                // wiped trader_state.json while positions kept running
                // exchange-side (the 2026-12-24 incident). Body:
                // {"positions": [ {...record...}, ... ]}.
                val req = JSONObject(body)
                try {
                    val resp = EngineController.engine(ctx).adoptPositionsRequest(req)
                    return resp.toString()
                } catch (e: Exception) {
                    val msg = e.message ?: "unknown error"
                    return JSONObject()
                        .put("ok", false)
                        .put("action", "adopt_positions")
                        .put("error", msg)
                        .toString()
                }
            }
            "set_channel_invite" -> {
                // v14: store the channel invite link so the watcher can
                // materialize the PRIVATE signals channel on a fresh TDLib
                // session (GetChat alone cannot fetch an unknown chat).
                // Body: {"link": "https://t.me/+..."} -- saved to
                // filesDir/channel_invite.txt, used by the next baseline run.
                val req = JSONObject(body)
                val link = req.optString("link")
                return if (link.isBlank()) {
                    JSONObject().put("ok", false).put("action", "set_channel_invite")
                        .put("error", "missing 'link'").toString()
                } else {
                    TelegramWatcher.saveInvite(ctx, link)
                    // The watcher is likely already Ready with last_id=0 and
                    // its one-shot retry consumed -- re-run the baseline now
                    // so the channel materializes without waiting for a
                    // restart.
                    TelegramWatcher.get(ctx).rebaseline()
                    JSONObject().put("ok", true).put("action", "set_channel_invite")
                        .put("link_set", true).put("rebaseline_scheduled", true).toString()
                }
            }
            "set_alert_channel" -> {
                // v26 monitor: store the ALERT-channel invite link -- the
                // dedicated private channel the watchdog posts alerts to
                // (engine crash/hang, watcher stall/error). Body:
                // {"link": "https://t.me/+..."} -- saved to
                // filesDir/alert_channel_invite.txt, then materialized
                // immediately so the response reports the resolved chat id.
                val req = JSONObject(body)
                val link = req.optString("link")
                if (link.isBlank()) {
                    JSONObject().put("ok", false).put("action", "set_alert_channel")
                        .put("error", "missing 'link'").toString()
                } else {
                    TelegramWatcher.saveAlertInvite(ctx, link)
                    val res = TelegramWatcher.get(ctx).materializeAlert()
                    val out = JSONObject()
                        .put("ok", res.optBoolean("ok", false))
                        .put("action", "set_alert_channel")
                        .put("link_set", true)
                    if (res.has("alert_chat_id")) out.put("alert_chat_id", res.optLong("alert_chat_id", 0L))
                    if (res.has("error")) out.put("error", res.optString("error"))
                    out.toString()
                }
            }
            "monitor_status" -> {
                // v26 monitor snapshot (read-only): watchdog counters +
                // engine/watcher health + alert-channel configuration.
                val w = TelegramWatcher.get(ctx)
                val out = JSONObject()
                    .put("ok", true)
                    .put("action", "monitor_status")
                    .put("watchdog", MonitorState.statusJson())
                    .put("engine", EngineController.statusJson(ctx))
                    .put("watcher", JSONObject()
                        .put("auth_state", w.authState.name)
                        .put("is_running", w.isRunning)
                        .put("last_error", w.lastError ?: "")
                        .put("alert_configured", TelegramWatcher.savedAlertInvite(ctx) != null))
                    .put("ts", System.currentTimeMillis())
                out.toString()
            }
            else -> """{"ok": false, "action": "$action", "error": "unknown action"}"""
        }
    }
}
