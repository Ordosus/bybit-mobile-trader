# Bybit Trader — Android app

Kotlin, classic Views/XML (no Compose), one `:app` module. `minSdk 26`
(Android 8+) — covers the Tecno Spark 5 Pro (Android 10). Package:
`com.ordosus.bybittrader`.

The phone runs the **full trading stack natively**: a Kotlin port of
`auto_trader.py` (DCA limits, TP ladder, fee-adjusted break-even — see
`TradingEngine.kt` / `EngineController.kt`) plus a standalone Telegram
channel watcher via TDLib (`TelegramWatcher.kt`, prebuilt AAR). It is a
self-contained background agent; the PC supervisor reaches it over the LAN
for updates, status and engine control.

## Components

| File | Role |
|---|---|
| `BybitClient.kt` | Bybit V5 REST client. Mirrors the protocol of `src/bybit/bybit.py` (pybit against `https://api.bybit.com`): HMAC-SHA256 over `timestamp + api_key + "&" + query + body`, headers `X-bapi-timestamp/apikey/signature`. Methods: wallet balance, positions, ticker price, trading-stop (SL/TP), order create (market/limit, reduceOnly), cancel. |
| `MainActivity.kt` + layout | Dark dashboard: balance, open positions (symbol/side/qty/entry/PnL), engine status, last-updated. Buttons: Refresh, Start/Stop engine, Settings (top-right menu). Polls every **60 s while visible, 300 s while paused**. Red "Update available — tap to install" banner when an update APK is waiting. |
| `UpdateManager.kt` | Runs ONE manifest check **on demand only** — when the supervisor sends the LAN `update` signal or the user taps Refresh (no autonomous polling). Newer `android_app` version → resolves the GitHub release `v<version>`, downloads the APK, verifies SHA-256 (CI auto-fills it into the manifest), saves to `<filesDir>/updates/`, posts a notification + shows the banner. |
| `LanAgent.kt` | Raw `ServerSocket` HTTP server on **port 18501**. `POST /command` with header `X-Agent-Secret` (compared to `<filesDir>/agent_secret.txt`), JSON body `{"action": ...}`. Actions: `ping`, `status` / `engine_status` (wallet/positions/engine), `update` (alias `update_now` — the supervisor's custom update signal), `start_engine`, `stop_engine`, `restart_engine`, `signal` (PC watcher can forward raw channel posts). JSON responses. |
| `NotificationService.kt` | Foreground service (persistent low-priority notification) keeping LanAgent + the Telegram watcher alive when the screen is off. `START_STICKY`. |
| `BootReceiver.kt` | Restarts the service on `BOOT_COMPLETED`. |
| `SettingsActivity.kt` | Credentials setup screen (see below). |
| `TelegramWatcher.kt` + `TelegramAuthActivity.kt` + `SignalParser.kt` | Standalone Telegram watcher (TDLib via `io.github.tdlib-android` AAR). One-time interactive login (phone number + confirmation code) from the dashboard menu; session persists in `filesDir/tdlib`. Channel posts are parsed and fed to the engine while it runs. |
| `.github/workflows/build-android.yml` | On push to `main`: JDK 17, pins a debug signing keystore (generated + committed once, `[skip ci]` — all builds share ONE signature so updates install over an existing app), regenerates the Gradle wrapper if missing, `./gradlew assembleDebug`, reads `update/manifest.json`, creates/updates release `v<version>` with the APK and **auto-commits the manifest sha256** (`[skip ci]`). `permissions: contents: write`. |

## Installing on the phone

1. First, the APK must be built. GitHub Actions builds it on every push to
   `main` (`.github/workflows/build-android.yml` → release
   `v<manifest version>`, asset `app-debug.apk`). The repo is **public**, so
   the phone's browser can download the release without any login:
   `https://github.com/Ordosus/bybit-mobile-trader/releases`
2. Install on the phone:
   - Settings → Security → **"Install unknown apps"** → allow your browser
     (or file manager), then tap the downloaded APK once.
   - Or: `adb install app-debug.apk` from a PC with adb.
3. Open the app → top-right menu **Settings** → paste the Bybit API key and
   secret (and the LAN agent secret — any random string, shared with the PC;
   optionally the Telegram phone number for login) → Save.
4. One-time Telegram login: menu → **Telegram login / status** → enter the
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
.\send-command.ps1 -PhoneIp <phone-ip> -Action update   # or: status / ping / ...
```

Actions: `ping` (liveness), `status` / `engine_status` (JSON wallet/positions/engine),
`update` (alias `update_now`) — the supervisor's custom update signal: one
manifest check + APK download if newer, `start_engine` / `stop_engine` /
`restart_engine`, `signal` (PC watcher can forward raw channel posts).
Wrong/missing secret → `{"ok": false}`. The agent runs inside a foreground
service, so it survives screen-off, and `BootReceiver` brings it back after
reboot.

Find the phone's Wi-Fi IP: Settings → Wi-Fi → network details, or
`adb shell ip addr show wlan0`.

### Why an APK update needs one user tap

Android's security model forbids an app from installing another APK
silently — the installer always requires explicit user confirmation. The app
therefore downloads the new APK, verifies its SHA-256 (when the manifest
provides one), and surfaces a **notification + in-app banner**; one tap opens
the system installer via FileProvider and the user confirms once. After
installing, the new version records itself in SharedPreferences and the
pending marker clears.

## Update pipeline notes

- `update/manifest.json` holds per-component versions; the phone compares
  `components.android_app.version` against its stored version.
- The workflow computes the APK SHA-256 and **auto-commits it into the
  manifest** (`[skip ci]`), so the phone always verifies against the
  published build — no manual manifest edits.
- The supervisor pipeline is `supervisor-lan/trigger-update.ps1`: bump
  manifest → push → wait for CI green → send the phone the `update` signal.
  The phone never checks GitHub on its own (battery + supervisor-driven,
  user decision 2026-12-23).
- All CI builds are signed with ONE pinned debug keystore
  (`android/debug.keystore`, committed once by CI): reinstalling an update
  over an existing install requires identical signatures, and an uninstall
  would wipe the TDLib session, agent secret and trader state.
- The Gradle wrapper JAR is not committed (this dev PC has no Gradle/SDK);
  the Actions workflow runs `gradle wrapper --gradle-version 8.7` when
  `gradlew` is missing. To build locally on a machine that has Gradle, run
  `gradle wrapper` once inside `android/` first.

## Battery notes

- Dashboard polling: 60 s visible, 300 s when the screen is off/paused —
  roughly 1/5 the radio wakeups while idle.
- The foreground service holds only a socket accept (idle, no CPU) + the
  TDLib Telegram connection (push-based, no polling); update checks happen
  only on supervisor signal or a manual Refresh tap.
- The notification is `IMPORTANCE_LOW`, non-heads-up, ongoing.
- The local engine loop ticks every 30 s and only does work while you
  explicitly press **Start engine**.

## Build

No Android SDK is installed on the dev PC; the project is built by
`.github/workflows/build-android.yml` or on any machine with JDK 17 +
Android SDK (set `ANDROID_HOME`, then `./gradlew assembleDebug` inside
`android/` after generating the wrapper with `gradle wrapper`).
