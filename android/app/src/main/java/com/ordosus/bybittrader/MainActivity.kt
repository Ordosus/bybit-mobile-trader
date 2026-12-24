package com.ordosus.bybittrader

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Stats dashboard (classic Views — no Compose).
 *
 * - Wallet balance, open positions (symbol, side, qty, open TPs, realized PnL,
 *   unrealized PnL), engine status, last-updated time.
 * - Refresh button (immediate pull), Start/Stop engine button,
 *   hidden Settings entry (top-right menu) for credentials.
 * - Update banner appears when UpdateManager has a downloaded APK waiting
 *   that is NOT yet installed (updatePending()), or shows live download
 *   progress while an update downloads (updateState()/downloadPercent()).
 *
 * Background polling: a plain Handler loop on the main looper —
 * 60 s cadence while the screen is visible, 300 s while paused (battery).
 * The LAN agent + Telegram watcher keep running independently in
 * NotificationService (foreground service).
 */
class MainActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private val client = BybitClient(this)
    private val updater by lazy { UpdateManager(applicationContext) }

    private lateinit var tvBalance: TextView
    private lateinit var tvEngine: TextView
    private lateinit var tvUpdated: TextView
    private lateinit var llPositions: LinearLayout
    private lateinit var tvBanner: TextView
    private lateinit var btnEngine: Button

    private val pollIntervalVisible = 60_000L
    private val pollIntervalHidden = 300_000L

    // Simple visibility signal (Activity.isResumed doesn't exist in this API set);
    // toggled from onResume/onPause on the main thread, read from the poll loop.
    @Volatile private var screenVisible = true

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshData()
            val next = if (screenVisible) pollIntervalVisible else pollIntervalHidden
            handler.postDelayed(this, next)
        }
    }

    private val tsFormat = SimpleDateFormat("HH:mm:ss yyyy-MM-dd", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvBalance = findViewById(R.id.tv_balance)
        tvEngine = findViewById(R.id.tv_engine)
        tvUpdated = findViewById(R.id.tv_updated)
        llPositions = findViewById(R.id.ll_positions)
        tvBanner = findViewById(R.id.tv_update_banner)
        btnEngine = findViewById(R.id.btn_engine)

        findViewById<Button>(R.id.btn_refresh).setOnClickListener { refreshData() }
        btnEngine.setOnClickListener {
            if (EngineController.isRunning(this)) {
                EngineController.stop(this)
            } else {
                EngineController.start(this)
            }
            refreshData()
        }
        tvBanner.setOnClickListener {
            // "Update available — tap to install" -> OS installer (one tap
            // confirms). v13: a null intent used to silently refresh the data
            // ("tap does nothing"); now it tells the user why and re-checks
            // for the update file in the background. A blocked launch
            // (installer activity missing) surfaces as a toast instead of a
            // crash.
            val intent = updater.installIntent()
            if (intent != null) {
                try {
                    startActivity(intent)
                } catch (e: Exception) {
                    android.widget.Toast.makeText(this,
                        "Installer could not start: ${(e.message ?: "unknown").take(120)}",
                        android.widget.Toast.LENGTH_LONG).show()
                    refreshData()
                }
            } else {
                android.widget.Toast.makeText(this,
                    "Update file not ready -- re-checking for updates",
                    android.widget.Toast.LENGTH_SHORT).show()
                Thread { updater.pollNow() }.apply { isDaemon = true; start() }
                refreshData()
            }
        }

        // Notification permission (Android 13+) so the update banner's
        // notification is actually visible.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        // Ensure the persistent agent service is running while the app is open.
        startForegroundService(Intent(this, NotificationService::class.java))
    }

    override fun onResume() {
        super.onResume()
        screenVisible = true
        handler.removeCallbacks(refreshRunnable)
        refreshData()
        handler.postDelayed(refreshRunnable, pollIntervalVisible) // first re-poll after 60 s
    }

    override fun onPause() {
        super.onPause()
        screenVisible = false
        // The loop keeps running; the next tick uses the 300 s interval.
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.menu_settings) {
            startActivity(Intent(this, SettingsActivity::class.java))
            return true
        }
        if (item.itemId == R.id.menu_telegram) {
            startActivity(Intent(this, TelegramAuthActivity::class.java))
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    /** Pull wallet + positions off the UI thread, render on the main thread. */
    private fun refreshData() {
        Thread {
            var walletJson: JSONObject? = null
            var positions = listOf<JSONObject>()
            var error: String? = null
            try {
                client.loadCredentials()
                walletJson = client.getWalletBalance()
                positions = client.getPositions()
            } catch (e: Exception) {
                error = e.message
            }

            // Open target-order counts per position (user request 2026-12-24:
            // the Entry column was replaced with "TPs"). A TP rung is a Limit
            // order on the OPPOSITE side of the position, priced beyond the
            // average entry in the profit direction (LONG -> Sell limits above
            // entry, SHORT -> Buy limits below entry). That filter naturally
            // excludes DCA adds (same side, adverse level) and stop orders
            // (market-triggered). A failing symbol just shows 0.
            val tpCounts = mutableMapOf<String, Int>()
            for (pos in positions) {
                val sym = pos.optString("symbol", "")
                if (sym.isEmpty()) continue
                val side = pos.optString("side", "")
                val entry = pos.optString("avgPrice", "").toDoubleOrNull() ?: 0.0
                var n = 0
                try {
                    for (o in client.getOrders(sym)) {
                        if (o.optString("orderType", "") != "Limit") continue
                        val oside = o.optString("side", "")
                        val oprice = o.optString("price", "").toDoubleOrNull() ?: 0.0
                        val isTp = (side == "Buy" && oside == "Sell" && entry > 0.0 && oprice > entry) ||
                                   (side == "Sell" && oside == "Buy" && entry > 0.0 && oprice < entry)
                        if (isTp) n++
                    }
                } catch (_: Exception) { /* orders unavailable for this symbol */ }
                tpCounts[sym] = n
            }

            // Also nudge the update check on manual refresh.
            Thread { updater.pollNow() }.apply { isDaemon = true; start() }

            val wallet = walletJson
            val positionsCopy = positions
            val err = error
            val engine = EngineController.isRunning(this)
            // Engine liveness detail: heartbeat age (the engine ticks every
            // 15 s, so a fresh heartbeat means the 15-s loop is alive).
            val hbAgeMs = EngineController.lastHeartbeat(this)
            val hbAge = if (hbAgeMs > 0) {
                val s = (System.currentTimeMillis() - hbAgeMs) / 1000
                if (s < 60) "${s}s" else if (s < 3600) "${s / 60}m" else "${s / 3600}h"
            } else "never"
            val tracked = positionsCopy.size
            // updatePending() (not a bare pendingApk() check) — it ignores
            // already-installed / legacy records, so the banner can't stick.
            val pending = updater.updatePending()
            // Live update-process state for the banner (user request
            // 2026-12-24: progress visible in-app too -- the notification
            // carries the real progress bar during the download).
            val updState = updater.updateState()
            val updPct = updater.downloadPercent()
            val ts = tsFormat.format(Date())

            runOnUiThread {
                tvUpdated.text = getString(R.string.last_updated, ts)

                if (err != null) {
                    tvBalance.text = getString(R.string.error_prefix, err)
                } else if (wallet != null) {
                    val eq = wallet.optString("totalEquity", "?")
                    // Bybit's field is totalAvailableBalance — "availableBalance"
                    // doesn't exist in the wallet-balance response and rendered
                    // as "?".
                    val avail = wallet.optString("totalAvailableBalance", "?")
                    tvBalance.text = getString(R.string.balance_fmt, eq, avail)
                }

                tvEngine.text = if (engine) getString(R.string.engine_running, hbAge, tracked)
                                else getString(R.string.engine_stopped)
                btnEngine.text = if (engine) getString(R.string.stop_engine)
                                 else getString(R.string.start_engine)

                // Update banner: pending install OR live download progress
                when {
                    pending -> {
                        tvBanner.visibility = View.VISIBLE
                        tvBanner.text = getString(R.string.update_banner)
                    }
                    updState == "downloading" -> {
                        tvBanner.visibility = View.VISIBLE
                        tvBanner.text = getString(R.string.update_downloading, updPct)
                    }
                    else -> tvBanner.visibility = View.GONE
                }

                // Positions list (built programmatically to avoid extra deps)
                llPositions.removeAllViews()
                if (err != null) {
                    // err is a non-null local copy; smart-casts to String here.
                    llPositions.addView(makeRow(err, "", "", "", "", ""))
                } else if (wallet != null && positionsCopy.isEmpty()) {
                    llPositions.addView(makeRow(getString(R.string.no_positions), "", "", "", "", ""))
                } else {
                    // Header = one cell per column, joined with the same
                    // separator as the data rows. "Entry" was replaced with
                    // "TPs" (open target-order count) per user request
                    // 2026-12-24 -- see the tpCounts computation above.
                    llPositions.addView(makeRow("Symbol", "Side", "Qty", "TPs", "Realized", "Unrealized"))
                    for (p in positionsCopy) {
                        val sym = p.optString("symbol", "?")
                        // Bybit V5 field names are British-spelled and differ
                        // from the obvious guesses: avgPrice (not entryPrice),
                        // unrealisedPnl / cumRealisedPnl (not ...ized...).
                        // The old reads all missed -> "?" entry and 0 PnL.
                        val realized = p.optString("cumRealisedPnl", "0")
                        val unrealized = p.optString("unrealisedPnl", "0")
                        val color = if (unrealized.toDoubleOrNull()?.let { it < 0 } == true)
                            0xFFE57373.toInt() else 0xFF81C784.toInt()
                        llPositions.addView(makeRow(
                            sym,
                            p.optString("side", "?"),
                            p.optString("size", "?"),
                            tpCounts[sym]?.toString() ?: "0",
                            realized,
                            unrealized))
                        val last = llPositions.getChildAt(llPositions.childCount - 1)
                        if (last is TextView) last.setTextColor(color)
                    }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun makeRow(vararg cells: String): TextView {
        val row = TextView(this)
        row.text = cells.joinToString("  |  ")
        row.setTextColor(0xFFBDBDBD.toInt())
        row.textSize = 14f
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = 8
        row.layoutParams = lp
        return row
    }
}
