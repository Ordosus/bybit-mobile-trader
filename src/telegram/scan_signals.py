# Scan a Telegram channel for trade-signal posts (LONG/SHORT) and emit parsed signals.
# Usage:
#   python scan_signals.py            # one-shot: new signals since last run
#   python scan_signals.py --watch --interval 120   # loop
# State (last seen message id) stored in telegram\signal_state.json.
# New signals appended to bybit\signals.jsonl.
import sys, os, re, json, time, asyncio
from pathlib import Path
# telethon imported lazily so this module can be imported without it (e.g. by auto_trader)

HERE = Path(__file__).parent
SESSION = HERE / "account.session"
API_ID = 2040
API_HASH = "b18441a1ff607e10a989891a5462e627"
CHANNEL_ID = 1633253042
STATE_FILE = HERE / "signal_state.json"
SIGNALS_FILE = HERE.parent / "bybit" / "signals.jsonl"
CHANNEL_LOG = HERE / "channel_log.jsonl"
HEARTBEAT_FILE = HERE / "watcher_heartbeat.json"

# Header like: **BTC/USDT LONG** or LINEA/USDT SHORT (emoji optional, markdown optional)
HEADER_RE = re.compile(r"([A-Z0-9]{1,12})\s*/\s*(USDT|USDC|USD|PERP)\s*\*{0,2}\s*(LONG|SHORT)", re.I)
FIELD_RES = {
    "entry": re.compile(r"Вход\s*:\s*(.+)", re.I),
    "dca": re.compile(r"Усреднение\s*:\s*([\d.,\s]+)", re.I),
    "targets": re.compile(r"Цели\s*:\s*([\d.,\s]+)", re.I),
    "stop": re.compile(r"Стоп\s*:\s*([\d.,]+)", re.I),
}

def parse_signal(text: str):
    t = text.replace("*", "")
    m = HEADER_RE.search(t)
    if not m:
        return None
    sig = {"pair": f"{m.group(1)}/{m.group(2)}", "side": m.group(3).upper()}
    for name, rx in FIELD_RES.items():
        fm = rx.search(t)
        if fm:
            val = fm.group(1).strip()
            if name in ("dca", "targets", "stop"):
                nums = [float(x.replace(",", ".")) for x in re.split(r"[\s]+", val) if x]
                sig[name] = nums
            else:
                sig[name] = val
    # only count as signal if at least one numeric field parsed
    if not any(k in sig for k in ("dca", "targets", "stop")):
        return None
    return sig

async def scan(client, last_id, limit=30):
    ch = await client.get_entity(CHANNEL_ID)
    found = []
    raw = []
    latest_id = last_id
    async for msg in client.iter_messages(ch, limit=limit):
        latest_id = max(latest_id, msg.id)
        if last_id and msg.id <= last_id:
            continue
        text = msg.text or ""
        raw.append({"msg_id": msg.id, "date": msg.date.isoformat(), "text": text})
        sig = parse_signal(text)
        if sig:
            sig["msg_id"] = msg.id
            sig["date"] = msg.date.isoformat()
            found.append(sig)
    return found, raw, latest_id

def main():
    args = sys.argv[1:]
    watch = "--watch" in args
    init_only = "--init" in args
    show_all = "--show-all" in args
    interval = 120
    if "--interval" in args:
        interval = int(args[args.index("--interval") + 1])
    state = {}
    if STATE_FILE.exists():
        state = json.loads(STATE_FILE.read_text(encoding="utf-8"))
    last_id = state.get("last_id", 0)

    async def run():
        from telethon import TelegramClient
        client = TelegramClient(str(SESSION), API_ID, API_HASH)
        await client.start()
        if init_only:
            _, _, latest_id = await scan(client, 0, limit=1)
            state["last_id"] = latest_id
            STATE_FILE.write_text(json.dumps(state), encoding="utf-8")
            print(f"BASELINE set to msg_id={latest_id}", flush=True)
            await client.disconnect()
            return
        while True:
            # re-read state each loop: last_id must advance, else every cycle
            # re-logs the same recent messages (fixes duplicate spam)
            scan_from = 0 if show_all else state.get("last_id", 0)
            found, raw, latest_id = await scan(client, scan_from)
            if raw:
                with open(CHANNEL_LOG, "a", encoding="utf-8") as f:
                    for r in raw:
                        f.write(json.dumps(r, ensure_ascii=False) + "\n")
            max_id = max([s["msg_id"] for s in found] + [latest_id])
            if init_only:
                # baseline: record current position, emit nothing
                state["last_id"] = max_id
                STATE_FILE.write_text(json.dumps(state), encoding="utf-8")
                print(f"BASELINE set to msg_id={max_id}", flush=True)
                break
            for s in found:
                with open(SIGNALS_FILE, "a", encoding="utf-8") as f:
                    f.write(json.dumps(s, ensure_ascii=False) + "\n")
                print(f"NEW SIGNAL: {json.dumps(s, ensure_ascii=False)}", flush=True)
            state["last_id"] = max_id
            STATE_FILE.write_text(json.dumps(state), encoding="utf-8")
            HEARTBEAT_FILE.write_text(json.dumps({"ts": time.time()}), encoding="utf-8")
            if not watch:
                break
            await asyncio.sleep(interval)
        await client.disconnect()

    asyncio.run(run())

if __name__ == "__main__":
    main()