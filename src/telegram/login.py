# Telegram personal-account login helper (Telethon).
# Usage:
#   python login.py send            -> requests an auth code for the phone number
#   python login.py signin <code>   -> completes sign-in with the code from Telegram
import sys
from pathlib import Path
from telethon import TelegramClient

PHONE = "+380916043618"
API_ID = 2040
API_HASH = "b18441a1ff607e10a989891a5462e627"
SESSION = Path(__file__).parent / "account.session"

async def send_code():
    client = TelegramClient(str(SESSION), API_ID, API_HASH)
    await client.connect()
    result = await client.send_code_request(PHONE)
    print(f"CODE SENT to Telegram app. type={type(result).__name__} "
          f"(check your Telegram chats for the login code)")
    await client.disconnect()

async def sign_in(code: str):
    client = TelegramClient(str(SESSION), API_ID, API_HASH)
    await client.start(phone=lambda: PHONE, code_callback=lambda: code)
    me = await client.get_me()
    print(f"LOGGED_IN as {me.first_name} {me.username} id={me.id}")
    await client.disconnect()

def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "send"
    import asyncio
    if mode == "send":
        asyncio.run(send_code())
    elif mode == "signin":
        asyncio.run(sign_in(sys.argv[2]))
    else:
        print("usage: login.py send | signin <code>")

if __name__ == "__main__":
    main()