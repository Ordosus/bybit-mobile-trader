# Join a chat via its invite hash and dump recent messages (Telethon).
# Usage: python read_channel.py <invite_hash_or_link> [limit]
import sys, asyncio
from pathlib import Path
from telethon import TelegramClient, functions, types
from telethon.tl.types import ChatInvite

SESSION = Path(__file__).parent / "account.session"
API_ID = 2040
API_HASH = "b18441a1ff607e10a989891a5462e627"

def main():
    raw = sys.argv[1]
    limit = int(sys.argv[2]) if len(sys.argv) > 2 else 50
    # extract hash from a t.me link if given
    if raw.startswith("http"):
        raw = raw.split("+")[-1].split("/")[-1]
    async def run():
        client = TelegramClient(str(SESSION), API_ID, API_HASH)
        await client.start()
        invite = await client(functions.messages.CheckChatInviteRequest(hash=raw))
        print(f"INVITE: {type(invite).__name__}")
        print(f"  title: {getattr(invite, 'title', None)}")
        print(f"  about: {getattr(invite, 'about', None)}")
        ch = getattr(invite, "channel", None) or getattr(invite, "chat", None)
        if ch is None:
            cid = getattr(invite, "chat_id", None)
            if cid is not None:
                ch = await client.get_entity(cid)
        print(f"  id={ch.id} type={type(ch).__name__}")
        print("--- recent messages ---")
        async for msg in client.iter_messages(ch, limit=limit):
            ts = msg.date.isoformat()
            sender = await msg.get_sender()
            name = (getattr(sender, "username", None) or getattr(sender, "first_name", None)
                    or (msg.sender_id and f"id:{msg.sender_id}") or "?")
            text = msg.text or ""
            if msg.media and not text:
                text = f"[media: {type(msg.media).__name__}]"
            print(f"[{ts}] {name}: {text}")
        await client.disconnect()
    asyncio.run(run())

if __name__ == "__main__":
    main()