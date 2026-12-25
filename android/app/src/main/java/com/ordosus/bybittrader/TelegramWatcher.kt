package com.ordosus.bybittrader

import android.content.Context
import android.util.Log
import io.github.tdlibandroid.ktx.TdClient
import io.github.tdlibandroid.ktx.TdException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standalone Telegram signal watcher for the phone side — the mobile twin of
 * src/telegram/scan_signals.py, built on prebuilt TDLib (tdlib-android 0.1.6).
 *
 * - Watches Telegram channel [CHANNEL_ID] for trade-signal posts.
 * - Logs every channel message to <filesDir>/channel_log.jsonl (like the PC watcher).
 * - Emits parsed signals via [onSignal] — the parent wires this to TradingEngine.
 *   This class deliberately knows NOTHING about the trading engine.
 * - Baseline protection: on first Ready with no stored state, the newest existing
 *   message id is stored in <filesDir>/telegram_state.json {"last_id": N} so
 *   historical posts are never traded on (same as the PC watcher's --init).
 * - Battery-safe: pure Flow collection + suspend sends, no polling, no timers.
 *
 * TDLib auth flow (verified against the actual org.drinkless.tdlib.TdApi in
 * io.github.tdlib-android:core:0.1.6 — this schema uses the older auth names):
 *   AuthorizationStateWaitPhoneNumber -> send SetAuthenticationPhoneNumber
 *   AuthorizationStateWaitCode        -> user submits code -> CheckAuthenticationCode
 *   AuthorizationStateWaitPassword    -> 2FA -> CheckAuthenticationPassword
 *   AuthorizationStateReady           -> subscribe to channel updates
 */
class TelegramWatcher(private val ctx: Context) {

    /** UI-visible authorization state. */
    enum class AuthState {
        NOT_STARTED, AWAITING_PHONE, AWAITING_CODE, AWAITING_PASSWORD, READY, CLOSED, ERROR
    }

    /** Signal callback — parent wires this to TradingEngine. Never reference the engine here. */
    var onSignal: ((JSONObject) -> Unit)? = null

    /** Raw text of NON-signal channel posts (update / close / take / ad posts).
     *  The engine classifies these itself (handleUpdateText), mirroring the PC
     *  trader which consumes every channel record, not just signals. */
    var onText: ((String, Long) -> Unit)? = null

    @Volatile
    var authState: AuthState = AuthState.NOT_STARTED
        private set

    /** Last error text, surfaced to the UI (connection problems, flood waits, etc.). */
    @Volatile
    var lastError: String? = null
        private set

    val isRunning: Boolean get() = running.get()

    private val running = AtomicBoolean(false)
    private var scope: CoroutineScope? = null
    private var client: TdClient? = null

    /** True once the delayed baseline retry has been scheduled for this start
     *  (v12: re-fetch the channel baseline when the first one came up empty). */
    private var baselineRetryScheduled = false

    /** Newest processed message id; kept in sync with telegram_state.json. */
    @Volatile
    private var lastId: Long = 0L

    /** Read-only accessor for the LAN agent `watcher_status` diagnostic:
     *  the newest channel message id the watcher has processed. */
    fun lastProcessedId(): Long = lastId

    /**
     * Re-run the baseline on demand (LAN `set_channel_invite` fires this while
     * the watcher is already Ready -- the one-shot Ready + 15 s retry has been
     * consumed by then). No-op unless auth is Ready; ensureBaseline itself
     * no-ops once a non-zero baseline is stored.
     */
    fun rebaseline() {
        val c = client ?: return
        if (authState != AuthState.READY) return
        launchSend(c) { ensureBaseline(c) }
    }

    /** Total TDLib updates received since start (v12: answers "is the update
     *  stream alive at all?" from the PC -- last_id=0 with a non-zero counter
     *  means updates flow but none is a channel message; 0 means the stream
     *  itself is dead). */
    @Volatile
    private var updatesReceived: Long = 0L

    /** Epoch seconds of the newest update seen (0 = none yet). */
    @Volatile
    private var lastUpdateTs: Long = 0L

    /** Simple name of the newest update type (diagnostic). */
    @Volatile
    private var lastUpdateType: String = ""

    /** Read-only stats for the LAN `watcher_status` / `watcher_probe` actions. */
    fun statsJson(): JSONObject {
        val o = JSONObject()
        o.put("updates_received", updatesReceived)
        o.put("last_update_ts", lastUpdateTs)
        o.put("last_update_type", lastUpdateType)
        return o
    }

    /**
     * LAN diagnostic (v12 `watcher_probe`): live-test that TDLib can see the
     * watched channel RIGHT NOW. ensureBaseline gives up permanently when the
     * first history fetch comes back empty (TDLib may not have synced the
     * channel at the first Ready), and UpdateNewMessage only arrives for chats
     * TDLib knows -- so a last_id=0 watcher was indistinguishable from a dead
     * stream. Fetches the newest channel messages and reports the outcome;
     * blocking call with a hard 15 s cap (diagnostics are rare, never on the
     * trading path).
     */
    fun probeChannel(): JSONObject {
        val c = client ?: return JSONObject()
            .put("ok", false).put("error", "watcher not started")
        val out = JSONObject()
            .put("auth_state", authState.name)
            .put("channel_id", CHANNEL_ID)
            .put("last_id", lastId)
            .put("updates_received", updatesReceived)
            .put("last_update_ts", lastUpdateTs)
            .put("last_update_type", lastUpdateType)
            .put("invite_configured", savedInvite(ctx) != null)
        try {
            val result = kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(15_000L) {
                    // v20: restore v14 materialization (user choice
                    // 2026-12-25 15:25+02: import the existing invite link
                    // -- not a re-invite). The v19 direct GetChatHistory
                    // alone cannot fix a session that has never seen the
                    // channel: a cold cache makes the history fetch fail
                    // "Chat not found" until the Chat object exists.
                    materializeChannel(c)
                    c.send(TdApi.GetChatHistory(CHANNEL_ID, 0L, 0, 5, false))
                }
            }
            val msgs = result.messages
            out.put("ok", true)
            out.put("history_msg_count", msgs?.size ?: 0)
            if (msgs != null && msgs.isNotEmpty()) out.put("newest_id", msgs.maxOf { it.id })
        } catch (e: Exception) {
            out.put("ok", false)
            out.put("error", "${e.javaClass.simpleName}: ${e.message}")
            // v16 diagnostic: does TDLib know the SUPERGROUP even though the
            // Chat object is missing? If this also fails, TDLib has never
            // seen the channel at all (sync/login issue, not a cache quirk).
            out.put("supergroup_known", try {
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeout(5_000L) {
                        c.send(TdApi.GetSupergroupFullInfo(CHANNEL_ID))
                    }
                }
                true
            } catch (_: Exception) { false })
        }
        return out
    }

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

        /** Shared instance so the watcher (and its TDLib DB) is never duplicated. */
        @Volatile
        private var instance: TelegramWatcher? = null

        fun get(context: Context): TelegramWatcher = instance ?: synchronized(this) {
            instance ?: TelegramWatcher(context.applicationContext).also { instance = it }
        }

        @Volatile
        private var nativeLoaded = false

        /** System.loadLibrary("tdjni") — guarded so it happens at most once per process. */
        private fun loadNativeOnce() {
            synchronized(this) {
                if (!nativeLoaded) {
                    System.loadLibrary("tdjni")
                    nativeLoaded = true
                }
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    /**
     * Create the TDLib client and start collecting updates. Idempotent.
     * Auth starts at the first UpdateAuthorizationState (WaitPhoneNumber):
     * if a phone number was persisted at the last auth it is submitted
     * automatically, otherwise the UI asks for one.
     */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        loadNativeOnce()

        val tdDir = File(ctx.filesDir, "tdlib").apply { mkdirs() }
        val c = TdClient(
            filesDir = tdDir.absolutePath,
            apiId = API_ID,
            apiHash = API_HASH
        )
        client = c
        c.init()

        lastId = readLastId()
        authState = AuthState.NOT_STARTED
        lastError = null

        val s = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = s
        s.launch {
            try {
                collectUpdates()
            } catch (e: Exception) {
                if (e is java.util.concurrent.CancellationException) throw e
                lastError = "Update stream error: ${e.message}"
                authState = AuthState.ERROR
                Log.e(TAG, "updates collection failed", e)
            }
        }
        // Surface background TDLib errors (async init / server issues) to the UI.
        s.launch {
            try {
                c.errors.collect { t ->
                    lastError = t.message ?: "TDLib error"
                    Log.w(TAG, "TDLib background error", t)
                }
            } catch (_: Exception) { }
        }
    }

    /** Stop everything: cancel coroutines, close the TDLib client, reset state. */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            scope?.cancel()
            client?.close()
        } catch (_: Exception) { }
        client = null
        scope = null
        authState = AuthState.NOT_STARTED
    }

    // ---------------------------------------------------------------- user input

    /**
     * Submit (or resubmit) the phone number. Valid in AWAITING_PHONE and
     * AWAITING_CODE per the TdApi docs for SetAuthenticationPhoneNumber.
     */
    fun submitPhoneNumber(phone: String) {
        val c = client ?: return
        launchSend(c) {
            val fn = TdApi.SetAuthenticationPhoneNumber(phone, null)
            c.send(fn)
        }
    }

    /** Submit the login code (state must be AWAITING_CODE). */
    fun submitCode(code: String) {
        val c = client ?: return
        if (authState != AuthState.AWAITING_CODE) {
            lastError = "Not waiting for a code (state: $authState)"
            return
        }
        launchSend(c) {
            c.send(TdApi.CheckAuthenticationCode(code))
        }
    }

    /** Submit the 2FA password (state must be AWAITING_PASSWORD). */
    fun submitPassword(password: String) {
        val c = client ?: return
        if (authState != AuthState.AWAITING_PASSWORD) {
            lastError = "Not waiting for a password (state: $authState)"
            return
        }
        launchSend(c) {
            c.send(TdApi.CheckAuthenticationPassword(password))
        }
    }

    // ---------------------------------------------------------------- internals

    private fun launchSend(c: TdClient, block: suspend () -> Unit) {
        val s = scope ?: return
        s.launch {
            try {
                block()
                lastError = null
            } catch (e: TdException) {
                // e.g. FLOOD_WAIT_x, PHONE_CODE_INVALID, 401 unauthorized.
                lastError = "TDLib error ${e.code}: ${e.message}"
                Log.w(TAG, "send failed", e)
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = "Send failed: ${e.message}"
                Log.e(TAG, "send failed", e)
            }
        }
    }

    private suspend fun collectUpdates() {
        val c = client ?: return
        c.updates.collect { update ->
            updatesReceived++
            lastUpdateTs = Instant.now().epochSecond
            lastUpdateType = update.javaClass.simpleName
            when (update) {
                is TdApi.UpdateAuthorizationState -> handleAuthState(c, update.authorizationState)
                // v19 rebuild: the tdlib-android 0.1.6 TdApi has NO
                // UpdateNewChannelMessage class -- the first v19 build failed
                // to compile on it. Channel/supergroup handling stays exactly
                // as in v1-v8 (this single branch), which is what worked.
                is TdApi.UpdateNewMessage -> handleNewMessage(update.message)
            }
        }
    }

    private suspend fun handleAuthState(c: TdClient, state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                authState = AuthState.AWAITING_PHONE
                // Auto-submit the Settings-saved number if there is one;
                // otherwise the auth screen collects it from the user.
                val saved = savedPhone(ctx)
                if (saved != null) {
                    launchSend(c) { c.send(TdApi.SetAuthenticationPhoneNumber(saved, null)) }
                }
            }
            is TdApi.AuthorizationStateWaitCode -> {
                authState = AuthState.AWAITING_CODE
            }
            is TdApi.AuthorizationStateWaitPassword -> {
                // 2FA: surface "password needed" to the UI.
                authState = AuthState.AWAITING_PASSWORD
                lastError = null
            }
            is TdApi.AuthorizationStateReady -> {
                authState = AuthState.READY
                ensureBaseline(c)
                // TDLib may reach Ready before it has synced the channel: the
                // baseline fetch then comes back empty and last_id stays 0.
                // Retry once after 15 s so a fresh install does not sit on
                // last_id=0 forever (the ARKM signal-loss root cause).
                if (lastId == 0L && !baselineRetryScheduled) {
                    baselineRetryScheduled = true
                    val s = scope ?: return
                    s.launch {
                        try {
                            delay(15_000)
                            ensureBaseline(c)
                        } catch (_: Exception) { }
                    }
                }
            }
            is TdApi.AuthorizationStateClosing,
            is TdApi.AuthorizationStateClosed,
            is TdApi.AuthorizationStateLoggingOut -> {
                authState = AuthState.CLOSED
            }
            else -> {
                // Registration / email / other-device-confirmation etc. are not
                // part of this watcher's flow; leave state as-is but stay honest.
                Log.i(TAG, "Unhandled auth state: ${state.javaClass.simpleName}")
            }
        }
    }


    /**
     * v14/v20: materialize the watched channel so GetChatHistory and the
     * update loop can work. GetChat is the fast path (works once TDLib has
     * synced the chat). When it fails, fall back to the saved invite link:
     * the channel is PRIVATE (no username), so a fresh install's TDLib
     * session never sees it until the invite is imported -- on the
     * 2026-12-24 install this left "Chat not found" forever even after the
     * v13 GetChat fix (GetChat only reads the LOCAL cache; it cannot fetch
     * an unknown chat from the server). The tdlib-android 0.1.6 TdApi has no
     * ImportTelegramInviteLink class; the invite-join function is
     * JoinChatByInviteLink (verified in the 0.1.6 classes.jar -- the same
     * name v15 shipped with). It materializes the chat from the server and
     * returns it even when the account is already a member (no re-invite is
     * created).
     */
    private suspend fun materializeChannel(c: TdClient) {
        try {
            c.send(TdApi.GetChat(CHANNEL_ID))
        } catch (e: Exception) {
            val link = savedInvite(ctx) ?: throw e // nothing configured to fix it
            Log.i(TAG, "GetChat failed (${e.message}); importing channel invite")
            c.send(TdApi.JoinChatByInviteLink(link))
            c.send(TdApi.GetChat(CHANNEL_ID)) // rethrows if the import did not stick
        }
    }

    /**
     * First transition to Ready with no stored baseline: fetch recent channel
     * history and store the newest message id, so historical posts are never
     * traded on. Mirrors scan_signals.py --init.
     */
    private suspend fun ensureBaseline(c: TdClient) {
        val stateFile = File(ctx.filesDir, "telegram_state.json")
        // A stored baseline only counts if it is non-zero: an empty first fetch
        // (TDLib not synced yet at the first Ready) used to leave last_id=0
        // with the file present, and the file then blocked every later retry
        // -- the ARKM signal was missed this way (2026-12-24).
        if (stateFile.exists() && readLastId() > 0L) return
        try {
            // v20: restore v14 materialization before reading history (GetChat
            // fast path, invite-import fallback -- see materializeChannel).
            // The v19 direct GetChatHistory alone cannot fix a cold session:
            // the Chat object must exist first, and for a private channel the
            // only way to create it is the invite import.
            materializeChannel(c)
            val result = c.send(TdApi.GetChatHistory(CHANNEL_ID, 0L, 0, 100, false))
            val msgs = result.messages
            if (msgs != null && msgs.isNotEmpty()) {
                val newest = msgs.maxOf { it.id }
                lastId = newest
                writeState(lastId)
                Log.i(TAG, "Baseline set to msg_id=$newest")
            } else {
                // Channel empty/unreachable: nothing to baseline, start from 0.
                lastId = 0L
            }
        } catch (e: TdException) {
            Log.w(TAG, "baseline fetch failed", e)
        }
    }

    /**
     * Every message in the watched channel is appended to channel_log.jsonl
     * ({"msg_id","date","text"}), then run through SignalParser; a signal newer
     * than the stored baseline is handed to [onSignal].
     */
    private fun handleNewMessage(message: TdApi.Message) {
        if (message.chatId != CHANNEL_ID) return

        val text = (message.content as? TdApi.MessageText)?.text?.text ?: ""
        val dateIso = Instant.ofEpochSecond(message.date.toLong()).toString()

        // Raw log line — same shape as the PC watcher's channel_log.jsonl.
        val line = JSONObject()
            .put("msg_id", message.id)
            .put("date", dateIso)
            .put("text", text)
            .toString()
        try {
            File(ctx.filesDir, "channel_log.jsonl").appendText(line + "\n")
        } catch (e: Exception) {
            Log.e(TAG, "channel_log append failed", e)
        }

        val sig = SignalParser.parse(text, message.id, dateIso)

        // Only process messages newer than the baseline (historical posts stay out).
        if (message.id > lastId) {
            lastId = message.id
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
                    onText?.invoke(text, message.id)
                } catch (e: Exception) {
                    Log.e(TAG, "onText callback failed", e)
                }
            }
        }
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