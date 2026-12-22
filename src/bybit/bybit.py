# Minimal Bybit V5 client for the OAuth AI sub-account (Neuro).
# Credentials come from the OAuth credential store (never hardcoded).
# Usage: python bybit.py <command>   (balance | positions)
import json, os, sys
from pybit.unified_trading import HTTP

CRED_FILE = os.path.join(os.environ.get("APPDATA", ""), "bybit", "oauth_token.json")

def get_session():
    with open(CRED_FILE, encoding="utf-8-sig") as f:
        cred = json.load(f)
    ai = cred.get("ai-account") or {}
    key = ai.get("api_key") or os.environ.get("BYBIT_API_KEY", "")
    secret = ai.get("api_secret") or os.environ.get("BYBIT_API_SECRET", "")
    if not key or not secret:
        raise SystemExit("no ai-account credentials in " + CRED_FILE)
    return HTTP(api_key=key, api_secret=secret, testnet=False)

def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else "balance"
    session = get_session()
    if cmd == "balance":
        r = session.get_wallet_balance(accountType="UNIFIED")
    elif cmd == "positions":
        r = session.get_positions(accountType="UNIFIED")
    else:
        print("usage: bybit.py balance | positions")
        return
    print(json.dumps(r, indent=2))

if __name__ == "__main__":
    main()