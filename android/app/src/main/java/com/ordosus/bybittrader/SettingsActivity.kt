package com.ordosus.bybittrader

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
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
 *   <filesDir>/telegram_phone.txt      (Telegram login phone number)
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
        val etTgPhone = findViewById<EditText>(R.id.et_telegram_phone)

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
        val phoneFile = File(filesDir, TelegramWatcher.PHONE_FILE)
        if (phoneFile.exists()) etTgPhone.setText(phoneFile.readText().trim())

        findViewById<Button>(R.id.btn_save).setOnClickListener {
            val key = etKey.text.toString().trim()
            val secret = etSecret.text.toString().trim()
            val agent = etAgent.text.toString().trim()
            val tgPhone = etTgPhone.text.toString().trim()

            // Write the Telegram phone number first (optional on its own).
            if (tgPhone.isNotEmpty()) {
                File(filesDir, TelegramWatcher.PHONE_FILE).writeText(tgPhone)
            }

            if (key.isEmpty() || secret.isEmpty()) {
                Toast.makeText(this, R.string.msg_need_key_secret, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            // Write credentials to the private files dir.
            val credJson = JSONObject().put("api_key", key).put("api_secret", secret)
            File(filesDir, "bybit_credentials.json").writeText(credJson.toString())

            // Write LAN agent secret (only if the field was filled).
            if (agent.isNotEmpty()) {
                File(filesDir, "agent_secret.txt").writeText(agent)
            }

            Toast.makeText(this, R.string.msg_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
