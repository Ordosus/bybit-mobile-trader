package com.ordosus.bybittrader

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Self-update manager.
 *
 * - Checks https://raw.githubusercontent.com/Ordosus/bybit-mobile-trader/main/update/manifest.json
 *   ON DEMAND only: when the PC supervisor sends the LAN "update" signal
 *   (LanAgent action "update"/"update_now") or the user taps the in-app
 *   Refresh button. No autonomous polling (user decision 2026-12-23:
 *   updates are supervisor-dependent). The repo is public, so anonymous
 *   manifest/release checks from the phone work without a token.
 * - Compares manifest components.android_app.version against the RUNNING
 *   APK's versionCode (build.gradle derives versionCode from that same
 *   manifest field). The old pref counter ("app_version") could go stale
 *   and stuck the update banner on an already-installed version; the
 *   versionCode is the ground truth and stale pending records are cleared.
 * - When a newer version exists:
 *     (a) android_app component — resolves the GitHub release tagged v<version>,
 *         finds the asset named after manifest artifact ("android/app-debug.apk"
 *         -> asset "app-debug.apk"), downloads it to <filesDir>/updates/, and
 *         verifies SHA-256 when the manifest provides a non-empty sha256.
 *     (b) src/ components (trader_engine, scripts) — the listed directories are
 *         mirrored from the repo into <cacheDir>/engine_cache/ via the GitHub
 *         contents API (raw.githubusercontent cannot list directories).
 * - Android CANNOT silently install an APK (OS security constraint): we post a
 *   prominent notification + an in-app banner whose tap fires ACTION_VIEW on the
 *   downloaded APK through FileProvider — the user taps once to confirm install.
 */
class UpdateManager(private val ctx: Context) {

    companion object {
        const val MANIFEST_URL =
            "https://raw.githubusercontent.com/Ordosus/bybit-mobile-trader/main/update/manifest.json"
        const val REPO_API = "https://api.github.com/repos/Ordosus/bybit-mobile-trader"
        private const val PREFS = "update"
        private const val KEY_PENDING_APK = "pending_apk_path"
        private const val KEY_PENDING_VERSION = "pending_apk_version"
        private const val CHANNEL_ID = "update_channel"
        private const val NOTIF_ID = 1001
    }

    private val prefs by lazy { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    /** One manifest check + download-if-newer (supervisor signal or Refresh tap). */
    fun pollNow() {
        try {
            val manifest = fetchJson(MANIFEST_URL)
            val version = manifest.optJSONObject("components")
                ?.optJSONObject("android_app")?.optInt("version", 0) ?: 0
            val installed = installedVersionCode()
            if (version > installed) {
                fetchAndroidApp(manifest, version)
            } else {
                // Up to date (or the manifest rolled back): drop any leftover
                // pending record so the banner can never stick on an
                // already-installed version.
                clearPending()
            }
            // Engine source refresh (cheap, informational):
            val engine = manifest.optJSONObject("components")?.optJSONObject("trader_engine")
            if (engine != null) fetchPaths(engine)
        } catch (_: Exception) { /* offline / transient — next tick retries */ }
    }

    /** Path of a pending (downloaded, uninstalled) update APK, or null. */
    fun pendingApk(): File? {
        val p = prefs.getString(KEY_PENDING_APK, null) ?: return null
        val f = File(p)
        return if (f.exists()) f else null
    }

    /** The RUNNING app's versionCode — ground truth for update comparison. */
    private fun installedVersionCode(): Int = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode.toInt()
    } catch (_: Exception) { 0 }

    /** Banner gate: a downloaded update APK that is NEWER than the installed
     *  app. Self-clears records whose file vanished or that are already
     *  installed. Legacy records (downloaded before versionCode tracking
     *  existed, so no version stored) are never trusted here — pollNow()
     *  clears them once the manifest says we're up to date. */
    fun updatePending(): Boolean {
        val path = prefs.getString(KEY_PENDING_APK, null) ?: return false
        val pendingVersion = prefs.getInt(KEY_PENDING_VERSION, 0)
        if (pendingVersion <= 0) return false
        val f = File(path)
        val installed = installedVersionCode()
        if (!f.exists() || installed >= pendingVersion) {
            clearPending()
            return false
        }
        return true
    }

    /** Intent that opens the system installer for the pending APK (user confirms). */
    fun installIntent(): Intent? {
        val apk = pendingApk() ?: return null
        val uri: Uri = FileProvider.getUriForFile(ctx, "com.ordosus.bybittrader.fileprovider", apk)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            // NEW_TASK is a FLAG (int), not a category — must go through addFlags.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, ctx.packageName)
        }
    }

    fun clearPending() {
        prefs.edit().remove(KEY_PENDING_APK).remove(KEY_PENDING_VERSION).commit()
    }

    // ---------------------------------------------------------------- helpers

    private fun fetchText(url: String): String {
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        val text = conn.inputStream.readBytes().let { String(it, Charsets.UTF_8) }
        conn.disconnect()
        return text
    }

    private fun fetchJson(url: String): JSONObject = JSONObject(fetchText(url))

    private fun download(url: String, outFile: File): Long {
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 120_000
        // HttpURLConnection follows redirects by default (no property assignment
        // needed; followRedirects is an OkHttp-style name).
        val total = conn.inputStream.use { input ->
            outFile.outputStream().use { out ->
                input.copyTo(out)
            }
        }
        conn.disconnect()
        return total
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Resolve the GitHub release v<version>, find the asset matching the
     * manifest artifact basename, download to filesDir/updates/, verify SHA-256
     * when provided, then notify + record pending install.
     */
    private fun fetchAndroidApp(manifest: JSONObject, version: Int) {
        val comp = manifest.getJSONObject("components").getJSONObject("android_app")
        val artifactName = comp.optString("artifact", "android/app-debug.apk").substringAfterLast('/')
        val expectedSha = comp.optString("sha256", "")

        // GitHub release metadata: find asset by name.
        val rel = fetchJson("$REPO_API/releases/tags/v$version")
        val assets = rel.getJSONArray("assets")
        var downloadUrl: String? = null
        var size = 0L
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name") == artifactName) {
                downloadUrl = a.optString("browser_download_url")
                break
            }
        }
        if (downloadUrl == null) return // asset not published yet — skip

        val dir = File(ctx.filesDir, "updates").apply { mkdirs() }
        val target = File(dir, "$artifactName-$version.apk")
        download(downloadUrl, target)
        size = target.length()

        if (expectedSha.isNotEmpty()) {
            val actual = sha256(target)
            if (!actual.equals(expectedSha, ignoreCase = true)) {
                target.delete()
                return // corrupted or tampered download — discard
            }
        }

        // Record the pending APK together with its version: updatePending()
        // compares it against the RUNNING app's versionCode, which is what
        // keeps the banner from sticking after the update is installed.
        prefs.edit()
            .putString(KEY_PENDING_APK, target.absolutePath)
            .putInt(KEY_PENDING_VERSION, version)
            .commit()
        postUpdateNotification(version, target.name)
    }

    /** Mirrors src/ directories listed in the manifest into cacheDir/engine_cache. */
    private fun fetchPaths(engine: JSONObject) {
        val paths = engine.optJSONArray("paths") ?: return
        for (i in 0 until paths.length()) {
            val dir = paths.optString(i)
            val entries = try {
                org.json.JSONArray(fetchText("$REPO_API/contents/$dir"))
            } catch (_: Exception) { continue }
            val outDir = File(ctx.cacheDir, "engine_cache").apply { mkdirs() }
            for (j in 0 until entries.length()) {
                val e = entries.optJSONObject(j) ?: continue
                if (e.optString("type") != "file") continue
                val name = e.optString("name")
                val url = e.optString("download_url")
                if (url.isEmpty()) continue
                val f = File(outDir, name)
                try { download(url, f) } catch (_: Exception) { }
            }
        }
    }

    /** Prominent notification; tapping it fires the same ACTION_VIEW installer intent. */
    private fun postUpdateNotification(version: Int, fileName: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_HIGH)
        nm.createNotificationChannel(channel)

        val intent = installIntent() ?: return
        val pi = PendingIntent.getActivity(
            ctx, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Update available — tap to install")
            .setContentText("Bybit Trader v$version is ready. Tap to install (Android requires one tap to confirm — it cannot self-install).")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ID, notification)
    }
}
