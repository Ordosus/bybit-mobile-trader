# Auto-trader: consumes Telegram channel log, executes signals on Bybit perps.
# Rules (2026-12-22, user-approved):
#  - market: USDT perpetual (linear)
#  - size: 20% of wallet balance per signal
#  - price cap: skip signals whose token price > MAX_TOKEN_PRICE (avoid pricey tokens for now)
#  - full management: market entry; DCA add when price crosses Усреднение; reduce-only SL at Стоп;
#    reduce-only TP ladder over Цели (equal quarters); orders re-synced on every position change
#  - updates: take-stem posts ("Фиксирую...") -> take 25% profit (if exactly one
#    open position); close stems ("закры", "выходим", "вышл", "отмен", "авар",
#    "emergency", "ликвид") -> close position; "Стоп: <price>" -> move SL.
#    Word lists below are prefixes covering all inflected forms (see comments there).
#  - content policy (user 2026-12-22): advertisement posts are never used;
#    analysis/politics/economics posts are logged as info only and NEVER traded
#    from without asking the user first
# State: bybit\trader_state.json ; audit log: bybit\trades.jsonl
import sys, os, re, json, time, math
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent.parent / "telegram"))
from scan_signals import parse_signal
from pybit.unified_trading import HTTP

HERE = Path(__file__).parent
STATE_FILE = HERE / "trader_state.json"
TRADES_LOG = HERE / "trades.jsonl"
CHANNEL_LOG = HERE.parent / "telegram" / "channel_log.jsonl"
CRED_FILE = os.path.join(os.environ.get("APPDATA", ""), "bybit", "oauth_token.json")
HEARTBEAT_FILE = HERE / "trader_heartbeat.json"

SIZE_FRACTION = 0.20
LEVERAGE = 5.0  # user-approved 2026-12-22: size = 20% of balance x leverage;
                # Bybit agent permissions cap margin leverage at 5x (see Neuro Trading perms),
                # so 5 is the max usable multiplier; contract-leverage cap (20x) is not binding here
MAX_TOKEN_PRICE = 100.0
LOOP_SEC = 15
TP_PARTS = 4
# Fee buffer for the break-even SL (user rule 2026-12-22 23:4x): offset the SL by
# commission on the favorable side (LONG above avg, SHORT below avg) so a stop-out
# nets out fees instead of giving them back. Bybit USDT-perp standard rates:
# maker 0.1% + taker 0.2% = 0.3%, which covers both maker+maker (double-limit)
# and maker+taker (limit+market) exit mixes.
FEE_MAKER = 0.001
FEE_TAKER = 0.002
FEE_BUFFER = FEE_MAKER + FEE_TAKER

# Stems are PREFIXES of every inflected form (Russian conjugation/declension):
# matching is substring-based (`w in text`), so each stem must be short enough
# to cover all forms yet specific enough to avoid false hits.
CLOSE_WORDS = ("закры", "выходим", "вышл", "выхож", "отмен", "авар", "emergency", "ликвид")
TAKE_WORDS = ("фиксир", "четверть", "частичн", "берем профит", "беру профит")
AD_WORDS = ("реклам", "промо", "подпис", "приглаш", "advertis", "sponsor", "марафон", "заходи")
# NOTE: bare URLs (t.me/, http://, https://) are NOT ad markers anymore — this
# channel's own analysis posts embed chart/internal links. Ads are identified by
# promo wording only; URL-only posts fall through to info-only classification.

def load_state():
    if STATE_FILE.exists():
        return json.loads(STATE_FILE.read_text(encoding="utf-8"))
    return {"log_offset": 0, "positions": {}}

def save_state(st):
    STATE_FILE.write_text(json.dumps(st, ensure_ascii=False, indent=1), encoding="utf-8")

def log(action, **kw):
    rec = {"ts": time.strftime("%Y-%m-%dT%H:%M:%S%z"), "action": action, **kw}
    with open(TRADES_LOG, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    print(f"ACTION {action}: {json.dumps(kw, ensure_ascii=False)}", flush=True)

def tick_to_price(s, sym, px=None):
    info = s.get_instruments_info(category="linear", symbol=sym)["result"]["list"][0]
    return info

def main():
    cred = json.load(open(CRED_FILE, encoding="utf-8-sig"))
    ai = cred["ai-account"]
    s = HTTP(api_key=ai["api_key"], api_secret=ai["api_secret"], testnet=False)
    st = load_state()

    def wallet_balance():
        w = s.get_wallet_balance(accountType="UNIFIED")["result"]["list"][0]
        return float(w.get("totalWalletBalance") or 0)

    def ticker_price(sym):
        t = s.get_tickers(category="linear", symbol=sym)["result"]["list"][0]
        return float(t["lastPrice"])

    def orders_of(sym):
        r = s.get_open_orders(category="linear", symbol=sym)
        return r["result"]["list"]

    def position_of(sym):
        r = s.get_positions(category="linear", symbol=sym)["result"]["list"]
        p = r[0] if r else None
        if p:
            return float(p["size"]) * (1 if p["side"] == "Buy" else -1)
        return 0.0

    def position_avg_price(sym):
        # true average entry after any fill (source of truth for BE / resync)
        r = s.get_positions(category="linear", symbol=sym)["result"]["list"]
        p = r[0] if r else None
        if p and float(p["size"]) > 0:
            ap = p.get("avgPrice")
            return float(ap) if ap else None
        return None

    def place_entry(side, sym, contracts):
        r = s.place_order(category="linear", symbol=sym, side=side, orderType="Market", qty=contracts)
        return r

    def place_dca_add(side, sym, dca_px, init_qty):
        # user rule (2026-12-22 22:5x): for NEW positions the DCA add is pre-placed
        # as a Limit order at the Усреднение level (exchange-side, no 15s spike gap),
        # same side as the position, 100% of initial size, GTC, not reduce-only.
        info = tick_to_price(s, sym)
        tick = float(info["priceFilter"]["tickSize"])
        qty_step = float(info["lotSizeFilter"]["qtyStep"])
        add_qty = int(init_qty / qty_step) * qty_step
        if add_qty < qty_step:
            return {"retCode": 110007, "retMsg": "add qty below lot step"}
        px = round(dca_px / tick) * tick
        qarg = int(add_qty) if add_qty == int(add_qty) else add_qty
        return s.place_order(category="linear", symbol=sym, side=side, orderType="Limit",
                             price=str(px), qty=qarg, timeInForce="GTC")

    def set_protect(sym, sl_px, tp_px):
        # SL + position TP in one trading-stop call (user rules 2026-12-22)
        tick = float(tick_to_price(s, sym)["priceFilter"]["tickSize"])
        r = s.set_trading_stop(category="linear", symbol=sym,
                               stopLoss=str(round(sl_px / tick) * tick), slTriggerBy="LastPrice",
                               takeProfit=str(round(tp_px / tick) * tick), tpTriggerBy="LastPrice")
        return r.get("retCode")

    def place_tps(sym, pos_side, targets, qty, tick, qty_step):
        ids = []
        side = "Sell" if pos_side > 0 else "Buy"
        # rule (user 2026-12-22): partial TP rungs; last rung = farthest target
        # (highest price for LONG, lowest for SHORT); qty rounded to lot step
        ts = sorted(targets, reverse=(pos_side < 0))
        base = int((qty / len(ts)) / qty_step) * qty_step
        parts = [base] * (len(ts) - 1)
        parts.append(qty - base * (len(ts) - 1))
        # snap each rung to the lot step (float dust caused ErrCode 10001)
        parts = [round(q / qty_step) * qty_step for q in parts]
        for t, q in zip(ts, parts):
            if q <= 0:
                continue
            qarg = int(q) if q == int(q) else round(q, 6)
            r = s.place_order(category="linear", symbol=sym, side=side, orderType="Limit",
                              price=str(round(t / tick) * tick), reduceOnly=True, qty=qarg)
            ids.append(r["result"]["orderId"])
        return ids

    def cancel_all_orders(sym):
        for o in orders_of(sym):
            try:
                s.cancel_order(category="linear", symbol=sym, orderId=o["orderId"])
            except Exception:
                pass

    def sync_orders(sym, pos, sig, sl_px=None):
        cancel_all_orders(sym)
        info = tick_to_price(s, sym)
        tick = float(info["priceFilter"]["tickSize"])
        qty_step = float(info["lotSizeFilter"]["qtyStep"])
        # rules (user 2026-12-22): SL at Стоп + position TP at farthest target
        # (highest for LONG, lowest for SHORT), plus partial ladder rungs
        far = max(sig["targets"]) if sig["side"] == "LONG" else min(sig["targets"])
        rc = set_protect(sym, sl_px or sig["stop"][0], far)
        tp_ids = place_tps(sym, pos, sig["targets"], abs(pos), tick, qty_step)
        return None, tp_ids, rc

    def set_leverage_try(sym):
        # best-effort: this account's API rejects set-leverage (ErrCode 10001 for
        # every value, incl. 1); on failure sizing falls back to the un-multiplied
        # rule so an entry can never fail on missing margin
        try:
            r = s.set_leverage(category="linear", symbol=sym, leverage=str(LEVERAGE))
            if r.get("retCode") != 0:
                log("leverage_set_failed", symbol=sym, retCode=r.get("retCode"), msg=r.get("retMsg"))
                return False
            return True
        except Exception as e:
            log("leverage_set_error", symbol=sym, err=str(e)[:120])
            return False

    def open_position(sig):
        sym = sig["pair"].replace("/", "")
        info = tick_to_price(s, sym)
        qty_step = float(info["lotSizeFilter"]["qtyStep"])
        tick = float(info["priceFilter"]["tickSize"])
        price = ticker_price(sym)
        token_px = sig["dca"][0] if sig.get("dca") else price
        if token_px > MAX_TOKEN_PRICE:
            log("signal_skipped_price_cap", pair=sig["pair"], price=token_px)
            return
        bal = wallet_balance()
        # leverage multiplier (user-approved 2026-12-22): notional = 20% x LEVERAGE.
        # Floor rule: Bybit rejects market entries < 5 USDT (reduce-only exempt).
        lev_ok = set_leverage_try(sym)
        notional = max(bal * SIZE_FRACTION * LEVERAGE, 5.0) if lev_ok else max(bal * SIZE_FRACTION, 5.0)
        coin = notional / price
        contracts = int(math.ceil(coin / qty_step)) * qty_step  # qty is in token units, multiple of lot step
        if contracts < 1:
            log("signal_skipped_too_small", pair=sig["pair"], notional=notional)
            return
        side = "Buy" if sig["side"] == "LONG" else "Sell"
        qarg = int(contracts) if contracts == int(contracts) else contracts
        r = place_entry(side, sym, qarg)
        log("entry_placed", symbol=sym, side=side, qty=contracts, order=r.get("result", {}).get("orderId"), retCode=r.get("retCode"))
        if r.get("retCode") != 0:
            return
        time.sleep(1)
        pos = position_of(sym)
        _, tp_ids, rc = sync_orders(sym, pos, sig)
        dca_px = sig["dca"][0] if sig.get("dca") else None
        # DCA must fire on a real cross: if price is already past dca at entry, skip it.
        dca_done = bool(dca_px and ((sig["side"] == "LONG" and price <= dca_px)
                                    or (sig["side"] == "SHORT" and price >= dca_px)))
        # user rule 2026-12-22 22:5x: for NEW positions the DCA add is pre-placed as
        # an exchange Limit order at the Усреднение level (no 15s spike gap). It is
        # cancelled once the first target is reached; on fill the resync branch below
        # re-ladders at the new size. If placement fails we fall back to the
        # market-watch path (dca_order_id stays None).
        dca_order_id = None
        if dca_px and not dca_done:
            r = place_dca_add(side, sym, dca_px, abs(pos))
            if r.get("retCode") == 0:
                dca_order_id = r["result"]["orderId"]
                log("dca_limit_placed", symbol=sym, orderId=dca_order_id,
                    price=dca_px, qty=abs(pos))
            else:
                log("dca_limit_failed", symbol=sym, retCode=r.get("retCode"),
                    msg=r.get("retMsg"))
        st["positions"][sym] = {
            "pair": sig["pair"], "side": sig["side"], "qty": pos,
            "init_qty": abs(pos), "avg_px": price, "be_done": False,
            "dca_done": dca_done, "dca_px": dca_px, "dca_order_id": dca_order_id,
            "sl_id": "trading-stop" if rc == 0 else None, "tp_ids": tp_ids, "sig": sig,
        }
        save_state(st)
        log("position_open", symbol=sym, qty=pos, sl="trading-stop" if rc == 0 else None,
            tps=tp_ids, dca_order_id=dca_order_id)

    def mentions_open(rec):
        up = rec["text"].upper()
        return any(p["pair"].split("/")[0] in up for p in st["positions"].values())

    def handle_updates(rec):
        text = rec["text"]
        low = text.lower()
        if any(w in low for w in AD_WORDS):
            log("post_skipped_ad", msg_id=rec["msg_id"])
            return
        # Only act on posts that clearly relate to an open trade:
        # either they name an open symbol, or there is exactly one open position
        # and the post is short (a genuine trade update, not analysis/essay).
        trade_like = mentions_open(rec) or (len(st["positions"]) == 1 and len(text) < 250)
        if not trade_like:
            log("post_logged_info", msg_id=rec["msg_id"])  # info only, never traded
            return
        m = re.search(r"Стоп\s*:\s*([\d.,]+)", text, re.I)
        if m and st["positions"]:
            px = float(m.group(1).replace(",", "."))
            for sym, p in st["positions"].items():
                cancel_all_orders(sym)
                info = tick_to_price(s, sym)
                tick = float(info["priceFilter"]["tickSize"])
                qty_step = float(info["lotSizeFilter"]["qtyStep"])
                far = max(p["sig"]["targets"]) if p["side"] == "LONG" else min(p["sig"]["targets"])
                rc = set_protect(sym, px, far)
                p["tp_ids"] = place_tps(sym, p["qty"], p["sig"]["targets"], abs(p["qty"]), tick, qty_step)
                p["sl_id"] = "trading-stop" if rc == 0 else None
                save_state(st)
                log("stop_moved", symbol=sym, price=px, retCode=rc)
            return
        open_syms = list(st["positions"].keys())
        if any(w in low for w in CLOSE_WORDS) and open_syms:
            for sym in open_syms:
                pos = st["positions"][sym]["qty"]
                if pos != 0:
                    side = "Sell" if pos > 0 else "Buy"
                    r = s.place_order(category="linear", symbol=sym, side=side, orderType="Market",
                                      qty=abs(pos), reduceOnly=True)
                    log("closed_by_update", symbol=sym, retCode=r.get("retCode"))
                cancel_all_orders(sym)
                del st["positions"][sym]
            save_state(st)
            return
        if any(w in low for w in TAKE_WORDS) and len(open_syms) == 1:
            sym = open_syms[0]
            pos = st["positions"][sym]["qty"]
            info = tick_to_price(s, sym)
            qty_step = float(info["lotSizeFilter"]["qtyStep"])
            cut = max(qty_step, round(abs(pos) * 0.25 / qty_step) * qty_step)  # true 25%, lot-step aligned
            if pos != 0:
                side = "Sell" if pos > 0 else "Buy"
                qcut = min(cut, abs(pos))
                qarg = int(qcut) if qcut == int(qcut) else round(qcut, 6)
                r = s.place_order(category="linear", symbol=sym, side=side, orderType="Market",
                                  qty=qarg, reduceOnly=True)
                log("partial_take_profit", symbol=sym, qty=qarg, retCode=r.get("retCode"))
            return

    def manage_positions():
        for sym in list(st["positions"].keys()):
            p = st["positions"][sym]
            pos = position_of(sym)
            if pos == 0:
                cancel_all_orders(sym)
                del st["positions"][sym]
                save_state(st)
                log("position_closed", symbol=sym)
                continue
            if abs(pos) != abs(p["qty"]):
                # size changed (DCA limit fill / TP fill / manual): refresh avg from
                # the exchange, mark a DCA fill, resync the ladder at the new size and
                # log any targets already crossed (user rule 2026-12-22 22:5x).
                p["avg_px"] = position_avg_price(sym) or p.get("avg_px")
                if p.get("dca_order_id") and abs(pos) > abs(p["qty"]):
                    p["dca_done"] = True
                    p["dca_order_id"] = None
                    log("dca_filled", symbol=sym, qty=pos)
                cur = ticker_price(sym)
                crossed = [t for t in p["sig"]["targets"]
                           if (p["side"] == "LONG" and cur >= t)
                           or (p["side"] == "SHORT" and cur <= t)]
                _, tp_ids, rc = sync_orders(sym, pos, p["sig"], p.get("avg_px") if p.get("be_done") else None)
                p["qty"] = pos
                p["tp_ids"] = tp_ids
                p["sl_id"] = "trading-stop" if rc == 0 else None
                save_state(st)
                log("orders_resynced", symbol=sym, qty=pos, crossed_targets=crossed, retCode=rc)
            # DCA add — two modes (user rules 2026-12-22):
            #  * limit mode (NEW positions): the add is a pre-placed exchange Limit
            #    order at the Усреднение level (dca_order_id). Keep it armed; if a
            #    resync cancelled it without a fill, re-place it.
            #  * market-watch mode (legacy positions, no dca_order_id): fire a market
            #    add when price crosses dca_px, then resync at the new size.
            if p.get("dca_px") and not p["dca_done"]:
                if p.get("dca_order_id"):
                    open_ids = {o["orderId"] for o in orders_of(sym)}
                    if p["dca_order_id"] not in open_ids:
                        # gone without a fill (e.g. a resync cancelled it) -> re-place
                        r = place_dca_add("Buy" if p["side"] == "LONG" else "Sell",
                                          sym, p["dca_px"], p["init_qty"])
                        if r.get("retCode") == 0:
                            p["dca_order_id"] = r["result"]["orderId"]
                            save_state(st)
                            log("dca_rearmed", symbol=sym, orderId=p["dca_order_id"])
                        else:
                            # placement failed -> fall back to market-watch
                            p["dca_order_id"] = None
                            save_state(st)
                            log("dca_rearm_failed_market_fallback", symbol=sym,
                                retCode=r.get("retCode"), msg=r.get("retMsg"))
                else:
                    px = ticker_price(sym)
                    trig = (p["side"] == "LONG" and px <= p["dca_px"]) or (p["side"] == "SHORT" and px >= p["dca_px"])
                    if trig:
                        # rule (user 2026-12-22): DCA add = 100% of initial position
                        info = tick_to_price(s, sym)
                        qty_step = float(info["lotSizeFilter"]["qtyStep"])
                        contracts = int(p["init_qty"] / qty_step) * qty_step
                        if contracts >= 1:
                            side = "Buy" if p["side"] == "LONG" else "Sell"
                            qarg = int(contracts) if contracts == int(contracts) else contracts
                            r = s.place_order(category="linear", symbol=sym, side=side, orderType="Market", qty=qarg)
                            log("dca_added", symbol=sym, qty=contracts, retCode=r.get("retCode"))
                            if r.get("retCode") == 0:
                                p["dca_done"] = True
                                p["avg_px"] = (p["avg_px"] + px) / 2  # equal-size add
                                # resync the TP ladder + trading-stop at the NEW size
                                # (same iteration) and report any target already crossed.
                                new_pos = position_of(sym)
                                cur = ticker_price(sym)
                                crossed = [t for t in p["sig"]["targets"]
                                           if (p["side"] == "LONG" and cur >= t)
                                           or (p["side"] == "SHORT" and cur <= t)]
                                _, tp_ids, rc = sync_orders(sym, new_pos, p["sig"],
                                                            p.get("avg_px") if p.get("be_done") else None)
                                p["qty"] = new_pos
                                p["tp_ids"] = tp_ids
                                p["sl_id"] = "trading-stop" if rc == 0 else None
                                save_state(st)
                                log("dca_resynced", symbol=sym, qty=new_pos,
                                    crossed_targets=crossed, retCode=rc)
            # rule (user 2026-12-22): first target reached -> SL to break-even, and
            # cancel any still-resting DCA add order (user rule 2026-12-22 22:5x).
            if not p.get("be_done") and p["sig"]["targets"]:
                t = p["sig"]["targets"]
                first = min(t) if p["side"] == "LONG" else max(t)
                far = max(t) if p["side"] == "LONG" else min(t)
                px = ticker_price(sym)
                hit = (p["side"] == "LONG" and px >= first) or (p["side"] == "SHORT" and px <= first)
                if hit:
                    # fee-adjusted break-even (user rule 2026-12-22 23:4x): offset the SL
                    # by commission on the favorable side (LONG above avg, SHORT below avg)
                    # so a stop-out nets out fees; set_protect rounds to the tick.
                    avg = p.get("avg_px") or px
                    be_px = avg * (1 + FEE_BUFFER) if p["side"] == "LONG" else avg * (1 - FEE_BUFFER)
                    rc = set_protect(sym, be_px, far)
                    if rc == 0:
                        p["be_done"] = True
                        if p.get("dca_order_id"):
                            try:
                                s.cancel_order(category="linear", symbol=sym, orderId=p["dca_order_id"])
                                p["dca_order_id"] = None
                                log("dca_cancelled_first_target", symbol=sym)
                            except Exception as e:
                                log("dca_cancel_error", symbol=sym, err=str(e)[:120])
                        save_state(st)
                        log("sl_breakeven_moved", symbol=sym, price=be_px)

    def read_new_records():
        if not CHANNEL_LOG.exists():
            return []
        lines = CHANNEL_LOG.read_text(encoding="utf-8").splitlines()
        recs = [json.loads(l) for l in lines[st["log_offset"]:] if l.strip()]
        st["log_offset"] = len(lines)
        return recs

    while True:
        for rec in read_new_records():
            # one bad record must never kill the trader (crash-loop fix)
            try:
                sig = parse_signal(rec["text"])
                if sig:
                    if sig["pair"].replace("/", "") in st["positions"]:
                        log("signal_skipped_duplicate", pair=sig["pair"])
                    else:
                        open_position(sig)
                else:
                    handle_updates(rec)
            except Exception as e:
                log("record_error", msg_id=rec["msg_id"], err=str(e)[:200])
        try:
            manage_positions()
        except Exception as e:
            log("manage_error", err=str(e)[:200])
        save_state(st)
        try:
            hb = {"ts": time.time(), "balance": wallet_balance()}
        except Exception:
            hb = {"ts": time.time(), "balance": None}
        HEARTBEAT_FILE.write_text(json.dumps(hb), encoding="utf-8")
        time.sleep(LOOP_SEC)

if __name__ == "__main__":
    main()