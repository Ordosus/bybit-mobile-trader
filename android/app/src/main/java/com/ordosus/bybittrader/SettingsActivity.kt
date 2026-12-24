package com.ordosus.bybittrader

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.File

/**
 * Settings screen — the only place credentials live on the phone.
 *
 * adb push into /data/data/<pkg>/files/ is impossible without root, so the
 * user pastes values here instead. They are written to the app's private
 * files dir:
 *   <filesDir>/bybit_credentials.json  {"api_key": "...", "api_secret": "..."}
 *   <filesDir>/agent_secret.txt        (LAN agent shared secret)
 *
 * The Telegram login phone number is NOT edited here: it lives on the
 * Telegram auth screen (the single place it is used); submitting it there
 * persists it to <filesDir>/telegram_phone.txt for the watcher's
 * auto-submit default (user decision 2026-12-23 -- the Settings copy was
 * a meaningless duplication).
 *
 * NEVER hardcode these values in source, logs, or any committed file.
 */
class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val etKey = findViewById<EditText>(R.id.et_api_key)
        val etSecret = findViewById<EditText>(R.id.et_api_secret)
        val etAgent = findViewById<EditText>(R.id.et_agent_secret)
        val etInvite = findViewById<EditText>(R.id.et_channel_invite)

        // Pre-fill existing values (if any) so the user can edit one field.
        val credFile = File(filesDir, "bybit_credentials.json")
        if (credFile.exists()) {
            try {
                val obj = JSONObject(credFile.readText())
                etKey.setText(obj.optString("api_key"))
                etSecret.setText(obj.optString("api_secret"))
            } catch (_: Exception) { }
        }
        val agentFile = File(filesDir, "agent_secret.txt")
        if (agentFile.exists()) etAgent.setText(agentFile.readText().trim())
        val inviteFile = File(filesDir, "channel_invite.txt")
        if (inviteFile.exists()) etInvite.setText(inviteFile.readText().trim())

        // Version display (user request 2026-12-24): versionName + versionCode
        // from the package manager -- versionCode is manifest-driven
        // (build.gradle), so this always shows what is REALLY installed.
        val tvVersion = findViewById<TextView>(R.id.tv_version)
        val pkg = try { packageManager.getPackageInfo(packageName, 0) } catch (_: Exception) { null }
        if (pkg != null) {
            tvVersion.text = getString(R.string.version_fmt, pkg.versionName ?: "?", pkg.versionCode.toInt())
        } else {
            tvVersion.text = getString(R.string.version_fmt, "?", 0)
        }

        findViewById<Button>(R.id.btn_save).setOnClickListener {
            val key = etKey.text.toString().trim()
            val secret = etSecret.text.toString().trim()
            val agent = etAgent.text.toString().trim()
            val invite = etInvite.text.toString().trim()

            if (key.isEmpty() || secret.isEmpty()) {
                // v14: the invite link is independent of the Bybit credentials --
                // allow saving it alone (the watcher needs it after a fresh
                // install wiped the TDLib channel cache).
                if (invite.isNotEmpty()) {
                    File(filesDir, "channel_invite.txt").writeText(invite)
                    Toast.makeText(this, R.string.msg_saved, Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    Toast.makeText(this, R.string.msg_need_key_secret, Toast.LENGTH_LONG).show()
                }
                return@setOnClickListener
            }

            // Write credentials to the private files dir.
            val credJson = JSONObject().put("api_key", key).put("api_secret", secret)
            File(filesDir, "bybit_credentials.json").writeText(credJson.toString())

            // Write LAN agent secret (only if the field was filled).
            if (agent.isNotEmpty()) {
                File(filesDir, "agent_secret.txt").writeText(agent)
            }
            // Write the channel invite link (only if the field was filled).
            if (invite.isNotEmpty()) {
                File(filesDir, "channel_invite.txt").writeText(invite)
            }

            Toast.makeText(this, R.string.msg_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
