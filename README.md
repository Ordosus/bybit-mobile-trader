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

## Update flow

1. Supervisor bumps `version` in `update/manifest.json` and pushes to GitHub.
2. Phone agent polls the manifest (raw.githubusercontent.com) every N minutes.
3. For on-demand updates, the supervisor sends a command to the phone's LAN
   listener (`supervisor-lan/`), which triggers an immediate check + install.

## Security notes

- Repo is PRIVATE. Keep it private.
- The LAN listener authenticates commands with a shared secret stored on both
  ends (never in the repo).
- Fine-grained GitHub token used for pushes is stored in Git Credential
  Manager on this PC only, not in any file inside the repo.