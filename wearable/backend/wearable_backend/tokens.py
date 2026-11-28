from __future__ import annotations

import hashlib
import secrets
import threading
import time
from dataclasses import dataclass
from pathlib import Path

from wearable_backend.jobs import open_database


@dataclass(frozen=True)
class TokenInfo:
    token_id: int
    created_at: int
    revoked_at: int | None


def token_hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


class TokenStore:
    def __init__(self, database_path: Path) -> None:
        self._connection = open_database(database_path)
        self._lock = threading.Lock()
        with self._lock:
            self._connection.execute(
                """
                CREATE TABLE IF NOT EXISTS tokens (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    hash TEXT NOT NULL UNIQUE,
                    created_at INTEGER NOT NULL,
                    revoked_at INTEGER
                )
                """,
            )
            self._connection.commit()

    def issue(self) -> tuple[int, str]:
        token = secrets.token_urlsafe(32)
        with self._lock:
            cursor = self._connection.execute(
                "INSERT INTO tokens(hash, created_at) VALUES (?, ?)", (token_hash(token), int(time.time())),
            )
            self._connection.commit()
            return int(cursor.lastrowid), token

    def revoke(self, token_id: int) -> bool:
        with self._lock:
            cursor = self._connection.execute(
                "UPDATE tokens SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", (int(time.time()), token_id),
            )
            self._connection.commit()
            return cursor.rowcount == 1

    def is_active(self, token: str) -> bool:
        if not token:
            return False
        with self._lock:
            row = self._connection.execute(
                "SELECT 1 FROM tokens WHERE hash = ? AND revoked_at IS NULL", (token_hash(token),),
            ).fetchone()
        return row is not None

    def list(self) -> list[TokenInfo]:
        with self._lock:
            rows = self._connection.execute("SELECT id, created_at, revoked_at FROM tokens ORDER BY id").fetchall()
        return [TokenInfo(int(row[0]), int(row[1]), row[2]) for row in rows]

    def close(self) -> None:
        with self._lock:
            self._connection.close()
