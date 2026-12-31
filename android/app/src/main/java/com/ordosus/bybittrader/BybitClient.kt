package com.ordosus.bybittrader

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Minimal Bybit V5 REST client.
 *
 * Mirrors the protocol used by the PC-side src/bybit/bybit.py (pybit unified
 * trading HTTP session against https://api.bybit.com, testnet=false):
 *
 *  - Base URL: https://api.bybit.com
 *  - Signed endpoints (sign type 2): GET/POST on /v5/... with headers
 *      X-BAPI-TIMESTAMP   : epoch millis at signing time
 *      X-BAPI-API-KEY     : api_key
 *      X-BAPI-SIGN        : HMAC-SHA256(api_secret, timestamp + api_key
 *                           + recv_window + query + body), hex lowercase.
 *                           Query WITHOUT the leading "?"; body is the exact
 *                           JSON string sent (empty string for GETs).
 *      X-BAPI-SIGN-TYPE  : "2"
 *      X-BAPI-RECV-WINDOW: "5000" (same value signed into the payload)
 *  - All responses: {"retCode":0,"result":{...}} — retCode != 0 means error.
 *
 * SECURITY: credentials are NEVER hardcoded. They are read at runtime from
 * <app private files dir>/bybit_credentials.json (set via the in-app Settings
 * screen), with fields api_key / api_secret. Do not commit that file or its
 * contents anywhere.
 */
class BybitClient(private val ctx: Context) {

    private data class Creds(val apiKey: String, val apiSecret: String)

    @Volatile private var creds: Creds? = null

    /** Clock-offset correction in milliseconds: (Bybit server time) minus
     *  (local device time). Every HTTPS response carries an RFC1123 `Date`
     *  header, so each request re-syncs this offset and signing timestamps
     *  are shifted by it. Without this the phone's clock drift made signed
     *  calls fail retCode 10002 (timestamp outside the 5 s recv window) and
     *  NTP/automatic-time on HiOS did not fully cure the drift. */
    @Volatile private var clockOffsetMs: Long = 0L

    fun loadCredentials(): Boolean {
        val f = java.io.File(ctx.filesDir, "bybit_credentials.json")
        if (!f.exists()) { creds = null; return false }
        val obj = JSONObject(f.readText())
        val key = obj.optString("api_key", "")
        val secret = obj.optString("api_secret", "")
        creds = if (key.isNotEmpty() && secret.isNotEmpty()) Creds(key, secret) else null
        return creds != null
    }

    private fun requireCreds(): Creds {
        val c = creds ?: let { loadCredentials(); creds } ?: throw IllegalStateException(
            "Missing credentials: open Settings and paste api_key/api_secret")
        return c
    }

    private fun sign(timestamp: String, payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(requireCreds().apiSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        // The HMAC input MUST start with the timestamp: Bybit signs
        // timestamp + api_key + recv_window + query + body. An earlier build
        // hashed only the payload (timestamp accepted but unused) and Bybit
        // answered retCode 10004 with origin_string starting at the timestamp.
        val bytes = mac.doFinal((timestamp + payload).toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** Parses an RFC1123 `Date` header into epoch millis (GMT), or -1 when
     *  the header is missing or unparseable (proxies sometimes strip it). */
    private fun parseServerTime(dateHeader: String?): Long {
        if (dateHeader == null) return -1L
        return try {
            val sdf = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
            sdf.timeZone = java.util.TimeZone.getTimeZone("GMT")
            val d = sdf.parse(dateHeader) ?: return -1L
            d.time
        } catch (e: Exception) { -1L }
    }

    /** Folds one server-time sample into the running offset. First sample is
     *  taken as-is; afterwards an EMA (0.5) smooths the `Date` header's
     *  1-second resolution and network latency jitter, while a big jump
     *  (real clock drift) is adopted immediately. */
    private fun updateClock(serverMs: Long) {
        if (serverMs < 0) return
        val raw = serverMs - System.currentTimeMillis()
        clockOffsetMs = if (clockOffsetMs == 0L) raw
                        else if (Math.abs(raw - clockOffsetMs) > 1500) raw
                        else (clockOffsetMs + raw) / 2
    }

    /** One HTTP exchange. Returns (statusCode, body text, server Date header
     *  millis or -1). The Date header is folded into clockOffsetMs BEFORE
     *  disconnect so the NEXT request signs with a corrected timestamp. */
    private fun exchange(method: String, url: String, ts: String, apiKey: String, signature: String, b: String, path: String): Triple<Int, String, Long> {
        val conn = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("X-BAPI-TIMESTAMP", ts)
                setRequestProperty("X-BAPI-API-KEY", apiKey)
                setRequestProperty("X-BAPI-SIGN", signature)
                setRequestProperty("X-BAPI-SIGN-TYPE", "2")
                setRequestProperty("X-BAPI-RECV-WINDOW", RECV_WINDOW)
                setRequestProperty("Content-Type", "application/json")
                if (b.isNotEmpty()) doOutput = true else doInput = true
            }
        } catch (e: Exception) {
            throw BybitException("$method $path: connect failed: ${e.message}")
        }
        if (b.isNotEmpty()) {
            try { conn.outputStream.use { it.write(b.toByteArray(Charsets.UTF_8)) } }
            catch (e: Exception) { throw BybitException("$method $path: body write failed: ${e.message}") }
        }

        val serverMs = parseServerTime(conn.getHeaderField("Date"))
        updateClock(serverMs)

        val code: Int
        val text: String
        try {
            code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            text = stream?.readBytes()?.let { String(it, Charsets.UTF_8) } ?: ""
        } catch (e: Exception) {
            throw BybitException("$method $path: response read failed: ${e.message}")
        } finally {
            conn.disconnect()
        }
        return Triple(code, text, serverMs)
    }

    /** Performs a signed request. query may be null (GET) or "?a=b&...".
     *  Signature (sign type 2, verified against api.bybit.com 2026-12-23):
     *  HMAC-SHA256(secret, timestamp + api_key + recv_window + query + body)
     *  where query has NO leading "?" and body is the exact JSON string sent.
     *  recv_window must also travel in the X-BAPI-RECV-WINDOW header. The old
     *  formula (apiKey + "&" + query-with-"?" + body, no recv_window/SIGN-TYPE)
     *  is rejected by Bybit with retCode 10004 on every signed call.
     *
     *  CLOCK-CORRECTION RETRY: if the first attempt comes back retCode 10002
     *  (timestamp outside recv window -- the device clock drifted past the
     *  correction window), the Date header of that very response has already
     *  refreshed clockOffsetMs, and the request is retried ONCE with the
     *  corrected timestamp. Retrying other errors would just repeat them. */
    private fun request(method: String, path: String, query: String?, body: JSONObject?): JSONObject {
        val c = requireCreds()
        val q = query ?: ""
        val b = body?.toString() ?: ""
        var lastMsg = ""
        for (attempt in 1..2) {
            val ts = (System.currentTimeMillis() + clockOffsetMs).toString()
            val signature = sign(ts, c.apiKey + RECV_WINDOW + q.removePrefix("?") + b)
            val (code, text, _) = exchange(method, BASE + path + q, ts, c.apiKey, signature, b, path)

            if (text.isEmpty()) {
                throw BybitException("$method $path: HTTP $code with EMPTY body " +
                    "(nothing to parse -- check phone connectivity, clock or WAF)")
            }
            val json = try { JSONObject(text) } catch (e: Exception) {
                throw BybitException("$method $path: HTTP $code non-JSON response: ${text.take(200)}")
            }
            val retCode = json.optInt("retCode", -1)
            if (code in 200..299 && retCode == 0) {
                val result = json.optJSONObject("result") ?: throw BybitException("HTTP $code: response has no result object")
                return result
            }
            lastMsg = "HTTP $code retCode $retCode: ${json.optString("retMsg")}"
            // 10002 = timestamp rejected; offset was just re-synced from this
            // response's Date header, so one corrected retry is worth it.
            if (retCode != 10002 || attempt == 2) throw BybitException(lastMsg)
        }
        throw BybitException(lastMsg)
    }

    class BybitException(message: String) : Exception(message)

    companion object {
        const val BASE = "https://api.bybit.com"
        const val CATEGORY = "linear" // USDT perpetuals, same as the PC trader
        const val RECV_WINDOW = "5000" // signed into the payload AND sent in X-BAPI-RECV-WINDOW
    }

    /** GET /v5/account/wallet-balance — unified account (as in bybit.py). */
    fun getWalletBalance(): JSONObject {
        val r = request("GET", "/v5/account/wallet-balance", "?accountType=UNIFIED", null)
        val list = r.getJSONArray("list")
        return if (list.length() > 0) list.getJSONObject(0) else JSONObject()
    }

    /** GET /v5/position/list (linear). Optional symbol filter, e.g. "BTCUSDT".
     *  Without a symbol Bybit requires settleCoin (retCode 10001 otherwise),
     *  so the no-symbol branch adds settleCoin=USDT — same as the PC trader. */
    fun getPositions(symbol: String? = null): List<JSONObject> {
        val q = StringBuilder("?category=$CATEGORY")
        if (symbol != null) q.append("&symbol=").append(symbol)
        else q.append("&settleCoin=USDT")
        val r = request("GET", "/v5/position/list", q.toString(), null)
        val out = mutableListOf<JSONObject>()
        val list = r.getJSONArray("list")
        for (i in 0 until list.length()) {
            val p = list.getJSONObject(i)
            if (p.optString("size", "0").toDouble() != 0.0 || p.optString("totalPositionSize", "0").toDouble() != 0.0) {
                out.add(p)
            }
        }
        return out
    }

    /** GET /v5/market/tickers — last price of a linear symbol. */
    fun getPrice(symbol: String): Double {
        val r = request("GET", "/v5/market/tickers", "?category=$CATEGORY&symbol=$symbol", null)
        val list = r.getJSONArray("list")
        return if (list.length() > 0) list.getJSONObject(0).optString("lastPrice").toDouble() else 0.0
    }

    /**
     * POST /v5/position/trading-stop — SL/TP for the open position.
     * Default Full mode mirrors auto_trader.py set_trading_stop(takeProfit=...,
     * stopLoss=...). Partial mode (user rule 2026-12-31: "part of position"
     * TP sub-orders, shown that way in the Bybit UI) adds partial TP/SL orders
     * ALONGSIDE any existing Full ones -- the API can only ADD partial orders,
     * never modify them. When both sides are sent, Bybit requires
     * tpSize == slSize. Pass null for a side to leave it untouched.
     */
    fun setTradingStop(
        symbol: String, sl: Double?, tp: Double?,
        tpslMode: String = "Full",
        tpSize: String? = null,
        slSize: String? = null,
        tpOrderType: String? = null,
        slOrderType: String? = null,
        tpLimitPrice: String? = null,
        slLimitPrice: String? = null
    ): JSONObject {
        val body = JSONObject()
        body.put("category", CATEGORY)
        body.put("symbol", symbol)
        body.put("positionIdx", 0)
        body.put("tpslMode", tpslMode)
        if (sl != null) { body.put("stopLoss", sl.toString()); body.put("slTriggerBy", "LastPrice") }
        if (tp != null) { body.put("takeProfit", tp.toString()); body.put("tpTriggerBy", "LastPrice") }
        if (tpSize != null) body.put("tpSize", tpSize)
        if (slSize != null) body.put("slSize", slSize)
        if (tpOrderType != null) body.put("tpOrderType", tpOrderType)
        if (slOrderType != null) body.put("slOrderType", slOrderType)
        if (tpLimitPrice != null) body.put("tpLimitPrice", tpLimitPrice)
        if (slLimitPrice != null) body.put("slLimitPrice", slLimitPrice)
        return request("POST", "/v5/position/trading-stop", null, body)
    }

    /**
     * POST /v5/order/create.
     * orderType: "Market" or "Limit"; price required for Limit.
     * reduceOnly=true for exits that may only shrink a position (Bybit exempts
     * reduce-only orders from the 5 USDT min-notional rule — same as the PC trader).
     */
    fun placeOrder(
        symbol: String,
        side: String,        // "Buy" | "Sell"
        orderType: String,   // "Market" | "Limit"
        qty: String,
        price: String? = null,
        reduceOnly: Boolean = false,
        timeInForce: String? = null // e.g. "GTC" (used by the pre-placed DCA add)
    ): JSONObject {
        val body = JSONObject()
        body.put("category", CATEGORY)
        body.put("symbol", symbol)
        body.put("side", side)
        body.put("orderType", orderType)
        body.put("qty", qty)
        if (orderType == "Limit" && price != null) body.put("price", price)
        if (reduceOnly) body.put("reduceOnly", true)
        if (timeInForce != null) body.put("timeInForce", timeInForce)
        return request("POST", "/v5/order/create", null, body)
    }

    /** POST /v5/order/cancel — cancel by orderId. */
    fun cancelOrder(symbol: String, orderId: String): JSONObject {
        val body = JSONObject()
        body.put("category", CATEGORY)
        body.put("symbol", symbol)
        body.put("orderId", orderId)
        return request("POST", "/v5/order/cancel", null, body)
    }

    /** GET /v5/market/instruments-info — instrument metadata for a linear
     *  symbol: priceFilter.tickSize, lotSizeFilter.qtyStep (the Python
     *  trader snaps every price/qty through these). */
    fun getInstruments(symbol: String): JSONObject {
        val r = request("GET", "/v5/market/instruments-info",
            "?category=$CATEGORY&symbol=$symbol", null)
        val list = r.getJSONArray("list")
        if (list.length() > 0) return list.getJSONObject(0)
        throw BybitException("no instrument info for $symbol")
    }

    /** GET /v5/order/realtime — OPEN orders for a symbol (used by the engine
     *  to detect DCA fills, re-arm lost DCA orders and cancel stale rungs).
     *  When orderId is given, only that order is returned. */
    fun getOrders(symbol: String, orderId: String? = null): List<JSONObject> {
        val r = request("GET", "/v5/order/realtime",
            "?category=$CATEGORY&symbol=$symbol", null)
        val list = r.getJSONArray("list")
        val out = mutableListOf<JSONObject>()
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            if (orderId == null || o.optString("orderId") == orderId) out.add(o)
        }
        return out
    }

    /** POST /v5/position/set-leverage — the old build called
     *  /v5/position/switch-leverage, which does not exist in V5 (HTTP 404
     *  with an EMPTY body, read back as "nothing to parse" and misread as
     *  "the account rejects leverage"). set-leverage with category +
     *  buy/sell leverage WORKS on this account (proven from the PC against
     *  the same key, 2026-12-24: ARKMUSDT 5x, retCode 0). Still best-effort:
     *  engine sizing does not gate on the result. */
    fun setLeverage(symbol: String, leverage: String): JSONObject {
        val body = JSONObject()
        body.put("category", CATEGORY)
        body.put("symbol", symbol)
        body.put("buyLeverage", leverage)
        body.put("sellLeverage", leverage)
        body.put("positionIdx", 0)
        return request("POST", "/v5/position/set-leverage", null, body)
    }
}
