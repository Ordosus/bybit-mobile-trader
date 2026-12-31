package com.ordosus.bybittrader

import org.json.JSONArray
import org.json.JSONObject

/**
 * Faithful Kotlin port of the PC-side parser in src/telegram/scan_signals.py.
 *
 * Parses Telegram channel posts of the form:
 *
 *   📈 BTC/USDT LONG
 *   Вход: market / 45000
 *   Усреднение: 44000, 43000
 *   Цели: 45858 47164 48116 50381
 *   Стоп: 42100
 *
 * Rules (mirroring scan_signals.py exactly):
 *  - strip asterisks from the text first (markdown bold markers),
 *  - header (see HEADER_RE below): a symbol of 1-12 chars A-Z0-9, then a
 *    slash, then the quote currency USDT, USDC, USD or PERP with at most
 *    two trailing asterisks, then LONG or SHORT — case-insensitive.
 *    (The KDoc cannot quote the regex verbatim: an asterisk directly before
 *    a slash would terminate this comment.)
 *  - fields: Вход (entry, free string), Усреднение (dca), Цели (targets),
 *    Стоп (stop); numeric fields split on whitespace, commas become dots,
 *    each token parsed as Double,
 *  - a message is a signal ONLY if at least one of dca/targets/stop parsed.
 *
 * Output JSONObject keys: pair, side, entry (only if present), dca/targets/stop
 * (only if present — same optional-key behavior as the Python dict), msg_id, date.
 */
object SignalParser {

    // Header like: **BTC/USDT LONG** or LINEA/USDT SHORT (emoji/markdown optional).
    private val HEADER_RE =
        Regex("(?i)([A-Z0-9]{1,12})\\s*/\\s*(USDT|USDC|USD|PERP)\\*{0,2}\\s*(LONG|SHORT)")

    private val ENTRY_RE = Regex("(?i)Вход\\s*:\\s*(.+)")
    private val DCA_RE = Regex("(?i)Усреднение\\s*:\\s*([\\d.,\\s]+)")
    private val TARGETS_RE = Regex("(?i)Цели\\s*:\\s*([\\d.,\\s]+)")
    private val STOP_RE = Regex("(?i)Стоп\\s*:\\s*([\\d.,]+)")

    /**
     * Parse one channel message. Returns a JSONObject signal, or null if the text
     * is not a trade signal. [msgId] and [dateIso] are stamped into the result
     * (same as the PC watcher, which adds msg.id / msg.date.isoformat()).
     */
    fun parse(text: String, msgId: Long, dateIso: String): JSONObject? {
        // Python: t = text.replace("*", "")
        val t = text.replace("*", "")
        val m = HEADER_RE.find(t) ?: return null

        val sig = JSONObject()
        sig.put("pair", "${m.groupValues[1]}/${m.groupValues[2]}")
        sig.put("side", m.groupValues[3].uppercase())

        // entry — free-form string, kept verbatim (trimmed), like the Python watcher.
        ENTRY_RE.find(t)?.let { fm ->
            val v = fm.groupValues[1].trim()
            if (v.isNotEmpty()) sig.put("entry", v)
        }

        // numeric fields: split on whitespace, ',' -> '.', parse Double.
        // Wrapped in explicit JSONArrays -- the engine's signalFromJson reads
        // these with optJSONArray, which returns null for a raw Kotlin List;
        // that silent null made targets fall back to [0.0] and stop to 0.0
        // (the 2026-12-30 XAUT/ETHFI instant-break-even + SL-at-zero bug).
        parseNumList(DCA_RE.find(t)?.groupValues?.get(1))?.let { sig.put("dca", numArr(it)) }
        parseNumList(TARGETS_RE.find(t)?.groupValues?.get(1))?.let { sig.put("targets", numArr(it)) }
        parseNumList(STOP_RE.find(t)?.groupValues?.get(1))?.let { sig.put("stop", numArr(it)) }

        // only count as signal if at least one numeric field parsed
        val hasNumeric = sig.has("dca") || sig.has("targets") || sig.has("stop")
        if (!hasNumeric) return null

        sig.put("msg_id", msgId)
        sig.put("date", dateIso)
        return sig
    }

    /**
     * Python: nums = [float(x.replace(",", ".")) for x in re.split(r"[\s]+", val) if x]
     * Kotlin note: unparseable tokens are skipped instead of aborting the whole
     * message (the Python float() would raise); everything else is identical.
     */
    private fun parseNumList(raw: String?): List<Double>? {
        if (raw == null) return null
        val nums = raw.split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .mapNotNull { it.replace(",", ".").toDoubleOrNull() }
        return if (nums.isEmpty()) null else nums
    }

    /** Wrap parsed numbers in an explicit JSONArray so the engine's
     *  optJSONArray-based reader sees a real array. A raw Kotlin List stored
     *  via put() reads back as null through optJSONArray, which silently
     *  triggered the [0.0] / 0.0 fallbacks in signalFromJson. */
    private fun numArr(nums: List<Double>): JSONArray {
        val a = JSONArray()
        nums.forEach { a.put(it) }
        return a
    }

    // Profit-update posts (user rule 2026-12-27): pair+side header plus a
    // take-profit fraction word ("Фиксирую еще четверть позиции") or a profit
    // figure ("Профит: +62%"). Entry/Mark price lines are captured when present
    // in the TEXT; chart cards posted as images are not OCR'd (see AGENTS.md).
    private val FRACTION_RE =
        Regex("(?i)фиксир\\w*\\s+(?:еще|ещё)\\s*(четверть|половину|треть)")
    private val PROFIT_RE = Regex("(?i)профит\\s*:\\s*([+-]?\\d+(?:[.,]\\d+)?)\\s*%")
    private val ENTRY_PRICE_RE = Regex("(?i)entry\\s+price\\s*:\\s*([\\d.,]+)")
    private val MARK_PRICE_RE = Regex("(?i)mark\\s+price\\s*:\\s*([\\d.,]+)")

    /**
     * Parse a profit-update / partial-take-profit post. Returns
     * {"kind":"partial_take","pair","side","fraction"?,"profit_pct"?,"entry"?,
     *  "mark"?,"msg_id","date"} or null when the text is neither such a post.
     */
    fun parseUpdatePost(text: String, msgId: Long, dateIso: String): JSONObject? {
        val t = text.replace("*", "")
        val m = HEADER_RE.find(t) ?: return null
        val frac = FRACTION_RE.find(t)
        val prof = PROFIT_RE.find(t)
        if (frac == null && prof == null) return null
        val sig = JSONObject()
        sig.put("kind", "partial_take")
        sig.put("pair", "${m.groupValues[1]}/${m.groupValues[2]}")
        sig.put("side", m.groupValues[3].uppercase())
        frac?.let {
            val w = it.groupValues[1]
            sig.put("fraction", when (w) {
                "четверть" -> 0.25
                "половину" -> 0.5
                "треть" -> 1.0 / 3.0
                else -> 0.0
            })
        }
        prof?.let {
            val v = it.groupValues[1].replace(",", ".").toDoubleOrNull()
            if (v != null) sig.put("profit_pct", v)
        }
        ENTRY_PRICE_RE.find(t)?.let { sig.put("entry", it.groupValues[1].replace(",", ".")) }
        MARK_PRICE_RE.find(t)?.let { sig.put("mark", it.groupValues[1].replace(",", ".")) }
        sig.put("msg_id", msgId)
        sig.put("date", dateIso)
        return sig
    }
}