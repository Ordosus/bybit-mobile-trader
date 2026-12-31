package com.ordosus.bybittrader

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.round

/**
 * Full Kotlin port of the PC trading engine `src/bybit/auto_trader.py`.
 *
 * Every user-approved trading rule is mirrored line-for-line:
 *  - sizing: notional = 20% of wallet balance (x LEVERAGE when the API accepts
 *    set-leverage, which it never does on this account), floor 5 USDT, qty in
 *    token units rounded UP to the lot step, min 1 token;
 *  - price cap: signals whose token price > 100 USDT are skipped;
 *  - new positions: TWO entry modes (user rule 2027-01-01) --
 *    market entry ("Вход: по рынку") -> DCA add pre-placed as GTC Limit at
 *    the Усреднение level (100% of initial size, NOT reduce-only, orderId
 *    tracked); limit entry ("Вход: лимитки P1 P2") -> one GTC Limit order
 *    per level (qty split, NO DCA armed), tracked as pending until the
 *    manage loop adopts the first fill -> TP ladder rungs at all targets
 *    (lot-step aligned, last rung at the farthest target) -> trading-stop
 *    carrying SL + TP backstop at the farthest target;
 *  - 15-s manage loop: DCA limit armed/re-arm + market-watch fallback, size
 *    mismatch resync (avg_px from exchange), fee-adjusted break-even
 *    (FEE_BUFFER 0.003 on the favorable side), TAKE 25% lot-aligned cut,
 *    CLOSE handling, and the CLOSE/TAKE/AD word-stem classification exactly
 *    as the Python (substring stems cover Russian inflections).
 *
 * Signals arrive from the PC watcher over the LAN agent (Telegram/Telethon
 * cannot run natively on Android); state is persisted to
 * <filesDir>/trader_state.json with the same field names as the PC file, and
 * the audit log to <filesDir>/trades.jsonl. Writes are atomic (tmp + rename).
 */
class TradingEngine(private val ctx: Context) {

    companion object {
        private const val TAG = "TradingEngine"

        // --- constants mirrored from auto_trader.py ---
        const val LOOP_SEC_MS = 15_000L
        const val SIZE_FRACTION = 0.10 // user rule 2026-12-24: 10% of balance, pre-leverage budget
        const val LEVERAGE = 5.0
        // price-cap rule REMOVED 2026-12-24 per user (MAX_TOKEN_PRICE deleted)
        const val FEE_MAKER = 0.001
        const val FEE_TAKER = 0.002
        const val FEE_BUFFER = FEE_MAKER + FEE_TAKER // 0.003

        // Stems are PREFIXES of every inflected form (substring matching, as
        // in the Python: `w in text`).
        val CLOSE_WORDS = listOf(
            "закры", "выходим", "вышл", "выхож", "отмен", "авар", "emergency", "ликвид")
        val TAKE_WORDS = listOf(
            "фиксир", "четверть", "частичн", "берем профит", "беру профит")
        val AD_WORDS = listOf(
            "реклам", "промо", "подпис", "приглаш", "advertis", "sponsor", "марафон", "заходи")
        // Bare URLs are NOT ad markers (the channel's own analysis posts embed
        // chart links) — promo wording only, same as the Python fix of 19:26.
    }

    /** Parsed signal — mirrors the dict scan_signals.parse_signal emits. */
    data class Signal(
        val pair: String,        // e.g. "BTC/USDT"
        val side: String,        // "LONG" | "SHORT"
        val entry: String,       // raw entry text as in the post
        val dca: List<Double>,   // Усреднение levels
        val targets: List<Double>, // Цели
        val stop: Double,        // Стоп (normalized scalar)
        val msgId: Long,
        val date: String
    ) {
        fun symbol() = pair.replace("/", "")

        /** State-schema mirror of the Python `sig` sub-object (stop kept as a
         *  one-element list so PC/phone trader_state.json stay comparable). */
        fun sigJson(): JSONObject {
            val o = JSONObject()
            o.put("pair", pair)
            o.put("side", side)
            o.put("entry", entry)
            val dcaArr = JSONArray()
            dca.forEach { dcaArr.put(it) }
            o.put("dca", dcaArr)
            val tgtArr = JSONArray()
            targets.forEach { tgtArr.put(it) }
            o.put("targets", tgtArr)
            val stopArr = JSONArray()
            stopArr.put(stop)
            o.put("stop", stopArr)
            o.put("msg_id", msgId)
            if (date.isNotEmpty()) o.put("date", date)
            return o
        }
    }

    // --- files ---
    private val stateFile = File(ctx.filesDir, "trader_state.json")
    private val tradesLog = File(ctx.filesDir, "trades.jsonl")
    private val client = BybitClient(ctx)

    // --- signal queue: LAN agent threads enqueue, the engine thread drains ---
    private val pending = ArrayDeque<JSONObject>()
    private val lock = Any()

    private val st: JSONObject = loadState()

    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)

    // --- regexes mirrored from scan_signals.py / auto_trader.py ---
    private val headerRe =
        Regex("([A-Z0-9]{1,12})\\s*/\\s*(USDT|USDC|USD|PERP)\\s*\\*{0,2}\\s*(LONG|SHORT)",
            RegexOption.IGNORE_CASE)
    private val entryRe = Regex("Вход\\s*:\\s*(.+)", RegexOption.IGNORE_CASE)
    private val dcaRe = Regex("Усреднение\\s*:\\s*([\\d.,\\s]+)", RegexOption.IGNORE_CASE)
    private val targetsRe = Regex("Цели\\s*:\\s*([\\d.,\\s]+)", RegexOption.IGNORE_CASE)
    private val stopFieldRe = Regex("Стоп\\s*:\\s*([\\d.,]+)", RegexOption.IGNORE_CASE)
    private val stopUpdateRe = Regex("Стоп\\s*:\\s*([\\d.,]+)", RegexOption.IGNORE_CASE)

    // ---------------------------------------------------------------- state

    private fun loadState(): JSONObject {
        return try {
            if (stateFile.exists()) JSONObject(stateFile.readText())
            else JSONObject().put("log_offset", 0).put("positions", JSONObject())
        } catch (e: Exception) {
            Log.w(TAG, "state unreadable, starting fresh: ${e.message}")
            JSONObject().put("log_offset", 0).put("positions", JSONObject())
        }
    }

    /** Atomic write: temp file + rename, so a crash mid-write can't corrupt
     *  state (the Python just overwrites; this is strictly safer). */
    private fun saveState() {
        val text = st.toString(1)
        val tmp = File(ctx.filesDir, "trader_state.json.tmp")
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(stateFile)) {
                // rename failed (rare) — fall back to direct write
                stateFile.writeText(text)
            }
        } catch (e: Exception) {
            Log.w(TAG, "save_state failed: ${e.message}")
        }
    }

    /** Audit log line — mirrors trades.jsonl records: {"ts", "action", ...}. */
    private fun log(action: String, vararg fields: Pair<String, Any?>) {
        val rec = JSONObject()
        rec.put("ts", iso.format(Date()))
        rec.put("action", action)
        for ((k, v) in fields) {
            if (v != null) rec.put(k, v)
        }
        val line = rec.toString()
        synchronized(lock) {
            try { tradesLog.appendText(line + "\n") } catch (e: Exception) {
                Log.w(TAG, "trades.jsonl append failed: ${e.message}")
            }
        }
        Log.i(TAG, "ACTION $action $line")
    }

    // --------------------------------------------------------------- numbers

    /** Python `int(x)` truncation toward zero, then * step. BigDecimal
     *  path: the double multiply (n * step) emitted IEEE dust (17*0.1 =
     *  1.7000000000000002) that Bybit rejects with retCode 10001 "Qty
     *  invalid" -- the ICP ladder silently never placed on 12-24/25. */
    private fun floorToStep(x: Double, step: Double): Double {
        val bd = java.math.BigDecimal.valueOf(x)
        val bs = java.math.BigDecimal.valueOf(step)
        val n = bd.divide(bs, 0, java.math.RoundingMode.FLOOR)
        return n.multiply(bs).toDouble()
    }

    /** Python `round(x / step) * step`, BigDecimal-exact: snapped values
     *  are clean decimals (roundToStep(1.7, 0.1) -> 1.7, never
     *  1.7000000000000002), so fmtNum sends lot-valid qty strings. */
    private fun roundToStep(x: Double, step: Double): Double {
        val bd = java.math.BigDecimal.valueOf(x)
        val bs = java.math.BigDecimal.valueOf(step)
        val n = bd.divide(bs, 0, java.math.RoundingMode.HALF_UP)
        return n.multiply(bs).toDouble()
    }

    /** Price snapped to the tick size (every limit order + trading-stop in
     *  the Python snaps to tick before sending). */
    private fun snapToTick(px: Double, tick: Double): Double = roundToStep(px, tick)

    /** Python `int(q) if q == int(q) else q` -> shortest plain decimal string
     *  ("3140", "0.002", "42100" — never scientific notation, never ".0"). */
    private fun fmtNum(d: Double): String {
        return java.math.BigDecimal(d.toString()).stripTrailingZeros().toPlainString()
    }

    private fun jsonList(arr: JSONArray?): List<Double> {
        if (arr == null) return emptyList()
        val out = mutableListOf<Double>()
        for (i in 0 until arr.length()) out.add(arr.optDouble(i, 0.0))
        return out
    }

    private fun arrOf(list: List<String>): JSONArray {
        val a = JSONArray()
        list.forEach { a.put(it) }
        return a
    }

    // -------------------------------------------------------------- exchange

    private fun walletBalance(): Double {
        val w = client.getWalletBalance()
        return w.optString("totalWalletBalance", "").toDoubleOrNull() ?: 0.0
    }

    private fun tickerPrice(sym: String): Double = client.getPrice(sym)

    private fun instruments(sym: String): JSONObject = client.getInstruments(sym)

    private fun tickOf(sym: String): Double =
        instruments(sym).getJSONObject("priceFilter").optString("tickSize").toDouble()

    private fun qtyStepOf(sym: String): Double =
        instruments(sym).getJSONObject("lotSizeFilter").optString("qtyStep").toDouble()

    /** Signed position size (Python position_of: size * (+1 Buy / -1 Sell)). */
    private fun positionOf(sym: String): Double {
        val ps = client.getPositions(sym)
        val p = ps.firstOrNull() ?: return 0.0
        val size = p.optString("size", "0").toDouble()
        return size * (if (p.optString("side") == "Buy") 1.0 else -1.0)
    }

    /** True average entry after any fill (source of truth for BE / resync). */
    private fun positionAvgPrice(sym: String): Double? {
        val ps = client.getPositions(sym)
        val p = ps.firstOrNull() ?: return null
        if (p.optString("size", "0").toDouble() <= 0.0) return null
        val ap = p.optString("avgPrice", "")
        return ap.toDoubleOrNull()
    }

    private fun openOrderIds(sym: String): Set<String> =
        client.getOrders(sym).map { it.optString("orderId", "") }.toSet()

    private fun cancelAllOrders(sym: String) {
        for (o in client.getOrders(sym)) {
            val id = o.optString("orderId", "")
            if (id.isEmpty()) continue
            try { client.cancelOrder(sym, id) } catch (_: Exception) { /* best-effort */ }
        }
    }

    /** Read dca_order_id tolerantly: the field is stored as JSONObject.NULL
     *  when unset, and some Android org.json builds read that back through
     *  optString() as the literal string "null" -- which used to make the
     *  manage loop re-place a DCA order EVERY tick (2026-12-24 duplicate
     *  orders). Treat null / "" / "null" all as "no order armed". */
    private fun dcaIdOf(p: JSONObject): String {
        if (p.isNull("dca_order_id")) return ""
        val s = p.optString("dca_order_id", "")
        return if (s.isEmpty() || s == "null") "" else s
    }

    /** Result of an order attempt — the Python reads retCode from the response
     *  dict; the Kotlin client throws on retCode != 0, so wrap it. */
    private data class OrderResult(val ok: Boolean, val orderId: String?, val retCode: Int, val msg: String)

    private fun placeOrderSafe(
        sym: String, side: String, orderType: String, qty: String,
        price: String?, reduceOnly: Boolean, timeInForce: String? = null
    ): OrderResult {
        try {
            val r = client.placeOrder(sym, side, orderType, qty, price, reduceOnly, timeInForce)
            // request() already returns the UNWRAPPED `result` object, so the
            // orderId sits directly on `r`. The old double-unwrap
            // (r.optJSONObject("result")) always read null, so every order
            // Bybit ACCEPTED came back as "failed with no id" -- root cause of
            // the DCA re-arm loop, the empty tp_ids and the phantom
            // dca_limit_failed on correctly placed orders (2026-12-24 ARKM).
            val id = r.optString("orderId", "")
            return OrderResult(true, if (id.isEmpty()) null else id, 0, "")
        } catch (e: Exception) {
            return OrderResult(false, null, -1, e.message ?: "unknown")
        }
    }

    /** Best-effort leverage set (auto_trader.py set_leverage_try): v12 calls
     *  the correct /v5/position/set-leverage endpoint (the old build hit the
     *  non-existent switch-leverage -> empty-body 404, misread as "account
     *  rejects leverage"); failure is logged, never gates sizing. */
    private fun setLeverageTry(sym: String): Boolean {
        try {
            client.setLeverage(sym, fmtNum(LEVERAGE))
            return true
        } catch (e: Exception) {
            log("leverage_set_error", "symbol" to sym, "err" to (e.message ?: "").take(120))
            return false
        }
    }

    /** set_protect: SL + position TP in one trading-stop call, both snapped
     *  to tick. Returns retCode (0 = set), or -1 on failure (the Kotlin
     *  client throws instead of returning a retCode — treated as failure and
     *  logged, mirroring the Python's sl_id = None outcome). */
    private fun setProtect(sym: String, slPx: Double, tpPx: Double): Int {
        val tick = tickOf(sym)
        return try {
            client.setTradingStop(sym, snapToTick(slPx, tick), snapToTick(tpPx, tick))
            0
        } catch (e: Exception) {
            log("protect_error", "symbol" to sym, "err" to (e.message ?: "").take(120))
            -1
        }
    }

    /** place_tps: partial TP rungs; last rung = farthest target (highest price
     *  for LONG, lowest for SHORT); qty rounded to lot step. */
    private fun placeTps(
        sym: String, pos: Double, targets: List<Double>,
        tick: Double, qtyStep: Double
    ): List<String> {
        val side = if (pos > 0) "Sell" else "Buy"
        val ts = if (pos < 0) targets.sortedByDescending { it } else targets.sortedBy { it }
        val qty = kotlin.math.abs(pos)
        val n = ts.size
        if (n == 0) return emptyList()
        val base = floorToStep(qty / n, qtyStep)
        val parts = MutableList(n) { i -> if (i < n - 1) base else qty - base * (n - 1) }
        // snap each rung to the lot step (float dust caused ErrCode 10001)
        val snapped = parts.map { roundToStep(it, qtyStep) }
        val ids = mutableListOf<String>()
        for (i in 0 until n) {
            val q = snapped[i]
            if (q <= 0.0) continue
            val r = placeOrderSafe(sym, side, "Limit", fmtNum(q),
                fmtNum(snapToTick(ts[i], tick)), true)
            if (r.ok && r.orderId != null) ids.add(r.orderId)
        }
        return ids
    }

    /** place_dca_add: GTC Limit add at the Усреднение level, same side as the
     *  position, 100% of initial size, NOT reduce-only. Returns orderId or
     *  null (sub-lot-step add is rejected with retCode 110007, as in the
     *  Python). */
    private fun placeDcaAdd(
        side: String, sym: String, dcaPx: Double, initQty: Double
    ): String? {
        val qtyStep = qtyStepOf(sym)
        val tick = tickOf(sym)
        val addQty = floorToStep(initQty, qtyStep)
        if (addQty < qtyStep) {
            log("dca_limit_failed", "symbol" to sym, "retCode" to 110007,
                "msg" to "add qty below lot step")
            return null
        }
        val r = placeOrderSafe(sym, side, "Limit", fmtNum(addQty),
            fmtNum(snapToTick(dcaPx, tick)), false, "GTC")
        return if (r.ok) r.orderId else null
    }

    /** sync_orders: cancel everything, re-set trading-stop (SL + TP backstop
     *  at the farthest target), rebuild the TP ladder at the current size.
     *  slPx mirrors the Python `sl_px or sig["stop"][0]` resolution. */
    private fun syncOrders(
        sym: String, pos: Double, side: String, targets: List<Double>, sigStop: Double, slPx: Double?
    ): Pair<List<String>, Int> {
        cancelAllOrders(sym)
        val tick = tickOf(sym)
        val qtyStep = qtyStepOf(sym)
        val far = if (side == "LONG") targets.maxOrNull() ?: 0.0 else targets.minOrNull() ?: 0.0
        val sl = slPx ?: sigStop
        val rc = setProtect(sym, sl, far)
        val tpIds = placeTps(sym, pos, targets, tick, qtyStep)
        return Pair(tpIds, rc)
    }

    /** sig["stop"][0] from a state position object. */
    private fun sigStop(p: JSONObject): Double =
        jsonList(p.getJSONObject("sig").optJSONArray("stop")).firstOrNull() ?: 0.0

    private fun darrOf(list: List<Double>): JSONArray {
        val a = JSONArray()
        list.forEach { a.put(it) }
        return a
    }

    // ------------------------------------------------------ LAN order module

    /** Error envelope for the LAN order actions (LanAgent place_order /
     *  cancel_order / orders). */
    private fun lanError(msg: String): JSONObject =
        JSONObject().put("ok", false).put("error", msg)

    /** Place an order on request (LAN `place_order`). Qty snaps to the symbol's
     *  lot step (nearest), a Limit price to the tick; Limit orders default to
     *  GTC so they can rest. Optional `cancel_after_hours` registers an
     *  auto-cancel watch (user rule 2026-12-24: "check in 12 hours if the
     *  limit order executed; if not, cancel it") -- the manage loop cancels
     *  the order if it is still open after that long. */
    fun placeOrderRequest(req: JSONObject): JSONObject {
        val sym = req.optString("symbol", "")
        val side = req.optString("side", "")
        val orderType = req.optString("order_type", req.optString("orderType", "Market"))
        val qtyStr = req.optString("qty", "")
        val priceStr = req.optString("price", "")
        val reduceOnly = req.optBoolean("reduce_only", req.optBoolean("reduceOnly", false))
        val cancelHours = req.optDouble("cancel_after_hours", 0.0)
        val tif = req.optString("time_in_force", "")
        if (sym.isEmpty() || (side != "Buy" && side != "Sell")) {
            return lanError("symbol and side (Buy/Sell) are required")
        }
        val qtyStep = qtyStepOf(sym)
        val qty = qtyStr.toDoubleOrNull() ?: return lanError("qty must be a number")
        val snappedQty = roundToStep(qty, qtyStep)
        if (snappedQty < qtyStep) return lanError("qty rounds below the lot step ($qtyStep)")
        var price: String? = null
        if (orderType == "Limit") {
            val tick = tickOf(sym)
            val px = priceStr.toDoubleOrNull() ?: return lanError("Limit orders need a price")
            price = fmtNum(snapToTick(px, tick))
        }
        val effectiveTif = if (orderType == "Limit" && tif.isEmpty()) "GTC"
                           else if (tif.isEmpty()) null else tif
        val r = placeOrderSafe(sym, side, orderType, fmtNum(snappedQty), price, reduceOnly, effectiveTif)
        if (!r.ok) return lanError("order failed: ${r.msg.take(160)}")
        val out = JSONObject()
            .put("ok", true)
            .put("order_id", r.orderId ?: "")
            .put("symbol", sym)
            .put("side", side)
            .put("order_type", orderType)
            .put("qty", fmtNum(snappedQty))
            .put("price", price ?: "")
            .put("reduce_only", reduceOnly)
        if (cancelHours > 0.0 && r.orderId != null) {
            val cancelAt = System.currentTimeMillis() + (cancelHours * 3_600_000.0).toLong()
            val arr = st.optJSONArray("watch_orders") ?: JSONArray()
            val rec = JSONObject()
                .put("order_id", r.orderId)
                .put("symbol", sym)
                .put("cancel_at_ms", cancelAt)
            arr.put(rec)
            st.put("watch_orders", arr)
            saveState()
            out.put("auto_cancel_at_ms", cancelAt)
            log("order_watch_added", "symbol" to sym, "orderId" to r.orderId,
                "cancel_after_hours" to cancelHours)
        }
        log("order_placed_lan", "symbol" to sym, "side" to side, "type" to orderType,
            "qty" to fmtNum(snappedQty), "price" to (price ?: ""), "orderId" to r.orderId)
        return out
    }

    /** Cancel an order on request (LAN `cancel_order`); also drops any
     *  auto-cancel watch for it. */
    fun cancelOrderRequest(req: JSONObject): JSONObject {
        val sym = req.optString("symbol", "")
        val orderId = req.optString("order_id", req.optString("orderId", ""))
        if (sym.isEmpty() || orderId.isEmpty()) {
            return lanError("symbol and order_id are required")
        }
        try {
            client.cancelOrder(sym, orderId)
            dropWatch(orderId)
            log("order_cancelled_lan", "symbol" to sym, "orderId" to orderId)
            return JSONObject().put("ok", true).put("order_id", orderId).put("symbol", sym)
        } catch (e: Exception) {
            return lanError("cancel failed: ${(e.message ?: "unknown").take(160)}")
        }
    }

    /** Remove a watch entry by orderId (persisted). */
    private fun dropWatch(orderId: String) {
        val arr = st.optJSONArray("watch_orders") ?: return
        val keep = JSONArray()
        for (i in 0 until arr.length()) {
            val w = arr.optJSONObject(i) ?: continue
            if (w.optString("order_id", "") != orderId) keep.put(w)
        }
        st.put("watch_orders", keep)
        saveState()
    }

    /** List open orders (LAN `orders`). With "symbol": that symbol only;
     *  without: every tracked-position symbol plus every watched order. */
    fun openOrdersRequest(req: JSONObject): JSONObject {
        val sym = req.optString("symbol", "")
        val syms = mutableListOf<String>()
        if (sym.isNotEmpty()) {
            syms.add(sym)
        } else {
            val pos = st.getJSONObject("positions")
            val it = pos.keys()
            while (it.hasNext()) syms.add(it.next())
            val arr = st.optJSONArray("watch_orders")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val w = arr.optJSONObject(i) ?: continue
                    val s = w.optString("symbol", "")
                    if (s.isNotEmpty() && !syms.contains(s)) syms.add(s)
                }
            }
        }
        val out = JSONObject().put("ok", true)
        val list = JSONArray()
        val errors = JSONArray()
        for (s in syms) {
            try {
                for (o in client.getOrders(s)) {
                    val rec = JSONObject()
                        .put("symbol", s)
                        .put("order_id", o.optString("orderId", ""))
                        .put("side", o.optString("side", ""))
                        .put("order_type", o.optString("orderType", ""))
                        .put("price", o.optString("price", ""))
                        .put("qty", o.optString("qty", ""))
                        .put("status", o.optString("orderStatus", ""))
                    list.put(rec)
                }
            } catch (e: Exception) {
                errors.put("$s: ${(e.message ?: "unknown").take(120)}")
            }
        }
        out.put("orders", list)
        out.put("errors", errors)
        out.put("ts", System.currentTimeMillis())
        return out
    }

    /** LAN `set_stop` (v13): move a position's trading-stop SL and/or TP.
     *  Req: {"symbol": "...", "sl": <price>, "tp": <price>} -- at least one
     *  of sl/tp; both snap to tick. v29 adds partial-mode fields (user rule
     *  2026-12-31: "part of position" TP sub-orders): "tpsl_mode": "Partial",
     *  "tp_size"/"sl_size" (Bybit requires them equal when both sides are
     *  sent), "tp_order_type"/"sl_order_type" (Market|Limit),
     *  "tp_limit_price"/"sl_limit_price". A successful Partial TP is recorded
     *  in the tracked position's `partial_tps` (price/size/order_id) so the
     *  manage loop can fire the fee-adjusted break-even when the FIRST
     *  partial TP fills. When the tracked record exists, its sig.stop is
     *  updated too, so a later ladder resync does not revert the manual stop
     *  back to the original signal value. */
    /** Fee-adjusted break-even stop price (standing rule 2026-12-23):
     *  LONG avg*(1+FEE_BUFFER), SHORT avg*(1-FEE_BUFFER), so a stop-out
     *  nets >= 0 after commissions. Resync/adopt/DCA paths must use this
     *  (not raw avg_px) whenever be_done is set. */
    private fun feeAdjustedBe(avg: Double, side: String): Double =
        if (side == "LONG") avg * (1.0 + FEE_BUFFER) else avg * (1.0 - FEE_BUFFER)

    fun setStopRequest(req: JSONObject): JSONObject {
        val sym = req.optString("symbol", "")
        if (sym.isEmpty()) return lanError("symbol required")
        val sl = req.optDouble("sl", 0.0).takeIf { it > 0.0 }
        val tp = req.optDouble("tp", 0.0).takeIf { it > 0.0 }
        val mode = req.optString("tpsl_mode", req.optString("tpslMode", "Full"))
        val tpSize = req.optString("tp_size", req.optString("tpSize", ""))
            .takeIf { it.isNotEmpty() && it != "null" }
        val slSize = req.optString("sl_size", req.optString("slSize", ""))
            .takeIf { it.isNotEmpty() && it != "null" }
        val tpOrderType = req.optString("tp_order_type", req.optString("tpOrderType", ""))
            .takeIf { it.isNotEmpty() && it != "null" }
        val slOrderType = req.optString("sl_order_type", req.optString("slOrderType", ""))
            .takeIf { it.isNotEmpty() && it != "null" }
        val tpLimitPrice = req.optString("tp_limit_price", req.optString("tpLimitPrice", ""))
            .takeIf { it.isNotEmpty() && it != "null" }
        val slLimitPrice = req.optString("sl_limit_price", req.optString("slLimitPrice", ""))
            .takeIf { it.isNotEmpty() && it != "null" }
        if (sl == null && tp == null) return lanError("at least one of sl/tp required")
        val tick = tickOf(sym)
        // Partial TP: snapshot the open order ids BEFORE the call so the order
        // Bybit creates for the sub-order can be identified afterwards by
        // diff -- trading-stop returns no id and a Market partial order shows
        // price 0 in the realtime list, so price matching cannot work.
        val beforeIds: Set<String>? =
            if (tp != null && mode.equals("Partial", ignoreCase = true))
                try { client.getOrders(sym).map { it.optString("orderId", "") }.toSet() }
                catch (_: Exception) { null }
            else null
        val resp = try {
            client.setTradingStop(sym,
                sl?.let { snapToTick(it, tick) },
                tp?.let { snapToTick(it, tick) },
                mode, tpSize, slSize, tpOrderType, slOrderType, tpLimitPrice, slLimitPrice)
        } catch (e: Exception) {
            return lanError("setTradingStop failed: ${(e.message ?: "unknown").take(120)}")
        }
        // request() unwraps `result` (retCode is not in it) and THROWS on
        // retCode != 0, so reaching here means success -- report 0.
        val retCode = 0
        val p = st.getJSONObject("positions").optJSONObject(sym)
        if (p != null) {
            p.put("sl_id", "trading-stop")
            val sig = p.optJSONObject("sig")
            if (sig != null && sl != null) {
                val stopArr = JSONArray()
                stopArr.put(snapToTick(sl, tick))
                sig.put("stop", stopArr)
            }
            // Partial TP sub-order (user rule 2026-12-31): record it so the
            // manage loop fires the fee-adjusted break-even on the first
            // partial fill. trading-stop returns NO order id, so match the
            // order Bybit created in the open-order list by price + exit side
            // (cancel the old limit rung at that price first, or the match
            // grabs the wrong order).
            if (tp != null && mode.equals("Partial", ignoreCase = true)) {
                val exitSide = if (p.optString("side") == "SHORT") "Buy" else "Sell"
                var orderId = ""
                if (beforeIds != null) {
                    // diff: the one new order on the exit side that was not
                    // open before (poll briefly -- Bybit creates it async)
                    var tries = 0
                    while (orderId.isEmpty() && tries < 10) {
                        Thread.sleep(300)
                        tries++
                        try {
                            val fresh = client.getOrders(sym).filter {
                                val id = it.optString("orderId", "")
                                id.isNotEmpty() && id != "null" &&
                                    !beforeIds.contains(id) && it.optString("side", "") == exitSide
                            }
                            when {
                                fresh.size == 1 -> orderId = fresh[0].optString("orderId", "")
                                fresh.isEmpty() -> continue
                                else -> break // ambiguous -> price fallback
                            }
                        } catch (_: Exception) { break }
                    }
                }
                if (orderId.isEmpty()) {
                    // price-match fallback (Limit-type partials carry a price)
                    try {
                        for (o in client.getOrders(sym)) {
                            val op = o.optString("price", "").toDoubleOrNull() ?: continue
                            if (kotlin.math.abs(op - snapToTick(tp, tick)) < tick / 2.0 &&
                                o.optString("side", "") == exitSide) {
                                orderId = o.optString("orderId", "")
                                break
                            }
                        }
                    } catch (_: Exception) { /* no id -- price-cross detection only */ }
                }
                val arr = p.optJSONArray("partial_tps") ?: JSONArray()
                val e = JSONObject()
                e.put("price", snapToTick(tp, tick))
                e.put("size", tpSize ?: "")
                e.put("order_id", if (orderId.isEmpty()) JSONObject.NULL else orderId)
                arr.put(e)
                p.put("partial_tps", arr)
            }
            saveState()
            log("stop_set_lan", "symbol" to sym, "sl" to (sl ?: 0.0), "tp" to (tp ?: 0.0),
                "mode" to mode, "retCode" to retCode)
        }
        return JSONObject().put("ok", true).put("action", "set_stop")
            .put("symbol", sym).put("retCode", retCode)
            .put("sl", sl ?: 0.0).put("tp", tp ?: 0.0).put("mode", mode)
    }

    /** LAN `adopt_positions` (v13): rebuild tracked-position state after a
     *  fresh install wiped trader_state.json while positions kept running
     *  exchange-side (the 2026-12-24 incident). Req:
     *  {"positions": [{ "symbol", "side" (LONG|SHORT), "qty" (signed),
     *       "init_qty", "avg_px", "be_done", "dca_done", "dca_px",
     *       "dca_order_id", "targets": [...], "stop": <px>,
     *       "msg_id"?, "resync"? }]}
     *  Each record is validated and upserted under the exchange symbol;
     *  "resync": true also rebuilds the exchange ladder + trading-stop at
     *  the adopted size (used for the stale ICP ladder). */
    fun adoptPositionsRequest(req: JSONObject): JSONObject {
        val arr = req.optJSONArray("positions") ?: return lanError("positions array required")
        val positions = st.getJSONObject("positions")
        val results = JSONArray()
        var okCount = 0
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val sym = j.optString("symbol", "")
            val side = j.optString("side", "").uppercase()
            val qty = j.optDouble("qty", 0.0)
            val avg = j.optDouble("avg_px", 0.0)
            if (sym.isEmpty() || (side != "LONG" && side != "SHORT") || qty == 0.0 || avg <= 0.0) {
                results.put(JSONObject().put("symbol", sym).put("ok", false)
                    .put("error", "missing or invalid required fields"))
                continue
            }
            val pair = if (sym.endsWith("USDT")) sym.removeSuffix("USDT") + "/USDT" else sym
            val initQty = j.optDouble("init_qty", 0.0).takeIf { it > 0.0 } ?: kotlin.math.abs(qty)
            val dcaPx = j.optDouble("dca_px", 0.0)
            val dcaId = j.optString("dca_order_id", "")
            val stopPx = j.optDouble("stop", 0.0)
            // Targets: read the array defensively (numbers only, > 0).
            val targets = mutableListOf<Double>()
            val tj = j.optJSONArray("targets")
            if (tj != null) {
                for (k in 0 until tj.length()) {
                    val v = tj.optDouble(k, 0.0)
                    if (v > 0.0) targets.add(v)
                }
            }
            val p = JSONObject()
            p.put("pair", pair)
            p.put("side", side)
            p.put("qty", qty)
            p.put("init_qty", initQty)
            p.put("avg_px", avg)
            p.put("be_done", j.optBoolean("be_done"))
            p.put("dca_done", j.optBoolean("dca_done"))
            p.put("dca_px", if (dcaPx > 0.0) dcaPx else JSONObject.NULL)
            p.put("dca_order_id", if (dcaId.isNotEmpty() && dcaId != "null") dcaId else JSONObject.NULL)
            p.put("sl_id", "trading-stop")
            p.put("tp_ids", arrOf(emptyList()))
            val sig = JSONObject()
            sig.put("pair", pair)
            sig.put("side", side)
            sig.put("entry", fmtNum(avg))
            val dcaArr = JSONArray()
            if (dcaPx > 0.0) dcaArr.put(dcaPx)
            sig.put("dca", dcaArr)
            val tArr = JSONArray()
            targets.forEach { tArr.put(it) }
            sig.put("targets", tArr)
            val sArr = JSONArray()
            if (stopPx > 0.0) sArr.put(stopPx)
            sig.put("stop", sArr)
            val msgId = j.optLong("msg_id", 0L)
            if (msgId > 0L) sig.put("msg_id", msgId)
            p.put("sig", sig)
            positions.put(sym, p)
            var rc = -1
            if (j.optBoolean("resync") && targets.isNotEmpty()) {
                val slPx = if (p.optBoolean("be_done") && avg > 0.0) feeAdjustedBe(avg, side) else null
                val (tpIds, r) = syncOrders(sym, qty, side, targets, stopPx, slPx)
                p.put("tp_ids", arrOf(tpIds))
                p.put("sl_id", if (r == 0) "trading-stop" else JSONObject.NULL)
                rc = r
            }
            saveState()
            log("state_adopted", "symbol" to sym, "qty" to qty, "avg_px" to avg,
                "init_qty" to initQty, "be_done" to p.optBoolean("be_done"),
                "dca_done" to p.optBoolean("dca_done"), "resync" to j.optBoolean("resync"),
                "retCode" to rc)
            okCount++
            results.put(JSONObject().put("symbol", sym).put("ok", true)
                .put("qty", qty).put("resynced", j.optBoolean("resync")))
        }
        return JSONObject().put("ok", okCount > 0).put("adopted", okCount)
            .put("total", arr.length()).put("results", results)
    }

    /** Auto-cancel watch (user rule 2026-12-24): called from the manage loop;
     *  an order still open after its cancel_at_ms is cancelled, and orders
     *  that are gone (filled / cancelled elsewhere) are dropped from the
     *  watch. State persists across restarts (trader_state.json). */
    private fun checkWatchOrders() {
        val arr = st.optJSONArray("watch_orders") ?: return
        if (arr.length() == 0) return
        val now = System.currentTimeMillis()
        val keep = JSONArray()
        var dropped = 0
        for (i in 0 until arr.length()) {
            val w = arr.optJSONObject(i) ?: continue
            val orderId = w.optString("order_id", "")
            val sym = w.optString("symbol", "")
            val cancelAt = w.optLong("cancel_at_ms", 0L)
            if (orderId.isEmpty() || sym.isEmpty()) { dropped++; continue }
            val stillOpen = try { openOrderIds(sym).contains(orderId) } catch (_: Exception) { true }
            if (!stillOpen) { dropped++; continue } // filled or cancelled: watch done
            if (now >= cancelAt) {
                try {
                    client.cancelOrder(sym, orderId)
                    log("order_auto_cancelled", "symbol" to sym, "orderId" to orderId)
                    dropped++
                } catch (e: Exception) {
                    log("order_auto_cancel_error", "symbol" to sym, "orderId" to orderId,
                        "err" to (e.message ?: "").take(120))
                    keep.put(w) // API hiccup: retry next loop
                }
            } else {
                keep.put(w)
            }
        }
        if (dropped > 0) {
            st.put("watch_orders", keep)
            saveState()
        }
    }

    // ------------------------------------------------------- signal ingest

    /** Enqueue a raw payload (structured signal object or update-post text).
     *  Non-blocking; the engine thread processes it on its next tick. */
    fun ingestSignal(json: JSONObject) {
        synchronized(pending) { pending.addLast(json) }
    }

    /** Diagnostic snapshot for the LAN agent `engine_diag` action: audit-log
     *  tail, signal-queue depth, tracked-position count and state-file presence
     *  -- everything that used to be visible only inside the app's private dir.
     *  Read-only; safe to call while the engine loop is running. */
    fun diagJson(): JSONObject {
        val o = JSONObject()
        val tail = try {
            if (tradesLog.exists()) tradesLog.readLines().takeLast(20) else emptyList()
        } catch (e: Exception) { emptyList() }
        val arr = JSONArray()
        tail.forEach { arr.put(it) }
        o.put("recent_audit_log", arr)
        o.put("pending_queue", synchronized(pending) { pending.size })
        val posObj = st.getJSONObject("positions")
        o.put("tracked_positions", posObj.length())
        var marked = 0
        val posIt = posObj.keys()
        while (posIt.hasNext()) {
            val pj = posObj.optJSONObject(posIt.next()) ?: continue
            if (pj.optBoolean("needs_user_opinion")) marked++
        }
        o.put("needs_user_opinion_positions", marked)
        o.put("state_file_exists", stateFile.exists())
        o.put("ts", System.currentTimeMillis())
        return o
    }

    private fun drainSignals() {
        val items = synchronized(pending) { val c = pending.toList(); pending.clear(); c }
        for (j in items) {
            // one bad record must never kill the trader (crash-loop fix)
            try {
                val sigJson = j.optJSONObject("signal")
                if (sigJson != null) {
                    val sig = signalFromJson(sigJson)
                    if (sig != null && isStale(sigJson.optString("date", ""))) {
                        log("stale_signal_skipped", "pair" to sig.pair, "date" to sigJson.optString("date", ""))
                        continue
                    }
                    if (sig != null) {
                        val sym = sig.symbol()
                        if (st.getJSONObject("positions").has(sym)) {
                            log("signal_skipped_duplicate", "pair" to sig.pair)
                        } else {
                            openPosition(sig)
                        }
                    }
                } else {
                    val text = j.optString("text", "")
                    if (text.isNotEmpty()) {
                        val sig = parseSignalText(text)
                        if (sig != null && isStale(j.optString("date", ""))) {
                            log("stale_signal_skipped", "pair" to sig.pair, "date" to j.optString("date", ""))
                            continue
                        }
                        if (sig != null) {
                            val sym = sig.symbol()
                            if (st.getJSONObject("positions").has(sym)) {
                                log("signal_skipped_duplicate", "pair" to sig.pair)
                            } else {
                                openPosition(sig)
                            }
                        } else {
                            // not a signal — classify as channel update post
                            handleUpdateText(text, j.optLong("msg_id", 0L), j.optString("date", ""))
                        }
                    }
                }
            } catch (e: Exception) {
                log("record_error", "msg_id" to j.optLong("msg_id", 0L),
                    "err" to (e.message ?: "").take(200))
            }
        }
    }

    /** Structured signal from the PC watcher: {"pair","side","entry","dca",
     *  "targets","stop","msg_id","date"} — dca/targets/stop may be arrays or
     *  scalars. */
    private fun signalFromJson(j: JSONObject): Signal? {
        val pair = j.optString("pair", "")
        val side = j.optString("side", "").uppercase()
        if (pair.isEmpty() || (side != "LONG" && side != "SHORT")) return null
        val dca = when {
            j.has("dca") && j.optJSONArray("dca") != null -> jsonList(j.optJSONArray("dca"))
            j.has("dca") -> listOf(j.optDouble("dca", 0.0))
            else -> emptyList()
        }
        val targets = when {
            j.has("targets") && j.optJSONArray("targets") != null -> jsonList(j.optJSONArray("targets"))
            j.has("targets") -> listOf(j.optDouble("targets", 0.0))
            else -> emptyList()
        }
        val stop = when {
            j.has("stop") && j.optJSONArray("stop") != null -> jsonList(j.optJSONArray("stop")).firstOrNull() ?: 0.0
            j.has("stop") -> j.optDouble("stop", 0.0)
            else -> 0.0
        }
        // same guard as scan_signals.parse_signal: at least one numeric field
        if (dca.isEmpty() && targets.isEmpty() && stop <= 0.0) return null
        return Signal(pair, side, j.optString("entry", ""), dca, targets, stop,
            j.optLong("msg_id", 0L), j.optString("date", ""))
    }

    /** Raw-text parser mirroring scan_signals.parse_signal: header like
     *  "**BTC/USDT LONG**", fields "Вход:", "Усреднение:", "Цели:", "Стоп:". */
    fun parseSignalText(text: String): Signal? {
        val t = text.replace("*", "")
        val m = headerRe.find(t) ?: return null
        val pair = "${m.groupValues[1]}/${m.groupValues[2]}"
        val side = m.groupValues[3].uppercase()
        val entry = entryRe.find(t)?.groupValues?.get(1)?.trim() ?: ""
        val dca = parseNums(dcaRe.find(t)?.groupValues?.get(1))
        val targets = parseNums(targetsRe.find(t)?.groupValues?.get(1))
        val stop = parseNums(stopFieldRe.find(t)?.groupValues?.get(1)).firstOrNull() ?: 0.0
        // only count as signal if at least one numeric field parsed
        if (dca.isEmpty() && targets.isEmpty() && stop <= 0.0) return null
        return Signal(pair, side, entry, dca, targets, stop, 0L, "")
    }

    private fun parseNums(s: String?): List<Double> {
        if (s == null) return emptyList()
        return s.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .mapNotNull { it.replace(",", ".").toDoubleOrNull() }
    }

    // -------------------------------------------------------- new positions

    private fun openPosition(sig: Signal) {
        val sym = sig.symbol()
        val qtyStep = qtyStepOf(sym)
        val price = tickerPrice(sym)
        val bal = walletBalance()
        // Sizing (user rule 2026-12-24): budget = max(10% of balance, 5 USDT) BEFORE
        // leverage; notional = budget x LEVERAGE (5x). Leverage is applied
        // unconditionally; setLeverageTry is best-effort and never gates sizing
        // (the old "account rejects API leverage" reading was a wrong-endpoint
        // 404 -- fixed in v12 -- but sizing must not depend on it either way).
        setLeverageTry(sym) // best-effort; result does not affect sizing
        val notional = maxOf(bal * SIZE_FRACTION, 5.0) * LEVERAGE
        val coin = notional / price
        val contracts = ceil(coin / qtyStep) * qtyStep // qty in token units, multiple of lot step
        if (contracts < qtyStep) {
            log("signal_skipped_too_small", "pair" to sig.pair, "notional" to notional)
            return
        }
        val side = if (sig.side == "LONG") "Buy" else "Sell"
        // Limit-entry signals (user rule 2027-01-01): "Вход: лимитки P1 P2"
        // -> GTC Limit orders at the signal levels, NO DCA armed (limit
        // signals never carry Усреднение). Market signals keep the classic
        // market + DCA-limit path below. If every limit placement fails the
        // signal falls through to the market path (same fallback philosophy
        // as the DCA-limit path).
        val levels = parseEntryLevels(sig.entry)
        if (levels.isNotEmpty() && openLimitEntry(sig, side, contracts, levels)) return
        val r = placeOrderSafe(sym, side, "Market", fmtNum(contracts), null, false)
        log("entry_placed", "symbol" to sym, "side" to side, "qty" to contracts,
            "orderId" to r.orderId, "retCode" to r.retCode)
        if (!r.ok) return
        Thread.sleep(1_000)
        val pos = positionOf(sym)
        val (tpIds, rc) = syncOrders(sym, pos, sig.side, sig.targets, sig.stop, null)
        val dcaPx = sig.dca.firstOrNull()
        // DCA must fire on a real cross: if price is already past dca at entry, skip.
        val dcaDone = dcaPx != null &&
            ((sig.side == "LONG" && price <= dcaPx) || (sig.side == "SHORT" && price >= dcaPx))
        // pre-placed exchange Limit DCA (closes the sub-15s spike window); on
        // placement failure fall back to market-watch (dca_order_id stays null).
        var dcaOrderId: String? = null
        if (dcaPx != null && !dcaDone) {
            val placed = placeDcaAdd(side, sym, dcaPx, kotlin.math.abs(pos))
            if (placed != null) {
                dcaOrderId = placed
                log("dca_limit_placed", "symbol" to sym, "orderId" to placed,
                    "price" to dcaPx, "qty" to kotlin.math.abs(pos))
            } else {
                log("dca_limit_failed", "symbol" to sym)
            }
        }
        val p = JSONObject()
        p.put("pair", sig.pair)
        p.put("side", sig.side)
        p.put("qty", pos)
        p.put("init_qty", kotlin.math.abs(pos))
        p.put("avg_px", price)
        p.put("be_done", false)
        p.put("dca_done", dcaDone)
        if (dcaPx != null) p.put("dca_px", dcaPx) else p.put("dca_px", JSONObject.NULL)
        if (dcaOrderId != null) p.put("dca_order_id", dcaOrderId) else p.put("dca_order_id", JSONObject.NULL)
        if (rc == 0) p.put("sl_id", "trading-stop") else p.put("sl_id", JSONObject.NULL)
        p.put("tp_ids", arrOf(tpIds))
        p.put("sig", sig.sigJson())
        st.getJSONObject("positions").put(sym, p)
        saveState()
        log("position_open", "symbol" to sym, "qty" to pos,
            "sl" to (if (rc == 0) "trading-stop" else null),
            "tps" to tpIds, "dca_order_id" to dcaOrderId)
    }

    // ------------------------------------------------- limit-entry signals

    /** Entry levels from the raw Вход text: "лимитки 0.000914 0.000891" ->
     *  [0.000914, 0.000891]. "по рынку" / "market" / empty / no numbers ->
     *  empty list = market entry (the classic market + DCA path). */
    private fun parseEntryLevels(entry: String): List<Double> {
        val low = entry.lowercase()
        if (low.contains("рынку") || low.contains("market")) return emptyList()
        val nums = parseNums(entry)
        return if (nums.isEmpty()) emptyList() else nums
    }

    /** Limit-entry signal placement (user rule 2027-01-01): one GTC Limit
     *  order per entry level (qty split across levels, lot-step floored, the
     *  last level takes the remainder), NOT reduce-only, prices tick-snapped.
     *  NO DCA is armed for these signals (rule: skip DCA arming on
     *  limit-entry signals -- limit signals never carry Усреднение). Every
     *  placed order gets the 12-hour auto-cancel watch (new-signal order
     *  rule). The tracked record stays pending (qty 0) until the manage loop
     *  sees the first fill. Returns true when at least one entry order is
     *  armed; false = caller falls back to the market path. */
    private fun openLimitEntry(
        sig: Signal, side: String, contracts: Double, levels: List<Double>
    ): Boolean {
        val sym = sig.symbol()
        val qtyStep = qtyStepOf(sym)
        val tick = tickOf(sym)
        val price = tickerPrice(sym)
        val ids = mutableListOf<String>()
        var left = contracts
        for (i in levels.indices) {
            val share = if (i == levels.lastIndex) left
                        else floorToStep(contracts / levels.size, qtyStep)
            if (share < qtyStep) {
                log("entry_level_skipped", "symbol" to sym, "level" to levels[i],
                    "reason" to "below lot step")
                continue
            }
            if (share * price < 5.0) { // Bybit min entry notional (entries are not reduce-only)
                log("entry_level_skipped", "symbol" to sym, "level" to levels[i],
                    "reason" to "min notional")
                continue
            }
            val r = placeOrderSafe(sym, side, "Limit", fmtNum(share),
                fmtNum(snapToTick(levels[i], tick)), false, "GTC")
            if (r.ok && r.orderId != null) {
                ids.add(r.orderId!!)
                left -= share
                log("entry_limit_placed", "symbol" to sym, "side" to side,
                    "orderId" to r.orderId, "qty" to share, "price" to levels[i])
            } else {
                log("entry_limit_failed", "symbol" to sym, "level" to levels[i],
                    "retCode" to r.retCode, "err" to r.msg.take(120))
            }
        }
        if (ids.isEmpty()) return false
        // 12-hour auto-cancel watch (user rule: limit orders from NEW signals)
        val cancelAt = System.currentTimeMillis() + 12 * 3_600_000L
        val arr = st.optJSONArray("watch_orders") ?: JSONArray()
        for (id in ids) {
            arr.put(JSONObject().put("order_id", id).put("symbol", sym).put("cancel_at_ms", cancelAt))
        }
        st.put("watch_orders", arr)
        val idsArr = JSONArray()
        ids.forEach { idsArr.put(it) }
        val p = JSONObject()
            .put("pair", sig.pair).put("side", sig.side)
            .put("qty", 0.0).put("init_qty", contracts)
            .put("avg_px", JSONObject.NULL)
            .put("pending_entry", true)
            .put("be_done", false).put("dca_done", false)
            .put("dca_px", JSONObject.NULL).put("dca_order_id", JSONObject.NULL)
            .put("sl_id", JSONObject.NULL)
            .put("tp_ids", JSONArray())
            .put("entry_order_ids", idsArr)
            .put("sig", sig.sigJson())
        st.getJSONObject("positions").put(sym, p)
        saveState()
        log("entry_limits_placed", "symbol" to sym, "qty_total" to contracts,
            "levels" to darrOf(levels), "orderIds" to ids)
        return true
    }

    /** Manage loop for a pending limit entry (user rule 2027-01-01): while
     *  the record has no exchange position yet, watch the entry limit orders.
     *  First fill -> adopt the position at the exchange size and build the
     *  TP ladder + trading-stop (the surviving entry level stays armed; a
     *  later fill is handled by the normal size-change resync). All entry
     *  orders gone with no position -> the entry expired (12-h auto-cancel
     *  or manual cancel): sweep and untrack. */
    private fun managePendingEntry(sym: String, p: JSONObject) {
        val pos = positionOf(sym)
        if (kotlin.math.abs(pos) > 0.0) {
            val exAvg = positionAvgPrice(sym) ?: tickerPrice(sym)
            val side = p.optString("side")
            val targets = posTargets(p)
            val tpIds = placeTps(sym, pos, targets, tickOf(sym), qtyStepOf(sym))
            val far = if (side == "LONG") targets.maxOrNull() ?: 0.0 else targets.minOrNull() ?: 0.0
            val rc = setProtect(sym, sigStop(p), far)
            p.put("qty", pos)
            if (exAvg != null && exAvg > 0.0) p.put("avg_px", exAvg)
            p.put("pending_entry", false)
            p.put("tp_ids", arrOf(tpIds))
            if (rc == 0) p.put("sl_id", "trading-stop") else p.put("sl_id", JSONObject.NULL)
            saveState()
            log("entry_filled", "symbol" to sym, "qty" to pos, "avg" to exAvg,
                "sl" to (if (rc == 0) "trading-stop" else null), "tps" to tpIds)
            return
        }
        val openIds = openOrderIds(sym)
        val arr = p.optJSONArray("entry_order_ids")
        var anyAlive = false
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val id = arr.optString(i, "")
                if (id.isNotEmpty() && id != "null" && openIds.contains(id)) { anyAlive = true; break }
            }
        }
        if (!anyAlive) {
            cancelAllOrders(sym) // sweep stragglers (phantoms etc.)
            st.getJSONObject("positions").remove(sym)
            saveState()
            log("entry_expired", "symbol" to sym)
        }
    }

    // ------------------------------------------------- update-post handling

    /** True when a post clearly relates to an open trade: it names an open
     *  symbol, or there is exactly one open position and the post is short. */
    private fun mentionsOpen(text: String): Boolean {
        val up = text.uppercase()
        val positions = st.getJSONObject("positions")
        val it = positions.keys()
        while (it.hasNext()) {
            val sym = it.next()
            val p = positions.optJSONObject(sym) ?: continue
            val base = p.optString("pair", "").split("/").firstOrNull() ?: ""
            if (base.isNotEmpty() && up.contains(base)) return true
        }
        return false
    }

    /** Posts and signals older than one hour (user rule 2026-12-27): after
     *  downtime or an outage the channel backlog must not fire stale trades.
     *  Unparseable dates fall through (act) rather than silently dropping. */
    private fun isStale(dateIso: String): Boolean {
        if (dateIso.isEmpty()) return false
        val ts = try {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(dateIso)?.time
        } catch (e: Exception) {
            null
        } ?: return false
        return System.currentTimeMillis() - ts > 3_600_000L
    }

    /** Partial-take-profit post (user rule 2026-12-27): fresh post naming the
     *  pair + a quarter of the position + profit -> market reduce-only close of
     *  the rung qty (lot-aligned), then fee-adjusted break-even SL (standing
     *  FEE_BUFFER rule) with be_done + resting DCA cancel. Losing position,
     *  off-ladder fraction (half/third) or any failure -> needs_user_opinion
     *  on the tracked record for the supervising session to ask the user. */
    private fun handlePartialTake(sig: JSONObject, msgId: Long) {
        val sym = sig.optString("pair").replace("/", "")
        val positions = st.getJSONObject("positions")
        val p = positions.optJSONObject(sym)
        if (p == null) {
            log("partial_take_no_position", "msg_id" to msgId, "pair" to sym)
            return
        }
        val frac = sig.optDouble("fraction", 0.25)
        if (frac != 0.25) {
            // off-ladder size (half / third posts): not the last TP rung -- ask
            p.put("needs_user_opinion", true)
            saveState()
            log("partial_take_marked_off_ladder", "msg_id" to msgId, "symbol" to sym, "fraction" to frac)
            return
        }
        // profit gate: exchange-side unrealised PnL (price move + fees included)
        val profitable = try {
            val list = client.getPositions(sym)
            (list.firstOrNull()?.optDouble("unrealisedPnl", 0.0) ?: 0.0) > 0.0
        } catch (e: Exception) {
            log("partial_take_profit_check_error", "symbol" to sym, "err" to (e.message ?: "").take(120))
            false
        }
        if (!profitable) {
            p.put("needs_user_opinion", true)
            saveState()
            log("partial_take_marked_losing", "msg_id" to msgId, "symbol" to sym)
            return
        }
        val qtyStep = qtyStepOf(sym)
        val qty = roundToStep(kotlin.math.abs(p.optDouble("qty", 0.0)) * 0.25, qtyStep)
        if (qty < qtyStep) {
            p.put("needs_user_opinion", true)
            saveState()
            log("partial_take_marked_no_qty", "msg_id" to msgId, "symbol" to sym)
            return
        }
        val side = p.optString("side")
        val closeSide = if (side == "LONG") "Sell" else "Buy"
        val r = placeOrderSafe(sym, closeSide, "Market", fmtNum(qty), null, true)
        if (!r.ok) {
            p.put("needs_user_opinion", true)
            saveState()
            log("partial_take_order_failed", "msg_id" to msgId, "symbol" to sym, "err" to r.msg.take(120))
            return
        }
        log("partial_take_closed", "msg_id" to msgId, "symbol" to sym,
            "side" to closeSide, "qty" to fmtNum(qty), "orderId" to (r.orderId ?: ""))
        // BE gate: fee-adjusted break-even only when the quarter trade went
        // through on a profitable position (user rule 2026-12-27).
        val targets = posTargets(p)
        val far = if (side == "LONG") targets.maxOrNull() ?: 0.0 else targets.minOrNull() ?: 0.0
        val avg = if (!p.isNull("avg_px")) p.optDouble("avg_px", 0.0) else tickerPrice(sym)
        val bePx = if (side == "LONG") avg * (1.0 + FEE_BUFFER) else avg * (1.0 - FEE_BUFFER)
        val rc = setProtect(sym, bePx, far)
        if (rc == 0) {
            p.put("be_done", true)
            val dcaOrderId = dcaIdOf(p)
            if (dcaOrderId.isNotEmpty()) {
                try {
                    client.cancelOrder(sym, dcaOrderId)
                    p.put("dca_order_id", JSONObject.NULL)
                    log("dca_cancelled_first_target", "symbol" to sym)
                } catch (e: Exception) {
                    log("dca_cancel_error", "symbol" to sym, "err" to (e.message ?: "").take(120))
                }
            }
            saveState()
            log("sl_breakeven_moved", "symbol" to sym, "price" to bePx, "source" to "partial_take")
        } else {
            p.put("needs_user_opinion", true)
            saveState()
            log("partial_take_be_failed", "msg_id" to msgId, "symbol" to sym)
        }
    }

    /** handle_updates: Стоп:<price> moves all stops; CLOSE stems market-close
     *  everything; TAKE stems cut 25% of the single open position; AD stems
     *  and unrelated posts are logged only. */
    private fun handleUpdateText(text: String, msgId: Long, dateIso: String) {
        val low = text.lowercase()
        // Freshness guard (user rule 2026-12-27): posts older than one hour are
        // never acted on -- the channel backlog after downtime must not fire.
        if (isStale(dateIso)) {
            log("stale_post_skipped", "msg_id" to msgId, "date" to dateIso)
            return
        }
        val positions = st.getJSONObject("positions")
        if (AD_WORDS.any { low.contains(it) }) {
            log("post_skipped_ad", "msg_id" to msgId)
            return
        }
        // Profit-update posts (user rule 2026-12-27): routed before the
        // trade-like gate so fraction/profit wording alone reaches them.
        val upd = SignalParser.parseUpdatePost(text, msgId, dateIso)
        if (upd != null) {
            handlePartialTake(upd, msgId)
            return
        }
        val tradeLike = mentionsOpen(text) || (positions.length() == 1 && text.length < 250)
        if (!tradeLike) {
            log("post_logged_info", "msg_id" to msgId) // info only, never traded
            return
        }
        val m = stopUpdateRe.find(text)
        if (m != null && positions.length() > 0) {
            val px = m.groupValues[1].replace(",", ".").toDoubleOrNull()
            if (px != null) {
                val it = positions.keys()
                val syms = mutableListOf<String>()
                while (it.hasNext()) syms.add(it.next())
                for (sym in syms) {
                    val p = positions.optJSONObject(sym) ?: continue
                    cancelAllOrders(sym)
                    val tick = tickOf(sym)
                    val qtyStep = qtyStepOf(sym)
                    val targets = jsonList(p.getJSONObject("sig").optJSONArray("targets"))
                    val side = p.optString("side")
                    val far = if (side == "LONG") targets.maxOrNull() ?: 0.0 else targets.minOrNull() ?: 0.0
                    val rc = setProtect(sym, px, far)
                    p.put("tp_ids", arrOf(placeTps(sym, p.optDouble("qty", 0.0), targets, tick, qtyStep)))
                    if (rc == 0) p.put("sl_id", "trading-stop") else p.put("sl_id", JSONObject.NULL)
                    saveState()
                    log("stop_moved", "symbol" to sym, "price" to px, "retCode" to rc)
                }
            }
            return
        }
        val openSyms = mutableListOf<String>()
        val it2 = positions.keys()
        while (it2.hasNext()) openSyms.add(it2.next())
        if (CLOSE_WORDS.any { low.contains(it) } && openSyms.isNotEmpty()) {
            for (sym in openSyms) {
                val p = positions.optJSONObject(sym) ?: continue
                val pos = p.optDouble("qty", 0.0)
                if (pos != 0.0) {
                    val side = if (pos > 0) "Sell" else "Buy"
                    val r = placeOrderSafe(sym, side, "Market", fmtNum(kotlin.math.abs(pos)), null, true)
                    log("closed_by_update", "symbol" to sym, "retCode" to r.retCode)
                }
                cancelAllOrders(sym)
                positions.remove(sym)
            }
            saveState()
            return
        }
        if (TAKE_WORDS.any { low.contains(it) } && openSyms.size == 1) {
            val sym = openSyms[0]
            val p = positions.optJSONObject(sym) ?: return
            val pos = p.optDouble("qty", 0.0)
            val qtyStep = qtyStepOf(sym)
            // true 25%, lot-step aligned, floor qty_step
            val cut = maxOf(qtyStep, roundToStep(kotlin.math.abs(pos) * 0.25, qtyStep))
            if (pos != 0.0) {
                val side = if (pos > 0) "Sell" else "Buy"
                val qcut = minOf(cut, kotlin.math.abs(pos))
                val r = placeOrderSafe(sym, side, "Market", fmtNum(qcut), null, true)
                log("partial_take_profit", "symbol" to sym, "qty" to qcut, "retCode" to r.retCode)
            }
            return
        }
    }

    // --------------------------------------------------------- manage loop

    private fun posTargets(p: JSONObject): List<Double> =
        jsonList(p.getJSONObject("sig").optJSONArray("targets"))

    private fun managePositions() {
        val positions = st.getJSONObject("positions")
        val keysIt = positions.keys()
        val syms = mutableListOf<String>()
        while (keysIt.hasNext()) syms.add(keysIt.next())

        for (sym in syms) {
            val p = positions.optJSONObject(sym) ?: continue
            // Pending limit entry (user rule 2027-01-01): handled separately --
            // the pos==0 branch below would cancel the resting entry orders
            // and untrack the record before the entry ever fills.
            if (p.optBoolean("pending_entry")) {
                managePendingEntry(sym, p)
                continue
            }
            val pos = positionOf(sym)
            if (pos == 0.0) {
                cancelAllOrders(sym)
                positions.remove(sym)
                saveState()
                log("position_closed", "symbol" to sym)
                continue
            }
            val oldQty = p.optDouble("qty", 0.0)
            if (kotlin.math.abs(pos) != kotlin.math.abs(oldQty)) {
                // size changed (DCA limit fill / TP fill / manual): refresh avg
                // from the exchange, mark a DCA fill, resync the ladder at the
                // new size and log any targets already crossed.
                val exAvg = positionAvgPrice(sym)
                if (exAvg != null) p.put("avg_px", exAvg)
                val dcaOrderId = dcaIdOf(p)
                if (dcaOrderId.isNotEmpty() && kotlin.math.abs(pos) > kotlin.math.abs(oldQty)) {
                    p.put("dca_done", true)
                    p.put("dca_order_id", JSONObject.NULL)
                    log("dca_filled", "symbol" to sym, "qty" to pos)
                }
                // Rung-fill break-even (user rule 2026-12-31): a size DECREASE
                // means a reduce-only TP rung filled on the exchange. If that
                // rung is gone from the open-order list (Bybit's realtime
                // endpoint drops filled orders) and break-even is not armed yet,
                // the first target has traded -> move SL to fee-adjusted
                // break-even and cancel any resting DCA (standing rule). This
                // is exchange-side and catches the fast wicks the 15-s price
                // poll misses (the 2026-12-30 DOGE case). A manual partial
                // close also shrinks the size, but its rungs stay resting --
                // requiring a recorded rung id to be gone keeps that from
                // tripping break-even.
                if (kotlin.math.abs(pos) < kotlin.math.abs(oldQty) && !p.optBoolean("be_done")) {
                    val openIds = openOrderIds(sym)
                    val tpArr = p.optJSONArray("tp_ids")
                    var rungFilled = false
                    if (tpArr != null) {
                        for (i in 0 until tpArr.length()) {
                            val id = tpArr.optString(i, "")
                            if (id.isNotEmpty() && id != "null" && !openIds.contains(id)) {
                                rungFilled = true
                                break
                            }
                        }
                    }
                    // v29 partial sub-orders: a recorded partial order id gone
                    // from the open list WHILE the size dropped = the first
                    // partial TP filled -> same break-even path. The size-drop
                    // gate keeps a resync cancel (which removes partial orders
                    // too) from being misread as a fill.
                    val pArr = p.optJSONArray("partial_tps")
                    if (!rungFilled && pArr != null) {
                        for (i in 0 until pArr.length()) {
                            val e = pArr.optJSONObject(i) ?: continue
                            val id = e.optString("order_id", "")
                            if (id.isNotEmpty() && id != "null" && !openIds.contains(id)) {
                                rungFilled = true
                                break
                            }
                        }
                    }
                    if (rungFilled) {
                        p.put("be_done", true)
                        val d = dcaIdOf(p)
                        if (d.isNotEmpty()) {
                            try {
                                client.cancelOrder(sym, d)
                                p.put("dca_order_id", JSONObject.NULL)
                                log("dca_cancelled_first_target", "symbol" to sym)
                            } catch (e: Exception) {
                                log("dca_cancel_error", "symbol" to sym, "err" to (e.message ?: "").take(120))
                            }
                        }
                        val avgForBe = exAvg ?: p.optDouble("avg_px", 0.0)
                        val bePx = feeAdjustedBe(avgForBe, p.optString("side"))
                        log("sl_breakeven_moved", "symbol" to sym, "price" to bePx,
                            "source" to "tp_rung_fill")
                    }
                }
                val cur = tickerPrice(sym)
                val targets = posTargets(p)
                val side = p.optString("side")
                val crossed = targets.filter {
                    (side == "LONG" && cur >= it) || (side == "SHORT" && cur <= it)
                }
                val slPx = if (p.optBoolean("be_done") && !p.isNull("avg_px"))
                    feeAdjustedBe(p.optDouble("avg_px", 0.0), side) else null
                val (tpIds, rc) = syncOrders(sym, pos, side, targets, sigStop(p), slPx)
                p.put("qty", pos)
                p.put("tp_ids", arrOf(tpIds))
                // The resync cancelled the partial sub-orders along with
                // everything else and rebuilt a standard ladder -- drop their
                // stale records so a later size drop is not misread as a
                // partial fill.
                if (p.has("partial_tps")) p.put("partial_tps", JSONArray())
                if (rc == 0) p.put("sl_id", "trading-stop") else p.put("sl_id", JSONObject.NULL)
                saveState()
                log("orders_resynced", "symbol" to sym, "qty" to pos,
                    "crossed_targets" to darrOf(crossed),
                    "retCode" to rc)
            }

            // Partial-position TP break-even, price-cross backstop (user rule
            // 2026-12-31): positions exited partly through Partial ("part of
            // position") TP sub-orders must fire the fee-adjusted break-even
            // when the FIRST of them fills. The order-id fill detection lives
            // in the size-change branch above (the size-drop gate keeps a
            // resync cancel from being misread as a fill); this block covers
            // the plain price cross for every loop tick. Either way: SL to
            // fee-adjusted break-even + cancel any resting DCA (standing rule).
            val partialArr = p.optJSONArray("partial_tps")
            if (partialArr != null && partialArr.length() > 0 && !p.optBoolean("be_done")) {
                val side = p.optString("side")
                var fired = false
                val prices = mutableListOf<Double>()
                for (i in 0 until partialArr.length()) {
                    val e = partialArr.optJSONObject(i) ?: continue
                    val px = e.optDouble("price", 0.0)
                    if (px > 0.0) prices.add(px)
                }
                val nearest = if (side == "LONG") prices.minOrNull() else prices.maxOrNull()
                if (nearest != null && nearest > 0.0) {
                    val cur = tickerPrice(sym)
                    fired = (side == "LONG" && cur >= nearest) || (side == "SHORT" && cur <= nearest)
                }
                if (fired) {
                    val exAvg = positionAvgPrice(sym)
                    if (exAvg != null && exAvg > 0.0) p.put("avg_px", exAvg)
                    val avgForBe = if (!p.isNull("avg_px")) p.optDouble("avg_px", 0.0) else 0.0
                    val bePx = feeAdjustedBe(avgForBe, side)
                    val far = if (side == "LONG") posTargets(p).maxOrNull() ?: 0.0
                              else posTargets(p).minOrNull() ?: 0.0
                    val rc = if (far > 0.0) setProtect(sym, bePx, far)
                             else try { client.setTradingStop(sym, bePx, null); 0 }
                                  catch (e: Exception) {
                                      log("protect_error", "symbol" to sym, "err" to (e.message ?: "").take(120))
                                      -1
                                  }
                    if (rc == 0) {
                        p.put("be_done", true)
                        val d = dcaIdOf(p)
                        if (d.isNotEmpty()) {
                            try {
                                client.cancelOrder(sym, d)
                                p.put("dca_order_id", JSONObject.NULL)
                                log("dca_cancelled_first_target", "symbol" to sym)
                            } catch (e: Exception) {
                                log("dca_cancel_error", "symbol" to sym, "err" to (e.message ?: "").take(120))
                            }
                        }
                        saveState()
                        log("sl_breakeven_moved", "symbol" to sym, "price" to bePx,
                            "source" to "partial_tp_first")
                    }
                }
            }

            // DCA add — two modes:
            //  * limit mode: pre-placed exchange Limit at the Усреднение level
            //    (dca_order_id); if a resync cancelled it without a fill, re-place.
            //  * market-watch mode (legacy, no dca_order_id): fire a market add
            //    when price crosses dca_px, then resync at the new size.
            val dcaDone = p.optBoolean("dca_done")
            if (!p.isNull("dca_px") && !dcaDone) {
                val dcaPx = p.optDouble("dca_px", 0.0)
                val side = p.optString("side")
                val dcaOrderId = dcaIdOf(p)
                if (dcaOrderId.isNotEmpty()) {
                    val openIds = openOrderIds(sym)
                    if (!openIds.contains(dcaOrderId)) {
                        // gone without a fill (e.g. a resync cancelled it) -> re-place
                        val r = placeDcaAdd(if (side == "LONG") "Buy" else "Sell",
                            sym, dcaPx, p.optDouble("init_qty", 0.0))
                        if (r != null) {
                            p.put("dca_order_id", r)
                            saveState()
                            log("dca_rearmed", "symbol" to sym, "orderId" to r)
                        } else {
                            // placement failed -> fall back to market-watch
                            p.put("dca_order_id", JSONObject.NULL)
                            saveState()
                            log("dca_rearm_failed_market_fallback", "symbol" to sym)
                        }
                    }
                } else {
                    val px = tickerPrice(sym)
                    val trig = (side == "LONG" && px <= dcaPx) || (side == "SHORT" && px >= dcaPx)
                    if (trig) {
                        // DCA add = 100% of initial position
                        val qtyStep = qtyStepOf(sym)
                        val contracts = floorToStep(p.optDouble("init_qty", 0.0), qtyStep)
                        // guard must be lot-step based, not ">= 1 token": BTC-class
                        // positions (lot step 0.001) could never fire a market DCA
                        // add -- the same stale guard v10 fixed on the entry path
                        // (BTC DCA at 44000 was silently dead).
                        if (contracts >= qtyStep) {
                            val r = placeOrderSafe(sym, if (side == "LONG") "Buy" else "Sell",
                                "Market", fmtNum(contracts), null, false)
                            log("dca_added", "symbol" to sym, "qty" to contracts, "retCode" to r.retCode)
                            if (r.ok) {
                                p.put("dca_done", true)
                                // equal-size add -> simple average
                                p.put("avg_px", (p.optDouble("avg_px", 0.0) + px) / 2.0)
                                // resync TP ladder + trading-stop at the NEW size
                                // (same iteration) and report crossed targets.
                                val newPos = positionOf(sym)
                                val cur = tickerPrice(sym)
                                val targets = posTargets(p)
                                val crossed = targets.filter {
                                    (side == "LONG" && cur >= it) || (side == "SHORT" && cur <= it)
                                }
                                val slPx = if (p.optBoolean("be_done") && !p.isNull("avg_px"))
                                    feeAdjustedBe(p.optDouble("avg_px", 0.0), side) else null
                                val (tpIds, rc) = syncOrders(sym, newPos, side, targets, sigStop(p), slPx)
                                p.put("qty", newPos)
                                p.put("tp_ids", arrOf(tpIds))
                                if (rc == 0) p.put("sl_id", "trading-stop") else p.put("sl_id", JSONObject.NULL)
                                saveState()
                                log("dca_resynced", "symbol" to sym, "qty" to newPos,
                                    "crossed_targets" to darrOf(crossed),
                                    "retCode" to rc)
                            }
                        }
                    }
                }
            }

            // rule: first target reached -> SL to fee-adjusted break-even, and
            // cancel any still-resting DCA add order.
            val targets = posTargets(p)
            if (!p.optBoolean("be_done") && targets.isNotEmpty()) {
                val side = p.optString("side")
                val first = if (side == "LONG") targets.minOrNull() ?: 0.0 else targets.maxOrNull() ?: 0.0
                val far = if (side == "LONG") targets.maxOrNull() ?: 0.0 else targets.minOrNull() ?: 0.0
                val px = tickerPrice(sym)
                val hit = (side == "LONG" && px >= first) || (side == "SHORT" && px <= first)
                if (hit) {
                    // fee-adjusted break-even: offset the SL by commission on
                    // the favorable side (LONG above avg, SHORT below avg).
                    val avg = if (!p.isNull("avg_px")) p.optDouble("avg_px", 0.0) else px
                    val bePx = if (side == "LONG") avg * (1.0 + FEE_BUFFER) else avg * (1.0 - FEE_BUFFER)
                    val rc = setProtect(sym, bePx, far)
                    if (rc == 0) {
                        p.put("be_done", true)
                        val dcaOrderId = dcaIdOf(p)
                        if (dcaOrderId.isNotEmpty()) {
                            try {
                                client.cancelOrder(sym, dcaOrderId)
                                p.put("dca_order_id", JSONObject.NULL)
                                log("dca_cancelled_first_target", "symbol" to sym)
                            } catch (e: Exception) {
                                log("dca_cancel_error", "symbol" to sym, "err" to (e.message ?: "").take(120))
                            }
                        }
                        saveState()
                        log("sl_breakeven_moved", "symbol" to sym, "price" to bePx)
                    }
                }
            }
        }
    }

    // ----------------------------------------------------------- main loop

    /** Blocking engine loop (run on the daemon thread by EngineController):
     *  drain queued signals -> manage positions -> save -> heartbeat -> 15 s.
     *  Exits when the running flag clears. */
    fun runLoop() {
        client.loadCredentials()
        while (EngineController.isRunning(ctx)) {
            try {
                drainSignals()
            } catch (e: Exception) {
                log("signal_error", "err" to (e.message ?: "").take(200))
            }
            try {
                managePositions()
            } catch (e: Exception) {
                log("manage_error", "err" to (e.message ?: "").take(200))
            }
            try {
                checkWatchOrders()
            } catch (e: Exception) {
                log("watch_orders_error", "err" to (e.message ?: "").take(200))
            }
            saveState()
            EngineController.touchHeartbeat(ctx)
            try {
                Thread.sleep(LOOP_SEC_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
        saveState()
        EngineController.touchHeartbeat(ctx)
    }
}