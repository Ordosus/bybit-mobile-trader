# Watch Neuro unified-trading wallet until funds appear; then print and exit.
# Usage: python watch_balance.py [interval_sec]
import json, os, time, sys
from pybit.unified_trading import HTTP

CRED_FILE = os.path.join(os.environ.get("APPDATA", ""), "bybit", "oauth_token.json")

def main():
    interval = int(sys.argv[1]) if len(sys.argv) > 1 else 60
    cred = json.load(open(CRED_FILE, encoding="utf-8-sig"))
    ai = cred["ai-account"]
    s = HTTP(api_key=ai["api_key"], api_secret=ai["api_secret"], testnet=False)
    while True:
        r = s.get_wallet_balance(accountType="UNIFIED")
        w = r["result"]["list"][0]
        bal = float(w.get("totalWalletBalance") or 0)
        if bal > 0:
            print("FUNDS DETECTED:", json.dumps(w, indent=2))
            return
        print(f"empty (balance {bal}), next check in {interval}s", flush=True)
        time.sleep(interval)

if __name__ == "__main__":
    main()