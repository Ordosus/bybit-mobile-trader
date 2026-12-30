# tgwatch.py -- Telethon transport for the Bybit Trader Telegram watcher.
#
# Replaces the TDLib transport (v22, user request 2026-12-27). TDLib's
# GetChat reads only its LOCAL cache, so on a fresh session it can never
# materialize a private channel it has not seen ("Chat not found" forever --
# proven across six configurations, v13-v21). Telethon resolves channels
# through the server API (get_entity by id works for any chat the account is
# a member of), and the exact same Telethon logic has run the PC watcher on
# this channel since 2026-12-22.
#
# This module is TRANSPORT ONLY. It owns the Telethon session (login,
# reconnect), resolves the watched channel, and reports every NEW channel
# message to the Java side through the bridge object passed to start().
# Signal parsing, baseline dedupe, channel_log.jsonl and engine routing all
# stay in Kotlin (TelegramWatcher.kt / SignalParser.kt) -- unchanged.
#
# Java-facing API (synchronous; Chaquopy attaches the calling Java thread):
#   start(files_dir, last_id, bridge)  idempotent; bridge needs
#       onMessage(text, msg_id, date_iso), onBaseline(msg_id),
#       onState(state, error)
#   status_json()   -> JSON string snapshot
#   probe()         -> JSON string live channel test (15 s cap)
#   submit_phone(s) / submit_code(s) / submit_password(s)
#   rebaseline()
#   stop()
#   send_alert(text)    -> JSON string {ok, alert_chat_id?, error?, queued?}
#       -- post a monitor alert to the DEDICATED alert channel (v26); v27:
#       a failed send is queued (alert_queue.json) and retried automatically
#       on later scan cycles once the connection is back
#   materialize_alert() -> JSON string {ok, alert_chat_id?, error?} -- resolve
#       the alert channel from the saved invite link right now
#   set_alert_invite()  -- drop the cached alert-channel resolution
#
# v27 (2026-12-30): the scan loop is time-capped and self-reconnecting --
# a dropped connection heals in-loop instead of stalling ingestion silently
# (the 12-29/12-30 failure), scan_errors counts consecutive failures for the
# Kotlin watchdog, and last_scan_ts advances only on successful scans.

import asyncio
import json
import os
import queue
import threading
import time

API_ID = 2040
API_HASH = "b18441a1ff607e10a989891a5462e627"
CHANNEL_ID = 1633253042

SCAN_INTERVAL = 60      # seconds between channel scans (PC watcher uses 120;
                        # 60 keeps signal latency low at negligible battery cost)
PROBE_TIMEOUT = 15      # seconds, hard cap for probe()/rebaseline()
SCAN_TIMEOUT_S = 60     # v27: hard cap for ONE scan -- a stale connection can
                        # hang the iter_messages await forever (the
                        # 2026-12-29 signature); on timeout the loop treats it
                        # as a scan failure and forces a reconnect.
ALERT_QUEUE_MAX = 10    # v27: pending alert texts kept for retry after an
                        # outage (oldest dropped past this cap)

# State snapshot read by Java via status_json(). "state" uses exactly the
# TelegramWatcher.AuthState names so the Kotlin side maps them 1:1.
_state = {
    "state": "NOT_STARTED",
    "error": "",
    "last_scan_ts": 0,        # epoch seconds of the newest SUCCESSFUL scan
                              # (v27: no longer advanced on failed scans --
                              # the stall watchdog must see through failures)
    "msgs_reported": 0,       # messages handed to the bridge since start
    "channel_resolved": False,
    "scan_errors": 0,         # v27: CONSECUTIVE failed scans (reset on success)
    "last_scan_error": "",    # v27: text of the most recent scan failure
}

_files_dir = ""
_bridge = None
_loop = None
_thread = None
_stop = threading.Event()

_client = None
_entity = None
_last_seen = 0

# v26 alert channel: monitor alerts (engine crash/hang, watcher stall/error)
# are posted HERE -- a separate private channel the user created for alerts --
# resolved from alert_channel_invite.txt with the same invite-import logic.
_alert_entity = None
_alert_chat_id = 0

_q_phone = queue.Queue()
_q_code = queue.Queue()
_q_pw = queue.Queue()

# v27 alert retry queue: alerts that failed to post (network outage at fire
# time -- e.g. the 2026-12-30 engine-hang DM that never reached the channel)
# are kept here and flushed on later scan cycles once the connection is back.
# Persisted to alert_queue.json so an app restart does not lose them.
_alert_queue = []
_alert_q_lock = threading.Lock()


def _fmt_exc(e):
    return "%s: %s" % (type(e).__name__, e)


def _set(state, error=""):
    _state["state"] = state
    _state["error"] = error or ""
    if _bridge is not None:
        try:
            _bridge.onState(state, _state["error"])
        except Exception as e:
            print("bridge.onState failed: %s" % e)


def _set_error(error):
    # Keep the current state; only the error text changes (channel/scan
    # problems while auth stays READY).
    _state["error"] = error or ""
    if _bridge is not None:
        try:
            _bridge.onState(_state["state"], _state["error"])
        except Exception as e:
            print("bridge.onState failed: %s" % e)


def _read_text(name):
    p = os.path.join(_files_dir, name)
    try:
        with open(p, "r", encoding="utf-8") as f:
            return f.read().strip() or None
    except OSError:
        return None


def _saved_phone():
    return _read_text("telegram_phone.txt")


def _saved_invite():
    return _read_text("channel_invite.txt")


def _saved_alert_invite():
    return _read_text("alert_channel_invite.txt")


def _invite_hash(link):
    # https://t.me/+HASH  |  t.me/+HASH  |  t.me/HASH  |  bare hash
    link = (link or "").strip()
    if "/+" in link:
        return link.split("/+")[-1].split("?")[0]
    if "t.me/" in link:
        return link.split("t.me/")[-1].lstrip("+").split("?")[0]
    return link.lstrip("+")


async def _await_input(q):
    # Poll a thread-safe queue from the event loop; Java threads feed it.
    # Wakes promptly on stop().
    while True:
        try:
            return q.get_nowait()
        except queue.Empty:
            if _stop.is_set():
                raise RuntimeError("watcher stopped")
            await asyncio.sleep(0.2)


async def _sleep_checked(seconds):
    # sleep that wakes early on stop()
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if _stop.is_set():
            return
        await asyncio.sleep(0.2)


# --- Telethon login callbacks (all may be coroutines; Telethon awaits them) --

async def _phone_provider():
    # Always show the phone field first (user request 2026-12-27: the number
    # must be entered manually). The auth screen pre-fills the saved number,
    # so this is usually a single confirm-submit. Auto-submitting the saved
    # number instead would hide the phone field AND ask Telegram for a code
    # on every app start (FloodWait risk).
    _set("AWAITING_PHONE")
    return await _await_input(_q_phone)


async def _code_provider():
    _set("AWAITING_CODE")
    return await _await_input(_q_code)


async def _password_provider():
    _set("AWAITING_PASSWORD")
    return await _await_input(_q_pw)


async def _resolve_channel():
    from telethon.tl.functions.messages import CheckChatInviteRequest
    from telethon.tl import types

    # Primary: server-side fetch by id. Works for a channel the account is a
    # member of even when this session has never cached it -- the exact gap
    # that made TDLib fail forever on a fresh install.
    try:
        return await _client.get_entity(CHANNEL_ID)
    except Exception as e_primary:
        link = _saved_invite()
        if not link:
            raise RuntimeError(
                "get_entity(%d) failed: %s (no invite link saved)" % (CHANNEL_ID, e_primary)
            ) from e_primary
        # Fallback: import the saved invite link. The account is already a
        # member (CheckChatInvite -> ChatInviteAlready), which materializes
        # the chat server-side.
        inv = await _client(CheckChatInviteRequest(_invite_hash(link)))
        if isinstance(inv, types.ChatInviteAlready):
            # Telethon 1.46 names the carried chat `chat` (the `chan` spelling
            # raises AttributeError -- verified live 2026-12-29). This fallback
            # never exercised before (get_entity covers member chats), so the
            # wrong attribute name stayed latent until the alert channel hit it.
            chat = getattr(inv, "chat", None) or getattr(inv, "chan", None)
            if chat is None:
                raise RuntimeError("ChatInviteAlready carries no chat object") from e_primary
            return await _client.get_entity(chat)
        raise RuntimeError(
            "invite resolved to %s, not ChatInviteAlready" % type(inv).__name__
        ) from e_primary


async def _resolve_alert_channel():
    # v26: the DEDICATED alert channel (user-created private channel for
    # monitor alerts). Resolved from alert_channel_invite.txt with the same
    # invite-import logic; the account created it, so the invite resolves
    # as ChatInviteAlready.
    global _alert_entity, _alert_chat_id
    from telethon.tl.functions.messages import CheckChatInviteRequest
    from telethon.tl import types

    link = _saved_alert_invite()
    if not link:
        raise RuntimeError("no alert-channel invite link saved")
    inv = await _client(CheckChatInviteRequest(_invite_hash(link)))
    if isinstance(inv, types.ChatInviteAlready):
        # Telethon names the carried chat `chat` (verified live on 1.46.0:
        # attribute `chan` does NOT exist -- it raised AttributeError on the
        # phone). Accept `chat` first, `chan` as a legacy fallback.
        chat = getattr(inv, "chat", None) or getattr(inv, "chan", None)
        if chat is None:
            raise RuntimeError("ChatInviteAlready carries no chat object")
        _alert_entity = await _client.get_entity(chat)
        _alert_chat_id = int(chat.id)
        return _alert_entity
    raise RuntimeError(
        "alert invite resolved to %s, not ChatInviteAlready" % type(inv).__name__
    )


async def _newest_id(entity):
    newest = 0
    async for msg in _client.iter_messages(entity, limit=1):
        if msg.id > newest:
            newest = msg.id
    return newest


async def _scan_once():
    # _entity AND _last_seen are assigned below: without the global
    # declarations Python treats them as function-locals and the reads
    # crash (UnboundLocalError -- proven on-device, builds 5 and 6).
    global _entity, _last_seen
    if _entity is None:
        # Channel not resolved yet (first attempt failed or never ran):
        # retry resolution every cycle so transient failures self-heal.
        _entity = await _resolve_channel()
        _state["channel_resolved"] = True
    fresh = []
    async for msg in _client.iter_messages(_entity, limit=30):
        if msg.id > _last_seen:
            fresh.append(msg)
    if not fresh:
        _state["last_scan_ts"] = int(time.time())
        return
    fresh.sort(key=lambda m: m.id)
    for msg in fresh:
        _bridge.onMessage(msg.text or "", int(msg.id), msg.date.isoformat())
        _state["msgs_reported"] += 1
    _last_seen = fresh[-1].id
    _state["last_scan_ts"] = int(time.time())


async def _main(files_dir, last_id, bridge):
    global _client, _entity, _last_seen, _bridge
    from telethon import TelegramClient

    _bridge = bridge
    _last_seen = int(last_id or 0)
    # Session file lives in the app's private files dir and survives restarts
    # and `adb install -r` (same as the old TDLib session did).
    _client = TelegramClient(os.path.join(files_dir, "tg_session"), API_ID, API_HASH)

    # ---- auth loop: connect, then drive the interactive login through the
    # UI-fed queues. Exits on READY (authorized) or stop.
    while not _stop.is_set():
        try:
            if not _client.is_connected():
                await _client.connect()
            if await _client.is_user_authorized():
                break
            await _client.start(
                phone=_phone_provider,
                password=_password_provider,
                code_callback=_code_provider,
            )
            if await _client.is_user_authorized():
                break
            raise RuntimeError("start() returned without authorization")
        except Exception as e:
            _set("ERROR", _fmt_exc(e))
            wait = getattr(e, "seconds", None)  # FloodWaitError carries .seconds
            await _sleep_checked(min(300, int(wait) + 5) if wait else 5)
            continue

    if _stop.is_set():
        await _client.disconnect()
        _set("CLOSED")
        return

    _set("READY")

    # ---- channel materialization + baseline (never trade on history,
    # same semantics as the PC watcher's --init and the old Kotlin baseline)
    try:
        _entity = await _resolve_channel()
        _state["channel_resolved"] = True
        if _last_seen == 0:
            newest = await _newest_id(_entity)
            if newest:
                _last_seen = newest
                _bridge.onBaseline(newest)
    except Exception as e:
        # Auth is fine; the channel is not. Surface it -- the scan loop
        # re-resolves every cycle while _entity stays None.
        _set_error(_fmt_exc(e))

    # v27: reset scan health + load any alerts queued while the app was down.
    _state["scan_errors"] = 0
    _state["last_scan_error"] = ""
    _load_alert_queue()

    # ---- scan loop (mirrors scan_signals.py: iter_messages + id filter)
    # v27 hardening (2026-12-30 daily check): each scan is time-capped --
    # a stale connection can hang the await forever with no exception (the
    # 12-29 signature that stalled ingestion for 21 h). On ANY failure (error
    # or timeout) the loop forces a fresh connection, so a dropped connection
    # self-heals instead of stalling silently; scan_errors counts consecutive
    # failures (the Kotlin watchdog alerts/restarts past a threshold), and
    # last_scan_ts advances ONLY on success -- the stall watchdog can no
    # longer be blinded by "scanning but failing" cycles.
    while not _stop.is_set():
        try:
            await asyncio.wait_for(_scan_once(), timeout=SCAN_TIMEOUT_S)
            _state["scan_errors"] = 0
            _state["last_scan_error"] = ""
            await _flush_alert_queue()  # never raises; keeps queue on failure
        except Exception as e:
            _state["scan_errors"] += 1
            _state["last_scan_error"] = _fmt_exc(e)
            _set_error(_fmt_exc(e))
            # is_connected() can lie about a dead socket, so force a fresh
            # connection after every failed scan (disconnect may itself fail;
            # that is fine -- connect() below is what matters).
            try:
                await _client.disconnect()
            except Exception:
                pass
            try:
                await _client.connect()
            except Exception as ce:
                _state["last_scan_error"] += " | reconnect: %s" % _fmt_exc(ce)
        await _sleep_checked(SCAN_INTERVAL)

    await _client.disconnect()
    _set("CLOSED")


# ------------------------------------------------------------- Java-facing

def start(files_dir, last_id, bridge):
    global _thread, _loop, _bridge, _files_dir
    _files_dir = files_dir
    _bridge = bridge
    if _thread is not None and _thread.is_alive():
        return  # already running (service restart inside the same process)
    _stop.clear()
    _loop = asyncio.new_event_loop()

    def run():
        asyncio.set_event_loop(_loop)
        try:
            _loop.run_until_complete(_main(files_dir, last_id, bridge))
        except Exception as e:
            _set("ERROR", _fmt_exc(e))
        finally:
            try:
                _loop.close()
            except Exception:
                pass

    _thread = threading.Thread(target=run, name="tgwatch", daemon=True)
    _thread.start()


def status_json():
    st = dict(_state)
    # v26 monitor: alert-channel configuration is visible to the Kotlin side
    # (LAN monitor_status) so the PC can verify alerts are armed.
    st["alert_configured"] = _saved_alert_invite() is not None
    st["alert_chat_id"] = _alert_chat_id
    # v27 monitor: scan health + alert queue depth (LAN watcher_status).
    with _alert_q_lock:
        st["alert_queue_len"] = len(_alert_queue)
    return json.dumps(st)


def submit_phone(value):
    _q_phone.put((value or "").strip())


def submit_code(value):
    _q_code.put((value or "").strip())


def submit_password(value):
    _q_pw.put(value or "")


def _run_on_loop(coro_factory, timeout=PROBE_TIMEOUT):
    # Run a coroutine on the watcher's loop from a Java thread.
    if _loop is None or _thread is None or not _thread.is_alive():
        raise RuntimeError("watcher not started")
    fut = asyncio.run_coroutine_threadsafe(coro_factory(), _loop)
    return fut.result(timeout=timeout)


async def _probe():
    out = {
        "ok": False,
        "auth_state": _state["state"],
        "channel_id": CHANNEL_ID,
        "last_id": _last_seen,
        "updates_received": _state["msgs_reported"],
        "last_update_ts": _state["last_scan_ts"],
        "last_update_type": "channel_scan",
        "invite_configured": _saved_invite() is not None,
        "alert_configured": _saved_alert_invite() is not None,
        "alert_chat_id": _alert_chat_id,
    }
    try:
        if _client is None:
            raise RuntimeError("watcher initializing")
        if not _client.is_connected():
            await _client.connect()
        entity = _entity if _entity is not None else await _resolve_channel()
        ids = []
        async for msg in _client.iter_messages(entity, limit=5):
            ids.append(int(msg.id))
        out["ok"] = True
        out["history_msg_count"] = len(ids)
        if ids:
            out["newest_id"] = max(ids)
        _state["channel_resolved"] = True
    except Exception as e:
        out["ok"] = False
        out["error"] = _fmt_exc(e)
    return json.dumps(out)


def probe():
    try:
        return _run_on_loop(_probe)
    except Exception as e:
        return json.dumps({"ok": False, "error": _fmt_exc(e)})


async def _rebaseline():
    global _entity, _last_seen
    try:
        entity = await _resolve_channel()
        _entity = entity
        _state["channel_resolved"] = True
        if _last_seen == 0:
            newest = await _newest_id(entity)
            if newest:
                _last_seen = newest
                _bridge.onBaseline(newest)
    except Exception as e:
        _set_error(_fmt_exc(e))


def rebaseline():
    try:
        _run_on_loop(_rebaseline)
    except Exception:
        pass  # fire-and-forget; errors surface via state/error


# ------------------------------------------------------------- v26 alert channel

def _alert_queue_path():
    return os.path.join(_files_dir, "alert_queue.json")


def _load_alert_queue():
    # Called once per watcher start: restores alerts queued before a restart.
    global _alert_queue
    try:
        with open(_alert_queue_path(), "r", encoding="utf-8") as f:
            q = json.load(f)
        if isinstance(q, list):
            _alert_queue = [str(x) for x in q][-ALERT_QUEUE_MAX:]
    except Exception:
        _alert_queue = []


def _save_alert_queue():
    try:
        with open(_alert_queue_path(), "w", encoding="utf-8") as f:
            json.dump(_alert_queue, f, ensure_ascii=False)
    except Exception as e:
        print("alert queue save failed: %s" % e)


def _queue_alert(text):
    with _alert_q_lock:
        if text not in _alert_queue:
            _alert_queue.append(text)
        del _alert_queue[:-ALERT_QUEUE_MAX]  # keep the newest ALERT_QUEUE_MAX
        _save_alert_queue()


async def _flush_alert_queue():
    # Retry pending alerts after an outage. Never raises: failures simply
    # stay queued for the next cycle.
    with _alert_q_lock:
        pending = list(_alert_queue)
    if not pending:
        return
    for text in pending:
        try:
            await _post_alert(text)
        except Exception:
            continue
        with _alert_q_lock:
            try:
                _alert_queue.remove(text)
            except ValueError:
                pass
            _save_alert_queue()


async def _post_alert(text):
    # Core send: raises on ANY failure (queueing/retry handled by callers).
    if _client is None:
        raise RuntimeError("watcher initializing")
    if not _client.is_connected():
        await _client.connect()
    entity = _alert_entity if _alert_entity is not None else await _resolve_alert_channel()
    await _client.send_message(entity, text)


async def _send_alert(text):
    out = {"ok": False}
    try:
        await _post_alert(text)
        out["ok"] = True
        out["alert_chat_id"] = _alert_chat_id
    except Exception as e:
        out["error"] = _fmt_exc(e)
        # v27: queue for retry -- flushed on later scan cycles once the
        # connection is back (the 12-30 hang-alert DM was lost this way).
        _queue_alert(text)
        out["queued"] = True
    return json.dumps(out)


def send_alert(text):
    try:
        return _run_on_loop(lambda: _send_alert(text or ""), timeout=PROBE_TIMEOUT)
    except Exception as e:
        return json.dumps({"ok": False, "error": _fmt_exc(e)})


async def _materialize_alert():
    out = {"ok": False}
    try:
        if _client is None:
            raise RuntimeError("watcher initializing")
        if not _client.is_connected():
            await _client.connect()
        await _resolve_alert_channel()
        out["ok"] = True
        out["alert_chat_id"] = _alert_chat_id
    except Exception as e:
        out["error"] = _fmt_exc(e)
    return json.dumps(out)


def materialize_alert():
    try:
        return _run_on_loop(_materialize_alert)
    except Exception as e:
        return json.dumps({"ok": False, "error": _fmt_exc(e)})


def set_alert_invite():
    # Kotlin writes alert_channel_invite.txt first; this only drops the
    # cached resolution so the next send/materialize re-resolves it.
    global _alert_entity, _alert_chat_id
    _alert_entity = None
    _alert_chat_id = 0


def stop():
    _stop.set()