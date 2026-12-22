# Bybit Trader — Android app

Kotlin, classic Views/XML (no Compose), one `:app` module. `minSdk 24`
(Android 7+) — covers the Tecno Spark 5 Pro (Android 10). Package:
`com.ordosus.bybittrader`.

The phone is primarily a **stats + management + updater client**. The full
signal-driven trading engine remains the Python `auto_trader.py` on the PC;
the app optionally runs a minimal local engine loop (see
`EngineController.kt`).

## Components

| File | Role |
|---|---|
| `BybitClient.kt` | Bybit V5 REST client. Mirrors the protocol of `src/bybit/bybit.py` (pybit against `https://api.bybit.com`): HMAC-SHA256 over `timestamp + api_key + "&" + query + body`, headers `X-bapi-timestamp/apikey/signature`. Methods: wallet balance, positions, ticker price, trading-stop (SL/TP), order create (market/limit, reduceOnly), cancel. |
| `MainActivity.kt` + layout | Dark dashboard: balance, open positions (symbol/side/qty/entry/PnL), engine status, last-updated. Buttons: Refresh, Start/Stop engine, Settings (top-right menu). Polls every **60 s while visible, 300 s while paused**. Red "Update available — tap to install" banner when an update APK is waiting. |
| `UpdateManager.kt` | Polls `update/manifest.json` on GitHub raw every **15 min** (and on demand). Newer `android_app` version → resolves the GitHub release `v<version>`, downloads the artifact APK, verifies SHA-256 when the manifest provides one, saves to `<filesDir>/updates/`, posts a notification + shows the banner. `src/` components are mirrored into `<cacheDir>/engine_cache/` via the GitHub contents API. |
| `LanAgent.kt` | Raw `ServerSocket` HTTP server on **port 18501**. `POST /command` with header `X-Agent-Secret` (compared to `<filesDir>/agent_secret.txt`), JSON body `{"action": ...}`. Actions: `ping`, `status` (wallet/positions/engine), `update_now`, `restart_engine`. JSON responses. |
| `NotificationService.kt` | Foreground service (persistent low-priority notification) keeping LanAgent + the update poll alive when the screen is off. `START_STICKY`. |
| `BootReceiver.kt` | Restarts the service on `BOOT_COMPLETED`. |
| `SettingsActivity.kt` | Credentials setup screen (see below). |
| `.github/workflows/build-android.yml` | On push to `main`: JDK 17, regenerates the Gradle wrapper if missing, `./gradlew assembleDebug`, reads `update/manifest.json`, creates/updates release `v<version>` and attaches the APK. `permissions: contents: write`. |

## Installing on the phone

1. First, the APK must be built. Either let GitHub Actions build it
   (`.github/workflows/build-android.yml`, release `v<manifest version>`,
   asset `app-debug.apk`) or run `./gradlew assembleDebug` locally.
2. Transfer the APK to the phone and install:
   - Settings → Security → **"Install unknown apps"** → allow your file
     manager / browser / adb, then tap the APK once.
   - Or: `adb install app-debug.apk` from a PC with adb.
3. Open the app → top-right menu **Settings** → paste the Bybit API key and
   secret (and the LAN agent secret) → Save.

### First run: credentials (IMPORTANT — no hardcoded keys, anywhere)

`adb push` into `/data/data/com.ordosus.bybittrader/files/` is impossible
without root. Instead, use the in-app **Settings** screen (top-right ⋮ menu
on the dashboard): it has three fields — API key, API secret, agent secret —
and writes them to the app's private files dir:

- `<filesDir>/bybit_credentials.json` → `{"api_key": "...", "api_secret": "..."}`
- `<filesDir>/agent_secret.txt` → shared secret for the LAN agent

These files are private to the app (mode 0600, not world-readable, not backed
up — `allowBackup="false"`). **Never** commit them, never paste keys into any
source file, log line, or manifest.

## The LAN agent (PC → phone control)

The phone listens on Wi-Fi port **18501**. From the PC (e.g. the supervisor
or a helper script):

```powershell
Invoke-RestMethod -Method Post -Uri "http://<phone-ip>:18501/command" `
  -Headers @{"X-Agent-Secret" = (Get-Content agent_secret.txt -Raw)} `
  -Body '{"action": "update_now"}'
```

Actions: `ping` (liveness), `status` (JSON wallet/positions/engine),
`update_now` (immediate manifest check + APK download if newer),
`restart_engine` (stop + start the local engine loop). Wrong/missing secret →
`{"ok": false}`. The agent runs inside a foreground service, so it survives
screen-off, and `BootReceiver` brings it back after reboot.

Find the phone's port IP: Settings → Wi-Fi → Advanced, or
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
  `components.android_app.version` against its stored installed version.
- The workflow computes the APK SHA-256 and prints it — paste it into the
  manifest's `android_app.sha256` **before** publishing the release, so the
  phone can verify downloads.
- The Gradle wrapper JAR is not committed (this dev PC has no Gradle/SDK);
  the Actions workflow runs `gradle wrapper --gradle-version 8.7` when
  `gradlew` is missing. To build locally on a machine that has Gradle, run
  `gradle wrapper` once inside `android/` first.

## Battery notes

- Dashboard polling: 60 s visible, 300 s when the screen is off/paused —
  roughly 1/5 the radio wakeups while idle.
- The foreground service holds only a socket accept + a 15-min poll; both
  use short-lived HTTP connections (no keep-alive sockets).
- The notification is `IMPORTANCE_LOW`, non-heads-up, ongoing.
- The local engine loop ticks every 30 s and only does work while you
  explicitly press **Start engine**.

## Build

No Android SDK is installed on the dev PC; the project is built by
`.github/workflows/build-android.yml` or on any machine with JDK 17 +
Android SDK (set `ANDROID_HOME`, then `./gradlew assembleDebug` inside
`android/` after generating the wrapper with `gradle wrapper`).
