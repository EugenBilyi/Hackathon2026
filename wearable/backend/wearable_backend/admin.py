from __future__ import annotations

import argparse
import sys
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode, urlsplit

import segno

from wearable_backend.tokens import TokenStore

DEFAULT_DATABASE = Path("data") / "jobs.db"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="wearable-admin", description="Manage phone access tokens.")
    parser.add_argument("--database", type=Path, default=DEFAULT_DATABASE)
    commands = parser.add_subparsers(dest="command", required=True)
    issue = commands.add_parser("issue", help="Issue a token and show it once as a QR code.")
    issue.add_argument("--server", required=True, help="HTTPS base URL the phone should use.")
    revoke = commands.add_parser("revoke", help="Revoke a token by its numeric id.")
    revoke.add_argument("token_id", type=int)
    commands.add_parser("list", help="List token ids and their state.")
    args = parser.parse_args(argv)

    store = TokenStore(args.database)
    try:
        if args.command == "issue":
            server = urlsplit(args.server)
            if server.scheme != "https" or not server.hostname or server.username or server.password or \
                    server.query or server.fragment or server.path not in ("", "/"):
                parser.error("--server must be an https:// base URL without path, query or credentials")
            token_id, token = store.issue()
            payload = "wearable://setup?" + urlencode({"server": f"https://{server.netloc}", "token": token})
            print(f"Token #{token_id} issued. Scan the QR code with the phone app; it is not shown again.")
            segno.make(payload, error="m").terminal(out=sys.stdout, compact=True)
            return 0
        if args.command == "revoke":
            if not store.revoke(args.token_id):
                print(f"Token #{args.token_id} not found or already revoked.", file=sys.stderr)
                return 1
            print(f"Token #{args.token_id} revoked.")
            return 0
        for info in store.list():
            state = "active" if info.revoked_at is None else f"revoked {_format(info.revoked_at)}"
            print(f"#{info.token_id}  issued {_format(info.created_at)}  {state}")
        return 0
    finally:
        store.close()


def _format(timestamp: int) -> str:
    return datetime.fromtimestamp(timestamp, tz=timezone.utc).strftime("%Y-%m-%d %H:%M UTC")


if __name__ == "__main__":
    raise SystemExit(main())
