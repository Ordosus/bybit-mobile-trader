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
 *  - Signed endpoints: POST/GET on /v5/... with headers
 *      X-bapi-timestamp : epoch millis at signing time
 *      X-bapi-apikey    : api_key
 *      X-bapi-signature : HMAC-SHA256(api_secret, timestamp + api_key + "&" + query + body)
 *    (hex lowercase; for GETs body is the empty string)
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
        val bytes = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** Performs a signed request. query may be null (GET) or "?a=b&...". */
    private fun request(method: String, path: String, query: String?, body: JSONObject?): JSONObject {
        val c = requireCreds()
        val ts = System.currentTimeMillis().toString()
        val q = query ?: ""
        val b = body?.toString() ?: ""
        val signature = sign(ts, c.apiKey + "&" + q + b)

        val url = URL(BASE + path + q)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("X-bapi-timestamp", ts)
        conn.setRequestProperty("X-bapi-apikey", c.apiKey)
        conn.setRequestProperty("X-bapi-signature", signature)
        conn.setRequestProperty("Content-Type", "application/json")
        if (b.isNotEmpty()) conn.doOutput = true else conn.doInput = true
        if (b.isNotEmpty()) conn.outputStream.use { it.write(b.toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.readBytes()?.let { String(it, Charsets.UTF_8) } ?: ""
        conn.disconnect()

        val json = JSONObject(text)
        val retCode = json.optInt("retCode", -1)
        if (code !in 200..299 || retCode != 0) {
            throw BybitException("HTTP $code retCode $retCode: ${json.optString("retMsg")}")
        }
        return json.getJSONObject("result")
    }

    class BybitException(message: String) : Exception(message)

    companion object {
        const val BASE = "https://api.bybit.com"
        const val CATEGORY = "linear" // USDT perpetuals, same as the PC trader
    }

    /** GET /v5/account/wallet-balance — unified account (as in bybit.py). */
    fun getWalletBalance(): JSONObject {
        val r = request("GET", "/v5/account/wallet-balance", "?accountType=UNIFIED", null)
        val list = r.getJSONArray("list")
        return if (list.length() > 0) list.getJSONObject(0) else JSONObject()
    }

    /** GET /v5/position/list (linear). Optional symbol filter, e.g. "BTCUSDT". */
    fun getPositions(symbol: String? = null): List<JSONObject> {
        val q = StringBuilder("?category=$CATEGORY")
        if (symbol != null) q.append("&symbol=").append(symbol)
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
     * Mirrors auto_trader.py set_trading_stop(takeProfit=..., stopLoss=...).
     * Pass null for either to leave that side untouched.
     */
    fun setTradingStop(symbol: String, sl: Double?, tp: Double?): JSONObject {
        val body = JSONObject()
        body.put("category", CATEGORY)
        body.put("symbol", symbol)
        body.put("positionIdx", 0)
        if (sl != null) { body.put("stopLoss", sl.toString()); body.put("slTriggerBy", "LastPrice") }
        if (tp != null) { body.put("takeProfit", tp.toString()); body.put("tpTriggerBy", "LastPrice") }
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

    /** POST /v5/position/switch-leverage — best-effort only: agent permissions
     *  reject every value on this account (ErrCode 10001), exactly as the PC
     *  trader observes; the engine sizes around the failure. */
    fun setLeverage(symbol: String, leverage: String): JSONObject {
        val body = JSONObject()
        body.put("category", CATEGORY)
        body.put("symbol", symbol)
        body.put("leverage", leverage)
        body.put("positionIdx", 0)
        return request("POST", "/v5/position/switch-leverage", null, body)
    }
}
