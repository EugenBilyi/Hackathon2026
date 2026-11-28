from __future__ import annotations

import os
from contextlib import contextmanager
from typing import Any, Iterator

DSN_VARIABLE = "WEARABLE_MEMORY_DSN"
EMBEDDING_DIMENSIONS = 1024
SEARCH_CONFIGURATION = "multi"


class MemoryNotConfigured(RuntimeError):
    """Raised when the memory database is not reachable or not configured."""


def resolve_dsn(dsn: str | None = None) -> str:
    """Returns the connection string, preferring an explicit value over the environment."""
    resolved = dsn or os.environ.get(DSN_VARIABLE)
    if not resolved:
        raise MemoryNotConfigured(
            f"Set {DSN_VARIABLE} (see deploy/.env.example) or pass --dsn.",
        )
    return resolved


def connect(dsn: str | None = None) -> Any:
    """Opens a connection with autocommit off; callers own the transaction."""
    try:
        import psycopg
    except ModuleNotFoundError as error:  # pragma: no cover - exercised when the dependency is absent.
        raise MemoryNotConfigured(
            "psycopg is not installed. Install the backend with: pip install -e backend",
        ) from error
    try:
        return psycopg.connect(resolve_dsn(dsn), autocommit=False)
    except psycopg.OperationalError as error:
        raise MemoryNotConfigured(
            f"Cannot reach the memory database: {error}. Is deploy/docker-compose.yml up?",
        ) from error


def is_connection_error(error: BaseException) -> bool:
    """True when the database connection itself failed, so reconnecting may help."""
    try:
        import psycopg
    except ModuleNotFoundError:  # pragma: no cover - exercised when the dependency is absent.
        return False
    return isinstance(error, (psycopg.OperationalError, psycopg.InterfaceError))


@contextmanager
def connection(dsn: str | None = None) -> Iterator[Any]:
    """Opens a connection and closes it on exit, committing nothing implicitly."""
    handle = connect(dsn)
    try:
        yield handle
    finally:
        handle.close()
