package com.ordosus.bybittrader

import android.content.Context
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standalone Telegram signal watcher for the phone side — the mobile twin of
 * src/telegram/scan_signals.py.
 *
 * v22 (user request 2026-12-27): the TDLib transport was REPLACED by
 * Telethon running inside the app via Chaquopy (src/main/python/tgwatch.py).
 * Reason: TDLib's GetChat only reads its LOCAL cache, so on a fresh session
 * it can never materialize a private channel ("Chat not found" forever —
 * proven across six configurations, v13–v21). Telethon resolves channels
 * through the server API, and the same Telethon logic has run the PC watcher
 * on this channel since 2026-12-22.
 *
 * This class keeps its exact public API (AuthState names, onSignal/onText
 * callbacks, LAN diagnostics), so TelegramAuthActivity / NotificationService /
 * LanAgent needed NO changes. Division of labour:
 *   - Python (tgwatch.py): Telethon session, login flow, channel resolution,
 *     message fetching. Reports new messages + state changes via [WatcherBridge].
 *   - Kotlin (this file): parsing (SignalParser), baseline dedupe,
 *     channel_log.jsonl, telegram_state.json, engine routing — all unchanged.
 *
 * Telethon auth flow (driven from the auth screen via the queues in tgwatch):
 *   AWAITING_PHONE    -> user submits phone number (auto from telegram_phone.txt)
 *   AWAITING_CODE     -> user submits login code
 *   AWAITING_PASSWORD -> 2FA password (only if the account has one)
 *   READY             -> channel resolved, baseline stored, 60 s scan loop
 */
class TelegramWatcher(private val ctx: Context) {

    /** UI-visible authorization state (same names as the TDLib era). */
    enum class AuthState {
        NOT_STARTED, AWAITING_PHONE, AWAITING_CODE, AWAITING_PASSWORD, READY, CLOSED, ERROR
    }

    /** Signal callback — parent wires this to TradingEngine. Never reference the engine here. */
    var onSignal: ((JSONObject) -> Unit)? = null

    /** Raw text of NON-signal channel posts (update / close / take / ad posts).
     *  The engine classifies these itself (handleUpdateText), mirroring the PC
     *  trader which consumes every channel record, not just signals. */
    var onText: ((String, Long, String) -> Unit)? = null

    @Volatile
    var authState: AuthState = AuthState.NOT_STARTED
        private set

    /** Last error text, surfaced to the UI (login problems, channel failures, etc.). */
    @Volatile
    var lastError: String? = null
        private set

    val isRunning: Boolean get() = running.get()

    private val running = AtomicBoolean(false)

    /** Newest processed message id; kept in sync with telegram_state.json. */
    @Volatile
    private var lastId: Long = 0L

    /** Read-only accessor for the LAN agent `watcher_status` diagnostic. */
    fun lastProcessedId(): Long = lastId

    /** True once the Python side accepted start() (module handle valid). */
    @Volatile
    private var pyStarted = false

    private val bridge = WatcherBridge(this)

    companion object {
        // Standard official demo credentials — NOT secrets (same values as the PC-side login.py).
        const val API_ID = 2040
        const val API_HASH = "b18441a1ff607e10a989891a5462e627"

        /** The watched signals channel (same id as scan_signals.py CHANNEL_ID). */
        const val CHANNEL_ID = 1633253042L

        /** File that stores the login phone number submitted on the auth screen. */
        const val PHONE_FILE = "telegram_phone.txt"

        /** File that stores the channel invite link (Settings field, v14). */
        const val INVITE_FILE = "channel_invite.txt"

        /** Saved channel invite link, or null if unset. */
        fun savedInvite(context: Context): String? {
            val f = File(context.filesDir, INVITE_FILE)
            return if (f.exists()) f.readText().trim().ifEmpty { null } else null
        }

        /** Persist the channel invite link (Settings save / LAN set_channel_invite). */
        fun saveInvite(context: Context, link: String) {
            File(context.filesDir, INVITE_FILE).writeText(link)
        }

        /** File that stores the ALERT-channel invite link (v26 monitor):
         *  the dedicated private channel the watchdog posts alerts to.
         *  Set via LAN `set_alert_channel` -- never committed to the repo. */
        const val ALERT_FILE = "alert_channel_invite.txt"

        /** Saved alert-channel invite link, or null if unset. */
        fun savedAlertInvite(context: Context): String? {
            val f = File(context.filesDir, ALERT_FILE)
            return if (f.exists()) f.readText().trim().ifEmpty { null } else null
        }

        /** Persist the alert-channel invite link (LAN set_alert_channel). */
        fun saveAlertInvite(context: Context, link: String) {
            File(context.filesDir, ALERT_FILE).writeText(link)
        }

        /** Saved Telegram phone number (submitted at auth), or null if unset. */
        fun savedPhone(context: Context): String? {
            val f = File(context.filesDir, PHONE_FILE)
            return if (f.exists()) f.readText().trim().ifEmpty { null } else null
        }

        /** Persist the phone number submitted on the auth screen (survives
         *  restarts; the watcher auto-submits it on the next start). */
        fun savePhone(context: Context, phone: String) {
            File(context.filesDir, PHONE_FILE).writeText(phone)
        }

        private const val TAG = "TelegramWatcher"

        /** Shared instance so the watcher (and its Telegram session) is never duplicated. */
        @Volatile
        private var instance: TelegramWatcher? = null

        fun get(context: Context): TelegramWatcher = instance ?: synchronized(this) {
            instance ?: TelegramWatcher(context.applicationContext).also { instance = it }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    /**
     * Start the Python (Chaquopy/Telethon) watcher on a daemon thread.
     * Idempotent. Auth starts automatically: if a phone number was persisted
     * at the last auth it is submitted without UI interaction; otherwise the
     * auth screen collects it.
     */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        lastId = readLastId()
        lastError = null
        authState = AuthState.NOT_STARTED

        Thread {
            try {
                if (!Python.isStarted()) {
                    Python.start(AndroidPlatform(ctx.applicationContext))
                }
                val mod = Python.getInstance().getModule("tgwatch")
                mod.callAttr("start", ctx.filesDir.absolutePath, lastId, bridge)
                pyStarted = true
                Log.i(TAG, "Telethon watcher started")
            } catch (e: Exception) {
                lastError = "Python watcher failed to start: ${e.message}"
                authState = AuthState.ERROR
                Log.e(TAG, "watcher start failed", e)
            }
        }.apply { isDaemon = true }.start()
    }

    /** Stop everything: signal the Python loop, wait for it to unwind. */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        if (pyStarted) {
            try {
                Python.getInstance().getModule("tgwatch").callAttr("stop")
            } catch (e: Exception) {
                Log.w(TAG, "python stop failed: ${e.message}")
            }
        }
        pyStarted = false
        authState = AuthState.NOT_STARTED
    }

    // ---------------------------------------------------------------- user input

    /** Submit (or resubmit) the phone number. */
    fun submitPhoneNumber(phone: String) {
        submitToPython("submit_phone", phone)
    }

    /** Submit the login code (state must be AWAITING_CODE). */
    fun submitCode(code: String) {
        if (authState != AuthState.AWAITING_CODE) {
            lastError = "Not waiting for a code (state: $authState)"
            return
        }
        submitToPython("submit_code", code)
    }

    /** Submit the 2FA password (state must be AWAITING_PASSWORD). */
    fun submitPassword(password: String) {
        if (authState != AuthState.AWAITING_PASSWORD) {
            lastError = "Not waiting for a password (state: $authState)"
            return
        }
        submitToPython("submit_password", password)
    }

    private fun submitToPython(fn: String, value: String) {
        if (!pyStarted) {
            lastError = "watcher not started"
            return
        }
        try {
            Python.getInstance().getModule("tgwatch").callAttr(fn, value)
            lastError = null
        } catch (e: Exception) {
            lastError = "submit failed: ${e.message}"
            Log.w(TAG, "$fn failed", e)
        }
    }

    /**
     * Re-run channel materialization + baseline on demand (LAN
     * `set_channel_invite` fires this while the watcher is already up — the
     * invite import is Telethon's fallback when get_entity-by-id fails).
     */
    fun rebaseline() {
        if (!pyStarted) return
        try {
            Python.getInstance().getModule("tgwatch").callAttr("rebaseline")
        } catch (e: Exception) {
            lastError = "rebaseline failed: ${e.message}"
            Log.w(TAG, "rebaseline failed", e)
        }
    }

    // ---------------------------------------------------------------- diagnostics

    /** Read-only stats for the LAN `watcher_status` action (legacy key names
     *  preserved: updates_received / last_update_ts / last_update_type). */
    fun statsJson(): JSONObject {
        val st = pythonStatus() ?: return JSONObject()
        val o = JSONObject()
        o.put("auth_state", st.optString("state", ""))
        o.put("error", st.optString("error", ""))
        o.put("updates_received", st.optLong("msgs_reported", 0L))
        o.put("last_update_ts", st.optLong("last_scan_ts", 0L))
        o.put("last_update_type", "channel_scan")
        o.put("channel_resolved", st.optBoolean("channel_resolved", false))
        o.put("backend", "telethon-chaquopy")
        // v26 monitor: alert-channel configuration (from tgwatch status).
        o.put("alert_configured", st.optBoolean("alert_configured", false))
        o.put("alert_chat_id", st.optLong("alert_chat_id", 0L))
        // v27 monitor: scan health (consecutive failures feed the watchdog)
        // + alert retry-queue depth (alerts lost to an outage, pending retry).
        o.put("scan_errors", st.optInt("scan_errors", 0))
        o.put("last_scan_error", st.optString("last_scan_error", ""))
        o.put("alert_queue_len", st.optLong("alert_queue_len", 0L))
        return o
    }

    private fun pythonStatus(): JSONObject? {
        if (!pyStarted) return null
        return try {
            JSONObject(Python.getInstance().getModule("tgwatch").callAttr("status_json").toString())
        } catch (e: Exception) {
            Log.w(TAG, "status_json failed: ${e.message}")
            null
        }
    }

    /**
     * LAN `watcher_probe`: live-test that Telethon can see the watched
     * channel RIGHT NOW (blocking; Python caps it at 15 s). ok + newest_id > 0
     * proves the channel chain is alive end to end.
     */
    fun probeChannel(): JSONObject {
        if (!pyStarted || !running.get()) {
            return JSONObject().put("ok", false).put("error", "watcher not started")
        }
        return try {
            JSONObject(Python.getInstance().getModule("tgwatch").callAttr("probe").toString())
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "probe failed: ${e.message}")
        }
    }

    /**
     * v26 monitor: post an alert message to the DEDICATED alert channel
     * (watchdog interventions: engine crash/hang, watcher stall/error).
     * Best effort -- returns false when the Python watcher is not up; the
     * in-app notification raised by NotificationService.raiseAlert is the
     * guaranteed channel.
     */
    fun sendAlert(text: String): Boolean {
        if (!pyStarted || !running.get()) return false
        return try {
            val res = JSONObject(Python.getInstance().getModule("tgwatch").callAttr("send_alert", text).toString())
            res.optBoolean("ok", false)
        } catch (e: Exception) {
            Log.w(TAG, "send_alert failed: ${e.message}")
            false
        }
    }

    /**
     * v26 monitor: materialize the alert channel from the saved invite link
     * right now (LAN `set_alert_channel`). Returns
     * {ok, alert_chat_id?, error?}.
     */
    fun materializeAlert(): JSONObject {
        if (!pyStarted || !running.get()) {
            return JSONObject().put("ok", false).put("error", "watcher not started")
        }
        return try {
            JSONObject(Python.getInstance().getModule("tgwatch").callAttr("materialize_alert").toString())
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "materialize failed: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- python callbacks
    // (invoked from the Python watcher thread via WatcherBridge)

    /** Baseline message id from Python (fresh session: never trade history). */
    fun handleBaseline(msgId: Long) {
        lastId = msgId
        writeState(lastId)
        Log.i(TAG, "Baseline set to msg_id=$msgId")
    }

    /**
     * Every message in the watched channel is appended to channel_log.jsonl
     * ({"msg_id","date","text"}), then run through SignalParser; a signal
     * newer than the stored baseline is handed to [onSignal].
     */
    fun handleChannelMessage(text: String, msgId: Long, dateIso: String) {
        val line = JSONObject()
            .put("msg_id", msgId)
            .put("date", dateIso)
            .put("text", text)
            .toString()
        try {
            File(ctx.filesDir, "channel_log.jsonl").appendText(line + "\n")
        } catch (e: Exception) {
            Log.e(TAG, "channel_log append failed", e)
        }

        val sig = SignalParser.parse(text, msgId, dateIso)

        // Only process messages newer than the baseline (historical posts stay out).
        if (msgId > lastId) {
            lastId = msgId
            writeState(lastId)
            if (sig != null) {
                try {
                    onSignal?.invoke(sig)
                } catch (e: Exception) {
                    Log.e(TAG, "onSignal callback failed", e)
                }
            } else {
                // Non-signal post: hand the raw text to the engine's
                // update-post handler (CLOSE / TAKE / stop updates / ads).
                try {
                    onText?.invoke(text, msgId, dateIso)
                } catch (e: Exception) {
                    Log.e(TAG, "onText callback failed", e)
                }
            }
        }
    }

    /** State push from Python (auth transitions + error text). */
    fun handleState(state: String, error: String) {
        authState = when (state) {
            "AWAITING_PHONE" -> AuthState.AWAITING_PHONE
            "AWAITING_CODE" -> AuthState.AWAITING_CODE
            "AWAITING_PASSWORD" -> AuthState.AWAITING_PASSWORD
            "READY" -> AuthState.READY
            "CLOSED" -> AuthState.CLOSED
            "ERROR" -> AuthState.ERROR
            else -> AuthState.NOT_STARTED
        }
        lastError = if (error.isEmpty()) null else error
    }

    // ---------------------------------------------------------------- state file

    private fun readLastId(): Long {
        val f = File(ctx.filesDir, "telegram_state.json")
        if (!f.exists()) return 0L
        return try {
            JSONObject(f.readText()).optLong("last_id", 0L)
        } catch (_: Exception) {
            0L
        }
    }

    /** Atomic write: temp file + rename, so a crash never leaves a half-written state. */
    private fun writeState(id: Long) {
        val tmp = File(ctx.filesDir, "telegram_state.json.tmp")
        val dst = File(ctx.filesDir, "telegram_state.json")
        try {
            tmp.writeText(JSONObject().put("last_id", id).toString())
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                // renameTo can fail across weird filesystem states; fallback copy.
                dst.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "state write failed", e)
        }
    }
}

/**
 * Callback bridge handed to Python (tgwatch.py). Every method is invoked
 * from the Python watcher thread; the handlers in TelegramWatcher are
 * thread-safe (volatile fields + append-only log + queue-based engine handoff).
 */
class WatcherBridge(private val w: TelegramWatcher) {
    fun onMessage(text: String, msgId: Int, dateIso: String) {
        w.handleChannelMessage(text, msgId.toLong(), dateIso)
    }

    fun onBaseline(msgId: Int) {
        w.handleBaseline(msgId.toLong())
    }

    fun onState(state: String, error: String) {
        w.handleState(state, error)
    }
}