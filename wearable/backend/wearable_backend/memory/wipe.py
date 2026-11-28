from __future__ import annotations

import argparse
import sys

from wearable_backend.memory.database import MemoryNotConfigured, connection

# Tables first; then the query configuration before the dictionaries it uses.
_DROP = (
    "DROP TABLE IF EXISTS chunks CASCADE",
    "DROP TABLE IF EXISTS sessions CASCADE",
    "DROP TABLE IF EXISTS deleted_sessions CASCADE",
    "DROP TABLE IF EXISTS schema_migrations CASCADE",
    "DROP TEXT SEARCH CONFIGURATION IF EXISTS multi_query",
    "DROP TEXT SEARCH DICTIONARY IF EXISTS multi_stop_en",
    "DROP TEXT SEARCH DICTIONARY IF EXISTS multi_stop_ru",
    "DROP TEXT SEARCH CONFIGURATION IF EXISTS multi",
)


def wipe(handle: object) -> None:
    """Removes sessions, chunks and tombstones together, in one transaction."""
    with handle.cursor() as cursor:  # type: ignore[attr-defined]
        for statement in _DROP:
            cursor.execute(statement)
    handle.commit()  # type: ignore[attr-defined]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="wearable-memory-wipe",
        description=(
            "Drop all session memory (ADR 0040). Use after a demo, or when a phone was "
            "lost or reinstalled and can no longer delete its own sessions. "
            "Removing the compose volume (docker compose down -v) does the same for a "
            "container that is being torn down."
        ),
    )
    parser.add_argument("--dsn", help="Connection string; defaults to the environment.")
    parser.add_argument(
        "--yes", action="store_true", help="Required: confirms that all stored sessions are destroyed.",
    )
    args = parser.parse_args(argv)

    if not args.yes:
        print("Refusing to wipe without --yes.", file=sys.stderr)
        return 1
    try:
        with connection(args.dsn) as handle:
            wipe(handle)
    except MemoryNotConfigured as error:
        print(str(error), file=sys.stderr)
        return 1
    print("Memory wiped. Run wearable-memory-migrate to recreate the schema.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
