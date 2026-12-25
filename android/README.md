# Bybit Trader — Android app

Kotlin, classic Views/XML (no Compose), one `:app` module. `minSdk 26`
(Android 8+) — covers the Tecno Spark 5 Pro (Android 10). Package:
`com.ordosus.bybittrader`.

The phone runs the **full trading stack natively**: a Kotlin port of
`auto_trader.py` (DCA limits, TP ladder, fee-adjusted break-even — see
`TradingEngine.kt` / `EngineController.kt`) plus a standalone Telegram
channel watcher via TDLib (`TelegramWatcher.kt`, prebuilt AAR). It is a
self-contained background agent; the PC supervisor reaches it over the LAN
for status and engine control.

## Components

| File | Role |
|---|---|
| `BybitClient.kt` | Bybit V5 REST client. Mirrors the protocol of `src/bybit/bybit.py` (pybit against `https://api.bybit.com`): HMAC-SHA256 over `timestamp + api_key + "&" + query + body`, headers `X-bapi-timestamp/apikey/signature`. Methods: wallet balance, positions, ticker price, trading-stop (SL/TP), order create (market/limit, reduceOnly), cancel. |
| `MainActivity.kt` + layout | Dark dashboard: balance, open positions (symbol/side/qty/entry/PnL), engine status, last-updated. Buttons: Refresh, Start/Stop engine, Settings (top-right menu). Polls every **60 s while visible, 300 s while paused**. |
| `UpdateManager.kt` | REMOVED 2026-12-25 (user decision): the in-app update machinery (manifest check / download / verify / tap-install) was stripped — the app never talks to GitHub anymore. Builds are installed manually via ADB; see "Installing on the phone". |
| `LanAgent.kt` | Raw `ServerSocket` HTTP server on **port 18501**. `POST /command` with header `X-Agent-Secret` (compared to `<filesDir>/agent_secret.txt`), JSON body `{"action": ...}`. Actions: `ping`, `status` / `engine_status` (wallet/positions/engine), `app_version` (installed version), `start_engine` / `stop_engine` / `restart_engine`, `signal` (PC watcher can forward raw channel posts), order/diagnostic/position actions (`place_order`, `cancel_order`, `orders`, `set_stop`, `adopt_positions`, `watcher_status`, `watcher_probe`, `engine_diag`, `set_channel_invite`). The old `update` / `update_now` actions were removed 2026-12-25. JSON responses. |
| `NotificationService.kt` | Foreground service (persistent low-priority notification) keeping LanAgent + the Telegram watcher alive when the screen is off. `START_STICKY`. |
| `BootReceiver.kt` | Restarts the service on `BOOT_COMPLETED`. |
| `SettingsActivity.kt` | Credentials setup screen (see below). |
| `TelegramWatcher.kt` + `TelegramAuthActivity.kt` + `SignalParser.kt` | Standalone Telegram watcher (TDLib via `io.github.tdlib-android` AAR). One-time interactive login (phone number + confirmation code) from the dashboard menu; session persists in `filesDir/tdlib`. Channel posts are parsed and fed to the engine while it runs. |
| `.github/workflows/build-android.yml` | On push to `main`: JDK 17, pins a debug signing keystore (generated + committed once, `[skip ci]` — all builds share ONE signature so updates install over an existing app), regenerates the Gradle wrapper if missing, `./gradlew assembleDebug`, reads `update/manifest.json`, creates/updates release `v<version>` with the APK and **auto-commits the manifest sha256** (`[skip ci]`). `permissions: contents: write`. |

## Installing on the phone (manual, via ADB)

New builds are installed **manually over ADB** (user decision 2026-12-25).
The app contains no update machinery at all: `UpdateManager.kt`, the
`update`/`update_now` LAN actions, the `REQUEST_INSTALL_PACKAGES`
permission and the FileProvider were all removed.

1. Build: CI (`.github/workflows/build-android.yml`) builds the APK on every
   push to `main` and publishes it as release `v<manifest version>`, asset
   `bybit-mobile-trader.apk`. The release is only an APK bucket for PC
   download — nothing on the phone consumes it.
2. Download on the PC (public repo, no login):
   `https://github.com/Ordosus/bybit-mobile-trader/releases/download/v<version>/bybit-mobile-trader.apk`
3. Install over ADB (phone: Tecno Spark 5 Pro, Wi-Fi adb
   `192.168.0.101:5555`; after a phone reboot re-plug USB once, then
   `adb -s 0568733077000223 tcpip 5555` + `adb connect 192.168.0.101:5555`):
   `platform-tools\adb.exe install -r bybit-mobile-trader.apk`
   `-r` replaces the existing install and KEEPS app data (Bybit keys, LAN
   secret, TDLib session, trader state) because every build shares the
   pinned keystore signature. `adb uninstall` would wipe all of it.
4. Open the app → top-right menu **Settings** → paste the Bybit API key and
   secret (and the LAN agent secret — any random string, shared with the PC;
   optionally the Telegram phone number for login) → Save.
5. One-time Telegram login: menu → **Telegram login / status** → enter the
   phone number (pre-filled from Settings if set there), confirm the code
   Telegram sends. The session persists across restarts; the watcher needs
   no further interaction.

### First run: credentials (IMPORTANT — no hardcoded keys, anywhere)

`adb push` into `/data/data/com.ordosus.bybittrader/files/` is impossible
without root. Instead, use the in-app **Settings** screen (top-right ⋮ menu
on the dashboard): it has four fields — API key, API secret, agent secret,
Telegram phone number — and writes them to the app's private files dir:

- `<filesDir>/bybit_credentials.json` → `{"api_key": "...", "api_secret": "..."}`
- `<filesDir>/agent_secret.txt` → shared secret for the LAN agent

These files are private to the app (mode 0600, not world-readable, not backed
up — `allowBackup="false"`). **Never** commit them, never paste keys into any
source file, log line, or manifest.

## The LAN agent (PC → phone control)

The phone listens on Wi-Fi port **18501**. From the PC (e.g. the supervisor
or a helper script):

```powershell
.\send-command.ps1 -PhoneIp <phone-ip> -Action status   # or: ping / engine_status / ...
```

Actions: `ping` (liveness), `status` / `engine_status` (JSON wallet/positions/engine),
`app_version` (installed version), `start_engine` / `stop_engine` /
`restart_engine`, `signal` (PC watcher can forward raw channel posts), plus
the order/diagnostic/position actions (`place_order`, `cancel_order`,
`orders`, `set_stop`, `adopt_positions`, `watcher_status`, `watcher_probe`,
`engine_diag`, `set_channel_invite`). The old `update` / `update_now`
actions were removed 2026-12-25 (updates are manual via ADB).
Wrong/missing secret → `{"ok": false}`. The agent runs inside a foreground
service, so it survives screen-off, and `BootReceiver` brings it back after
reboot.

Find the phone's Wi-Fi IP: Settings → Wi-Fi → network details, or
`adb shell ip addr show wlan0`.

### Signing & delivery

- `update/manifest.json` is just the **version registry** (user decision
  2026-12-25): the phone no longer reads it — installs are manual via ADB.
  CI tags release `v<components.android_app.version>` with the built APK
  (APK bucket for PC download) and auto-commits its SHA-256 (`[skip ci]`)
  for download verification.
- All CI builds are signed with ONE pinned debug keystore
  (`android/debug.keystore`, committed once by CI): `adb install -r` over an
  existing install requires identical signatures, and an uninstall would
  wipe the TDLib session, agent secret and trader state.
- The Gradle wrapper JAR is not committed (this dev PC has no Gradle/SDK);
  the Actions workflow runs `gradle wrapper --gradle-version 8.7` when
  `gradlew` is missing. To build locally on a machine that has Gradle, run
  `gradle wrapper` once inside `android/` first.
- Releases v9–v17 were deleted by the user (2026-12-25); v8 is the last
  pre-strip release. `trigger-update.ps1` / `update-phone.ps1` are RETIRED
  (banners added to both).

## Battery notes

- Dashboard polling: 60 s visible, 300 s when the screen is off/paused —
  roughly 1/5 the radio wakeups while idle.
- The foreground service holds only a socket accept (idle, no CPU) + the
  TDLib Telegram connection (push-based, no polling); nothing in the app
  talks to GitHub at all (updates are manual via ADB).
- The notification is `IMPORTANCE_LOW`, non-heads-up, ongoing.
- The local engine loop ticks every 30 s and only does work while you
  explicitly press **Start engine**.

## Build

No Android SDK is installed on the dev PC; the project is built by
`.github/workflows/build-android.yml` or on any machine with JDK 17 +
Android SDK (set `ANDROID_HOME`, then `./gradlew assembleDebug` inside
`android/` after generating the wrapper with `gradle wrapper`).
