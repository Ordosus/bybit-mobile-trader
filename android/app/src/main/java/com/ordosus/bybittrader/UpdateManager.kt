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
 *     (a) android_app component — downloads the release asset named after the
 *         manifest artifact ("android/bybit-mobile-trader.apk" -> asset
 *         "bybit-mobile-trader.apk") via the direct releases/download URL (no
 *         api.github.com lookup -- it is rate-limited per IP and a 403 there
 *         silently killed updates), into <filesDir>/updates/, verifies
 *         SHA-256 when provided, and shows live download progress (ongoing
 *         notification progress bar + state readable via LAN app_version).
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
        const val REPO_DL = "https://github.com/Ordosus/bybit-mobile-trader/releases/download"
        private const val PREFS = "update"
        private const val KEY_PENDING_APK = "pending_apk_path"
        private const val KEY_PENDING_VERSION = "pending_apk_version"
        private const val CHANNEL_ID = "update_channel"
        private const val NOTIF_ID = 1001
        private const val NOTIF_ID_PROGRESS = 1002
    }

    private val prefs by lazy { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    // Update-process state (user request 2026-12-24: the PC must be able to
    // see and control the update end-to-end). Volatile: written from the
    // update thread, read from LAN-agent / UI threads.
    @Volatile private var state = "idle" // idle|checking|downloading|verifying|ready|up-to-date|error
    @Volatile private var downloadPercent = 0
    @Volatile private var lastError = ""

    // Re-entrancy guard (v13): the 60-s UI refresh used to launch another
    // pollNow() while the first download was still running -- two threads
    // writing the same target file corrupted it, SHA-verify failed, the file
    // was deleted, and the cycle repeated forever (the reported "update
    // download loop"). One check/download at a time, ever.
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    fun updateState(): String = state
    fun downloadPercent(): Int = downloadPercent

    /** Snapshot for the LAN `app_version` action: installed version + the
     *  live state of the update process (so the PC supervisor can drive it). */
    fun statusJson(): JSONObject {
        val o = JSONObject()
        o.put("version_name", installedVersionName())
        o.put("version_code", installedVersionCode())
        o.put("update_pending", updatePending())
        o.put("pending_version", prefs.getInt(KEY_PENDING_VERSION, 0))
        o.put("download_percent", downloadPercent)
        o.put("state", state)
        o.put("last_error", lastError)
        o.put("ts", System.currentTimeMillis())
        return o
    }

    private fun installedVersionName(): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" }

    /** One manifest check + download-if-newer (supervisor signal or Refresh tap).
     *  Failures are recorded in `lastError`/`state` instead of being swallowed
     *  silently -- the LAN `app_version` action exposes them to the PC. */
    fun pollNow() {
        // One update check at a time (see `busy`).
        if (!busy.compareAndSet(false, true)) return
        state = "checking"
        lastError = ""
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
                state = "up-to-date"
            }
            // Engine source refresh (cheap, informational):
            val engine = manifest.optJSONObject("components")?.optJSONObject("trader_engine")
            if (engine != null) fetchPaths(engine)
        } catch (e: Exception) {
            lastError = (e.message ?: "unknown").take(200)
            state = "error"
        } finally {
            busy.set(false)
        }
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

    /** Intent that opens the system installer for the pending APK (user confirms).
     *  v13 hardening for the reported "tap does nothing": Android 10+ silently
     *  refuses APK installs from apps without the per-app "install unknown
     *  apps" permission -- on HiOS that looked exactly like a dead tap. When
     *  the permission is missing we open the system's unknown-sources settings
     *  page instead; the user enables it there and taps the banner again to
     *  install. getUriForFile failures are recorded instead of thrown. */
    fun installIntent(): Intent? {
        val apk = pendingApk() ?: return null
        if (android.os.Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            val settings = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .putExtra(android.provider.Settings.EXTRA_UNKNOWN_SOURCES_PACKAGE_NAME, ctx.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            lastError = "unknown-sources permission missing -- opening settings"
            return settings
        }
        val uri: Uri = try {
            FileProvider.getUriForFile(ctx, "com.ordosus.bybittrader.fileprovider", apk)
        } catch (e: Exception) {
            lastError = "FileProvider URI failed: ${(e.message ?: "unknown").take(160)}"
            return null
        }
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

    /** Download with byte-level progress. trackProgress=false for the small
     *  engine-source mirrors (fetchPaths) so they don't clobber the APK
     *  progress shown to the user. */
    private fun download(url: String, outFile: File, trackProgress: Boolean = true): Long {
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 120_000
        // HttpURLConnection follows redirects by default (no property assignment
        // needed; followRedirects is an OkHttp-style name).
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw java.io.IOException("HTTP $code for $url")
        }
        val totalLen = conn.contentLengthLong
        var read = 0L
        var lastReported = -10
        val buf = ByteArray(64 * 1024)
        outFile.outputStream().use { out ->
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    read += n
                    if (trackProgress && totalLen > 0) {
                        val pct = (read * 100 / totalLen).toInt()
                        downloadPercent = pct
                        if (pct >= lastReported + 5 || pct == 100) {
                            lastReported = pct
                            postProgressNotification(pct)
                        }
                    }
                }
            }
        }
        conn.disconnect()
        return read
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
     * Download the release APK for v<version> and record it as pending.
     * The download URL is built DIRECTLY from the manifest artifact name
     * (releases/download/v<N>/<asset> -- GitHub redirects to the asset and
     * HttpURLConnection follows it). The old code looked the asset up via
     * api.github.com, which is anonymous-rate-limited per IP -- the phone
     * shares the router's public IP with this PC, and a 403 there silently
     * killed updates (user report 2026-12-24). Errors now land in
     * lastError/state instead of vanishing.
     */
    private fun fetchAndroidApp(manifest: JSONObject, version: Int) {
        val comp = manifest.getJSONObject("components").getJSONObject("android_app")
        val artifactName = comp.optString("artifact", "android/bybit-mobile-trader.apk").substringAfterLast('/')
        val expectedSha = comp.optString("sha256", "")

        // Already downloaded + verified for this exact version? Go straight
        // to "ready" -- do NOT re-download. The old flow re-downloaded the
        // whole 90 MB APK on every 60-s UI refresh while an update was
        // pending, which is the reported "update download loop".
        val pendingPath = prefs.getString(KEY_PENDING_APK, null)
        val pendingVersion = prefs.getInt(KEY_PENDING_VERSION, 0)
        val pendingFile = pendingPath?.let { File(it) }
        if (pendingPath != null && pendingVersion == version &&
            pendingFile != null && pendingFile.exists() && pendingFile.length() > 0L) {
            if (expectedSha.isEmpty() || sha256(pendingFile).equals(expectedSha, ignoreCase = true)) {
                prefs.edit()
                    .putString(KEY_PENDING_APK, pendingFile.absolutePath)
                    .putInt(KEY_PENDING_VERSION, version)
                    .commit()
                dismissProgressNotification()
                postUpdateNotification(version, pendingFile.name)
                state = "ready"
                downloadPercent = 100
                lastError = ""
                return
            }
            // Stored file does not match the manifest hash: re-download fresh.
            prefs.edit().remove(KEY_PENDING_APK).remove(KEY_PENDING_VERSION).commit()
        }

        val url = "$REPO_DL/v$version/$artifactName"
        val dir = File(ctx.filesDir, "updates").apply { mkdirs() }
        val target = File(dir, "$artifactName-$version.apk")
        state = "downloading"
        downloadPercent = 0
        try {
            download(url, target)
        } catch (e: Exception) {
            target.delete()
            lastError = "download failed: ${(e.message ?: "unknown").take(160)}"
            state = "error"
            return
        }

        state = "verifying"
        if (expectedSha.isNotEmpty()) {
            val actual = sha256(target)
            if (!actual.equals(expectedSha, ignoreCase = true)) {
                target.delete()
                lastError = "sha256 mismatch -- download corrupted or tampered; discarded"
                state = "error"
                return
            }
        }

        // Record the pending APK together with its version: updatePending()
        // compares it against the RUNNING app's versionCode, which is what
        // keeps the banner from sticking after the update is installed.
        prefs.edit()
            .putString(KEY_PENDING_APK, target.absolutePath)
            .putInt(KEY_PENDING_VERSION, version)
            .commit()
        state = "ready"
        downloadPercent = 100
        dismissProgressNotification()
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
                try { download(url, f, trackProgress = false) } catch (_: Exception) { }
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

    /** Live download progress (user request 2026-12-24): an ongoing
     *  notification with a real progress bar, updated every ~5%. Replaced by
     *  the tap-to-install notification when the download finishes. */
    private fun postProgressNotification(pct: Int) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_HIGH)
        nm.createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Updating Bybit Trader")
            .setContentText("Downloading update... $pct%")
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(false)
            .build()
        nm.notify(NOTIF_ID_PROGRESS, notification)
    }

    private fun dismissProgressNotification() {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID_PROGRESS)
    }
}
