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
#   send_alert(text)    -> JSON string {ok, alert_chat_id?, error?} -- post a
#       monitor alert to the DEDICATED alert channel (v26)
#   materialize_alert() -> JSON string {ok, alert_chat_id?, error?} -- resolve
#       the alert channel from the saved invite link right now
#   set_alert_invite()  -- drop the cached alert-channel resolution (Kotlin
#       writes alert_channel_invite.txt first)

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

# State snapshot read by Java via status_json(). "state" uses exactly the
# TelegramWatcher.AuthState names so the Kotlin side maps them 1:1.
_state = {
    "state": "NOT_STARTED",
    "error": "",
    "last_scan_ts": 0,        # epoch seconds of the newest completed scan
    "msgs_reported": 0,       # messages handed to the bridge since start
    "channel_resolved": False,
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
        return link.split("/+", 1)[1].split("?")[0].split("/")[0]
    if "t.me/+" in link:
        return link.split("t.me/+", 1)[1].split("?")[0].split("/")[0]
    if "t.me/" in link:
        return link.split("t.me/", 1)[1].split("?")[0].split("/")[0]
    return link  # already a bare hash


def _await_input(item):
    """Block (on the loop) until Kotlin submits the queued value; -1 = stop."""
    while True:
        try:
            return item.get(timeout=0.2)
        except queue.Empty:
            if _stop.is_set():
                return -1


async def _sleep_checked(seconds):
    """Sleep in 0.2 s slices so stop() can unwind the loop promptly."""
    for _ in range(int(seconds / 0.2) + 1):
        if _stop.is_set():
            return
        await asyncio.sleep(0.2)


async def _auth_flow(client):
    """Drive the interactive login. Returns True when the session is
    authorized (or already was). Each wait is cancellable via stop()."""
    if await client.is_user_authorized():
        return True
    _set("AWAITING_PHONE")
    phone = _await_input(_q_phone)
    if phone == -1:
        raise RuntimeError("watcher stopped during auth")
    await client.start(phone_number=phone)
    if client.is_connected() and await client.is_user_authorized():
        return True
    # Telegram chose a harder path (code / 2FA); state updates arrive via
    # the SentCodeChange / PasswordChange events above.
    _set("AWAITING_CODE")
    code = _await_input(_q_code)
    if code == -1:
        raise RuntimeError("watcher stopped during auth")
    await client.start(phone_number=phone, code_callback=lambda: code)
    if await client.is_user_authorized():
        return True
    _set("AWAITING_PASSWORD")
    password = _await_input(_q_pw)
    if password == -1:
        raise RuntimeError("watcher stopped during auth")
    await client.start(phone_number=phone, code_callback=lambda: code, password=password)
    return await client.is_user_authorized()


async def _resolve_channel():
    """Resolve the watched signals channel. Fast path: get_entity by id
    (works whenever the account is a member). Fallback: import the invite
    link -- for a channel the session has never seen, the server API can
    still resolve the invite, which is the whole point of the Telethon
    switch (v22)."""
    global _entity, _last_seen
    from telethon.tl.functions.messages import CheckChatInviteRequest
    from telethon.tl import types

    try:
        _entity = await _client.get_entity(CHANNEL_ID)
        return _entity
    except Exception as e:
        print("get_entity(%d) failed: %s -- trying invite import" % (CHANNEL_ID, e))

    link = _saved_invite()
    if not link:
        raise RuntimeError(
            "channel %d not resolvable (%s) and no channel_invite.txt saved"
            % (CHANNEL_ID, type(e).__name__)
        )
    inv = await _client(CheckChatInviteRequest(_invite_hash(link)))
    if isinstance(inv, types.ChatInviteAlready):
        _entity = await _client.get_entity(inv.chan)
        return _entity
    raise RuntimeError(
        "invite resolved to %s, not ChatInviteAlready" % type(inv).__name__
    )


async def _resolve_alert_channel():
    """Resolve the DEDICATED alert channel (v26) from the saved invite link
    and cache the entity + chat id. The account created the channel, so the
    invite resolves as ChatInviteAlready."""
    global _alert_entity, _alert_chat_id
    from telethon.tl.functions.messages import CheckChatInviteRequest
    from telethon.tl import types

    link = _saved_alert_invite()
    if not link:
        raise RuntimeError("no alert-channel invite link saved")
    inv = await _client(CheckChatInviteRequest(_invite_hash(link)))
    if isinstance(inv, types.ChatInviteAlready):
        _alert_entity = await _client.get_entity(inv.chan)
        _alert_chat_id = int(inv.chan.id)
        return _alert_entity
    raise RuntimeError(
        "alert invite resolved to %s, not ChatInviteAlready" % type(inv).__name__
    )


async def _newest_id(entity):
    """Id of the newest message in the channel, or 0 when the channel is
    empty / has no readable history. Telethon: messages[0] is newest."""
    async for msg in _client.iter_messages(entity, limit=1):
        return msg.id
    return 0


async def _sent_code_update(client, update):
    # Telethon reports the sent login code through SentCodeUpdate /
    # SentCodeChange; surface both so the UI shows the right step.
    _set("AWAITING_CODE")


async def _main(files_dir, last_id, bridge):
    global _files_dir, _bridge, _loop, _client, _entity, _last_seen
    _files_dir = files_dir
    _bridge = bridge
    _last_seen = int(last_id or 0)
    _stop.clear()

    from telethon import TelegramClient, events, types

    _client = TelegramClient(
        os.path.join(_files_dir, "tgwatch.session"),
        API_ID,
        API_HASH,
    )
    _client.add_event_handler(_sent_code_update, events.SentCodeChange)

    _loop = asyncio.new_event_loop()
    asyncio.set_event_loop(_loop)

    try:
        await _client.start()  # connects; runs the interactive flow if needed
        if not await _client.is_user_authorized():
            # Auth needed: the phone/code/password queues are fed by the
            # auth screen. Surface the expected state and wait.
            saved_phone = _saved_phone()
            if saved_phone:
                _q_phone.put(saved_phone)  # auto-submit (same as the UI)
            _set("AWAITING_PHONE" if not saved_phone else "AWAITING_CODE")
            await _auth_flow(_client)
        _set("READY")

        entity = await _resolve_channel()
        _state["channel_resolved"] = True
        if _last_seen == 0:
            newest = await _newest_id(entity)
            if newest:
                _last_seen = newest
                _bridge.onBaseline(newest)

        while not _stop.is_set():
            await _sleep_checked(SCAN_INTERVAL)
            if _stop.is_set():
                break
            try:
                async for msg in _client.iter_messages(entity, limit=50):
                    if msg.id <= _last_seen:
                        break  # ids descend; we have seen this and everything after
                    _last_seen = msg.id
                    _state["msgs_reported"] += 1
                    date_iso = msg.date.isoformat() if msg.date else ""
                    _bridge.onMessage(msg.text or "", msg.id, date_iso)
                _state["last_scan_ts"] = int(time.time())
            except Exception as e:
                _set_error(_fmt_exc(e))
                # keep the loop alive; the next scan retries

        await _client.disconnect()
        _set("CLOSED")
    except Exception as e:
        _set_error(_fmt_exc(e))
        _set("CLOSED")


def start(files_dir, last_id, bridge):
    """Idempotent: returns immediately when the watcher thread is alive."""
    global _thread
    if _thread is not None and _thread.is_alive():
        return
    _stop.clear()
    _thread = threading.Thread(
        target=lambda: _loop.run_until_complete(_main(files_dir, last_id, bridge)),
        name="tgwatch",
        daemon=True,
    )
    _thread.start()


def status_json():
    st = dict(_state)
    # v26 monitor: alert-channel configuration is visible to the Kotlin side
    # (LAN monitor_status) so the PC can verify alerts are armed.
    st["alert_configured"] = _saved_alert_invite() is not None
    st["alert_chat_id"] = _alert_chat_id
    return json.dumps(st)


def _run_on_loop(coro_factory, timeout=PROBE_TIMEOUT):
    """Run a fresh coroutine on the watcher's asyncio loop from a Java
    thread. The loop only exists while the watcher is running; callers
    handle the RuntimeError (watcher not started)."""
    if _loop is None or _thread is None or not _thread.is_alive():
        raise RuntimeError("watcher not started")
    fut = asyncio.run_coroutine_threadsafe(coro_factory(), _loop)
    return fut.result(timeout=timeout)


async def _submit_phone(value):
    _q_phone.put(value)
    return json.dumps({"ok": True})


async def _submit_code(value):
    _q_code.put(value)
    return json.dumps({"ok": True})


async def _submit_password(value):
    _q_pw.put(value)
    return json.dumps({"ok": True})


def submit_phone(value):
    try:
        return _run_on_loop(lambda: _submit_phone(value or ""))
    except Exception as e:
        return json.dumps({"ok": False, "error": _fmt_exc(e)})


def submit_code(value):
    try:
        return _run_on_loop(lambda: _submit_code(value or ""))
    except Exception as e:
        return json.dumps({"ok": False, "error": _fmt_exc(e)})


def submit_password(value):
    try:
        return _run_on_loop(lambda: _submit_password(value or ""))
    except Exception as e:
        return json.dumps({"ok": False, "error": _fmt_exc(e)})


async def _status():
    out = dict(_state)
    out["py_thread_alive"] = _thread is not None and _thread.is_alive()
    out["loop_alive"] = _loop is not None
    return json.dumps(out)


async def _probe():
    """Live end-to-end test (probe channel): connect if needed, resolve the
    channel through the server, fetch the newest id. Reports timings so the
    PC can see exactly where a failure happens."""
    out = {"ok": False, "timings": {}}
    try:
        if _client is None:
            raise RuntimeError("watcher initializing")
        t0 = time.monotonic()
        connected = await _client.is_connected()
        out["timings"]["is_connected"] = round(time.monotonic() - t0, 2)
        if not connected:
            t1 = time.monotonic()
            await _client.connect()
            out["timings"]["connect"] = round(time.monotonic() - t1, 2)
        t2 = time.monotonic()
        entity = await _resolve_channel()
        out["timings"]["resolve"] = round(time.monotonic() - t2, 2)
        t3 = time.monotonic()
        newest = await _newest_id(entity)
        out["timings"]["newest_id_fetch"] = round(time.monotonic() - t3, 2)
        out["ok"] = True
        out["state"] = _state["state"]
        out["channel_resolved"] = _state["channel_resolved"]
        out["newest_id"] = newest
        out["last_id"] = _last_seen
        out["alert_configured"] = _saved_alert_invite() is not None
        out["alert_chat_id"] = _alert_chat_id
    except Exception as e:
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

async def _send_alert(text):
    out = {"ok": False}
    try:
        if _client is None:
            raise RuntimeError("watcher initializing")
        if not _client.is_connected():
            await _client.connect()
        entity = _alert_entity if _alert_entity is not None else await _resolve_alert_channel()
        await _client.send_message(entity, text)
        out["ok"] = True
        out["alert_chat_id"] = _alert_chat_id
    except Exception as e:
        out["error"] = _fmt_exc(e)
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