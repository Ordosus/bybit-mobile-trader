package com.ordosus.bybittrader

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ordosus.bybittrader.TelegramWatcher.AuthState

/**
 * Classic Views screen for logging the phone into Telegram (TDLib auth).
 *
 * Launched from inside the app (same pattern as SettingsActivity — the parent
 * wires the menu entry later). Uses the shared TelegramWatcher instance so it
 * never opens a second TDLib client on the same database.
 *
 * The Submit button routes by current auth state:
 *   AWAITING_PHONE    -> submitPhoneNumber (phone field)
 *   AWAITING_CODE     -> submitCode (code field)
 *   AWAITING_PASSWORD -> submitPassword (2FA password field)
 */
class TelegramAuthActivity : AppCompatActivity() {

    private lateinit var watcher: TelegramWatcher
    private lateinit var tvStatus: TextView
    private lateinit var tvInfo: TextView
    private lateinit var etPhone: EditText
    private lateinit var etCode: EditText
    private lateinit var etPassword: EditText
    private lateinit var btnSubmit: Button

    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            renderState()
            handler.postDelayed(this, 700L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_telegram_auth)

        tvStatus = findViewById(R.id.tv_status)
        tvInfo = findViewById(R.id.tv_info)
        etPhone = findViewById(R.id.et_phone)
        etCode = findViewById(R.id.et_code)
        etPassword = findViewById(R.id.et_password)
        btnSubmit = findViewById(R.id.btn_submit)

        // Pre-fill from the number persisted at the last auth (empty on first run).
        etPhone.setText(TelegramWatcher.savedPhone(this) ?: "")

        watcher = TelegramWatcher.get(this)
        if (!watcher.isRunning) {
            watcher.start()
        }

        btnSubmit.setOnClickListener {
            when (watcher.authState) {
                AuthState.AWAITING_PHONE -> {
                    val phone = etPhone.text.toString().trim()
                    if (phone.isEmpty()) {
                        Toast.makeText(this, "Enter the phone number", Toast.LENGTH_SHORT).show()
                    } else {
                        // Persist for the watcher's auto-submit on next start
                        // (the Settings screen no longer carries this field --
                        // the auth screen is its single home now).
                        TelegramWatcher.savePhone(this, phone)
                        watcher.submitPhoneNumber(phone)
                    }
                }
                AuthState.AWAITING_CODE -> {
                    val code = etCode.text.toString().trim()
                    if (code.isEmpty()) {
                        Toast.makeText(this, "Enter the login code", Toast.LENGTH_SHORT).show()
                    } else {
                        watcher.submitCode(code)
                    }
                }
                AuthState.AWAITING_PASSWORD -> {
                    val pw = etPassword.text.toString()
                    if (pw.isEmpty()) {
                        Toast.makeText(this, "Enter the 2FA password", Toast.LENGTH_SHORT).show()
                    } else {
                        watcher.submitPassword(pw)
                    }
                }
                AuthState.READY -> {
                    Toast.makeText(this, "Already connected", Toast.LENGTH_SHORT).show()
                }
                else -> {
                    Toast.makeText(this, "Not ready yet (${watcher.authState})", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // Draw once, then keep redrawing so the field follows the auth state
        // (phone -> code -> 2FA password). Without this the screen never
        // updates after the phone number is submitted.
        renderState()
        handler.postDelayed(refresh, 700L)
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        super.onDestroy()
    }

    /** Refresh status/error text and show only the input field the state needs. */
    private fun renderState() {
        tvStatus.text = when (watcher.authState) {
            AuthState.NOT_STARTED -> "Connecting…"
            AuthState.AWAITING_PHONE -> "Waiting — code will be sent to ${etPhone.text}"
            AuthState.AWAITING_CODE -> "Enter the login code from Telegram"
            AuthState.AWAITING_PASSWORD -> "2FA password needed"
            AuthState.READY -> "Connected — watching the signals channel"
            AuthState.CLOSED -> "Connection closed"
            AuthState.ERROR -> "Error"
        }
        tvInfo.text = watcher.lastError ?: ""

        etPhone.visibility = if (watcher.authState == AuthState.AWAITING_PHONE) View.VISIBLE else View.GONE
        etCode.visibility = if (watcher.authState == AuthState.AWAITING_CODE) View.VISIBLE else View.GONE
        etPassword.visibility = if (watcher.authState == AuthState.AWAITING_PASSWORD) View.VISIBLE else View.GONE
    }
}