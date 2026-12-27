# Bybit Trader — Android app

Kotlin + classic Views/XML (no Compose), one `:app` module, plus an
embedded Python 3.12 runtime (Chaquopy) carrying the Telethon Telegram
watcher. `minSdk 26` (Android 8+) — covers the Tecno Spark 5 Pro
(Android 10, arm64). Package: `com.ordosus.bybittrader`.

The phone runs the **full trading stack natively**: a Kotlin port of
`auto_trader.py` (DCA limits, TP ladder, fee-adjusted break-even — see
`TradingEngine.kt` / `EngineController.kt`) plus a standalone Telegram
channel watcher — **Telethon on Chaquopy** since v22 (`TelegramWatcher.kt`
+ `app/src/main/python/tgwatch.py`; TDLib was removed: fresh TDLib sessions
could never materialize the private signals channel, proven across v13–v21).
It is a self-contained background agent; the PC supervisor reaches it over
the LAN for status and engine control.

## Components

| File | Role |
|---|---|
| `BybitClient.kt` | Bybit V5 REST client. Mirrors the protocol of `src/bybit/bybit.py` (pybit against `https://api.bybit.com`): HMAC-SHA256 over `timestamp + api_key + "&" + query + body`, headers `X-bapi-timestamp/apikey/signature`. Methods: wallet balance, positions, ticker price, trading-stop (SL/TP), order create (market/limit, reduceOnly), cancel. |
| `MainActivity.kt` + layout | Dark dashboard: wallet balance, **Telegram watcher connection state**, open positions (symbol/side/qty/TPs/realized/unrealized PnL), **overall PnL of the open positions**, engine status, last-updated. Buttons: Refresh, Start/Stop engine, Settings (top-right menu). Polls every **60 s while visible, 300 s while paused**. |
| `UpdateManager.kt` | REMOVED 2026-12-25 (user decision): the in-app update machinery (manifest check / download / verify / tap-install) was stripped — the app never talks to GitHub anymore. Builds are installed manually via ADB; see "Installing on the phone". |
| `LanAgent.kt` | Raw `ServerSocket` HTTP server on **port 18501**. `POST /command` with header `X-Agent-Secret` (compared to `<filesDir>/agent_secret.txt`), JSON body `{"action": ...}`. Actions: `ping`, `status` / `engine_status` (wallet/positions/engine), `app_version` (installed version), `start_engine` / `stop_engine` / `restart_engine`, `signal` (PC watcher can forward raw channel posts), order/diagnostic/position actions (`place_order`, `cancel_order`, `orders`, `set_stop`, `adopt_positions`, `watcher_status`, `watcher_probe`, `engine_diag`, `set_channel_invite`). The old `update` / `update_now` actions were removed 2026-12-25. JSON responses. |
| `NotificationService.kt` | Foreground service (persistent low-priority notification) keeping LanAgent + the Telegram watcher alive when the screen is off. `START_STICKY`. |
| `BootReceiver.kt` | Restarts the service on `BOOT_COMPLETED`. |
| `SettingsActivity.kt` | Credentials setup screen (see below). |
| `TelegramWatcher.kt` + `TelegramAuthActivity.kt` + `SignalParser.kt` + `app/src/main/python/tgwatch.py` | Standalone Telegram watcher — **Telethon on Chaquopy** (v22+). Python owns the session, login flow and channel transport (the saved invite link resolves the private channel server-side -- a bare channel id is a cache-only lookup in Telethon); Kotlin keeps parsing (SignalParser), baseline dedupe, `channel_log.jsonl` / `telegram_state.json` and engine routing — the watcher's public API is unchanged, so the auth screen / service / LAN agent needed no edits. Interactive login (phone number + confirmation code; the saved number is pre-filled from `filesDir/telegram_phone.txt` and submitted manually) from the dashboard menu; the Telethon session persists in `filesDir/tg_session.session`. Channel posts are parsed and fed to the engine while it runs. |

## Installing on the phone (manual, via ADB)

New builds are installed **manually over ADB** (user decision 2026-12-25).
The app contains no update machinery at all: `UpdateManager.kt`, the
`update`/`update_now` LAN actions, the `REQUEST_INSTALL_PACKAGES`
permission and the FileProvider were all removed.

1. Build: CI (`.github/workflows/build-android.yml`) builds the APK on every
   push to `main` and publishes it as release `v<manifest version>`, asset
   `bybit-mobile-trader.apk`. The release is only an APK bucket for PC
   download — nothing on the phone consumes it.
2. Download the asset from the release page (or
   `https://github.com/Ordosus/bybit-mobile-trader/releases/download/v<N>/bybit-mobile-trader.apk`)
   to the PC and verify its SHA-256 against `update/manifest.json`.
3. Install over the existing app (USB or wireless ADB):

   ```
   adb connect 192.168.0.101:555      # wireless; or plug USB once after a reboot
   adb -s 0568733077000223 install -r bybit-mobile-trader.apk
   ```

   `-r` (reinstall) keeps old app data — agent secret, Bybit keys, channel
   invite, Telegram session, trader state — because every build shares the
   pinned debug signature. Do NOT uninstall first: that wipes the session
   and all settings. (After a phone reboot: re-plug USB once, then
   `adb -s <serial> tcpip 5555` and reconnect.)
4. First install only (no app on the phone yet):
   `adb install bybit-mobile-trader.apk` — then enter the Bybit API key +
   secret, the LAN agent secret and (optionally) the channel invite link in
   Settings, and complete the one-time Telegram login.
5. One-time Telegram login: menu → **Telegram login / status** → enter the
   phone number → submit → enter the code Telegram sends (2FA password if
   the account has one). The number is persisted and pre-filled on the auth
   screen on later starts (submitted manually each time). Note: v22+ runs
   Telethon, so the first v22 install needs the login code re-entered once
   — the old TDLib session is not reusable.
6. Start the engine from the dashboard (or the PC via LAN `start_engine`).
   The watcher runs independently in the foreground service.

## Credentials

Stored only in the app's private files dir (`/data/data/com.ordosus.bybittrader/files/`):

- `agent_secret.txt` — LAN agent secret (set in Settings).
- `bybit_credentials.json` — `{"api_key": "...", "api_secret": "..."}` (set in Settings).
- `channel_invite.txt` — channel invite link (set in Settings; optional).
- `telegram_phone.txt` — the login phone number submitted at auth (written by the app).
- `tg_session.session` — the Telethon Telegram session (written by the app; replaces the old `tdlib/` dir).

**Never** commit these to the repo. The API key/secret pair trades with
full account access; the LAN secret gates order-placement commands.

## First-run checklist

1. Install (above) → Settings → enter Bybit key + secret + LAN secret
   (+ channel invite link if desired) → Save.
2. Menu → Telegram login / status → phone number → code from Telegram
   (→ 2FA password if enabled). Wait for "Connected".
3. Start engine (dashboard button or LAN `start_engine`).
4. Verify from the PC: `send-command.ps1 -Action engine_status` (or
   `status`) should return wallet balance + positions;
   `watcher_status` / `watcher_probe` should report the Telethon watcher
   READY with the channel resolved.

## Security notes

- Credentials live only in the app's private dir; nothing is hardcoded or
  committed. The LAN agent compares the secret in **constant time**.
- The LAN agent is for the trusted home LAN; it is not exposed to the
  internet (no port forwarding required — the PC reaches the phone directly).
- Uninstalling the app wipes the session and all settings — but note the
  pinned keystore means updates install over the existing app WITHOUT
  uninstalling, so data survives every update.

## Battery notes

- Dashboard polling: 60 s visible, 300 s when the screen is off/paused —
  roughly 1/5 the radio wakeups while idle.
- The foreground service holds only a socket accept (idle, no CPU) + the
  Telethon Telegram connection (persistent connection + a 60 s channel
  scan); nothing in the app talks to GitHub at all (updates are manual via
  ADB).
- The notification is `IMPORTANCE_LOW`, non-heads-up, ongoing.
- The local engine loop ticks every 15 s and only does work while you
  explicitly press **Start engine**.

## Build

No Android SDK is installed on the dev PC; the project is built by
`.github/workflows/build-android.yml` or on any machine with JDK 17 +
Android SDK (set `ANDROID_HOME`, then `./gradlew assembleDebug` inside
`android/` after generating the wrapper with `gradle wrapper`). Since v22
the build also uses Chaquopy (embedded Python 3.12): telethon and its
pure-Python dependencies (pyaes, pyasn1, rsa) are **vendored as source**
under `app/src/main/python/` (Chaquopy's package repo has no pyaes), so
the build needs no pip index — CI still pins Python 3.12 via
`setup-python` because Chaquopy itself needs a matching interpreter.