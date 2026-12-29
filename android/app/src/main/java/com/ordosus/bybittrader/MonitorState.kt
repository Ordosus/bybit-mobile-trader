package com.ordosus.bybittrader

import org.json.JSONObject

/**
 * Shared monitor statistics (v26): written by NotificationService's watchdog
 * thread, read by the LAN agent `monitor_status` action so the PC can verify
 * the monitor end to end. Process-lifetime singleton.
 */
object MonitorState {

    @Volatile var lastCheckTs = 0L
    @Volatile var engineRestarts = 0
    @Volatile var watcherRestarts = 0
    @Volatile var alertsSent = 0

    private val lock = Any()
    private val recent = mutableListOf<String>() // last alerts, oldest first

    fun recordEngineRestart() { engineRestarts++ }

    fun recordWatcherRestart() { watcherRestarts++ }

    fun recordAlert(text: String) {
        synchronized(lock) {
            alertsSent++
            recent.add(text)
            while (recent.size > 5) recent.removeAt(0)
        }
    }

    fun statusJson(): JSONObject {
        val o = JSONObject()
        o.put("last_check_ts", lastCheckTs)
        o.put("engine_restarts", engineRestarts)
        o.put("watcher_restarts", watcherRestarts)
        o.put("alerts_sent", alertsSent)
        val arr = org.json.JSONArray()
        synchronized(lock) { for (t in recent) arr.put(t) }
        o.put("recent_alerts", arr)
        return o
    }
}