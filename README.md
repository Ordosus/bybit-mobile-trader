# bybit-mobile-trader

Trading system ported for an Android phone (Tecno Spark 5 Pro), with a
GitHub-based update system and a LAN supervisor link over Wi-Fi.

## Layout

- `src/` — trading engine sources (Bybit auto-trader, Telegram signal watcher)
- `scripts/` — PC-side wrappers and supervisor (run on the supervising machine)
- `update/manifest.json` — version manifest the phone agent checks for updates
- `supervisor-lan/` — tools the supervisor uses to reach the phone on the LAN
- `android/` — native Android (Kotlin) app: stats screen + update agent + LAN listener

## Secrets — never committed

Bybit credentials are read at runtime from `%APPDATA%\bybit\oauth_token.json`
on the PC. On the phone, place the same `oauth_token.json` (keys `api_key`,
`api_secret`) in the app's private data directory — see `android/README.md`.
`.gitignore` blocks all session/credential/log files.

## Update flow (supervisor-driven — user decision 2026-12-23)

1. `supervisor-lan/trigger-update.ps1 -PhoneIp <ip>` bumps the manifest
   version, pushes to GitHub, waits for CI (build + release + sha256
   auto-fill), then sends the phone the custom `update` signal over the LAN.
2. The phone runs ONE manifest check (the repo is public, so no token is
   needed on the phone), downloads the newer APK, verifies SHA-256, and
   shows a "tap to install" notification (Android always requires one tap).
3. The phone never polls GitHub on its own — the signal originates from the PC.

## Security notes

- Repo is PUBLIC (user decision 2026-12-23) so the phone can check the
  manifest and releases anonymously. No credentials or secrets are committed
  — `.gitignore` blocks them.
- The LAN listener authenticates commands with a shared secret stored on both
  ends (never in the repo).
- Fine-grained GitHub token used for pushes is stored in Git Credential
  Manager on this PC only, not in any file inside the repo.