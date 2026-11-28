from __future__ import annotations

import argparse
import hashlib
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from wearable_backend.memory.database import MemoryNotConfigured, connection

DEFAULT_MIGRATIONS = Path(__file__).resolve().parents[2] / "migrations"

_SCHEMA_MIGRATIONS = """
CREATE TABLE IF NOT EXISTS schema_migrations (
    filename   text PRIMARY KEY,
    checksum   text NOT NULL,
    applied_at timestamptz NOT NULL DEFAULT now()
)
"""


class MigrationError(RuntimeError):
    pass


@dataclass(frozen=True)
class Migration:
    filename: str
    checksum: str
    statements: str


def load(directory: Path) -> tuple[Migration, ...]:
    """Reads `*.sql` in filename order; the order is the apply order."""
    if not directory.is_dir():
        raise MigrationError(f"No migrations directory at {directory}")
    files = sorted(directory.glob("*.sql"), key=lambda path: path.name)
    if not files:
        raise MigrationError(f"No .sql files in {directory}")
    migrations = []
    for path in files:
        body = path.read_text(encoding="utf-8")
        migrations.append(Migration(path.name, checksum_of(body), body))
    return tuple(migrations)


def checksum_of(body: str) -> str:
    """Hashes the statements, ignoring `--` comments and whitespace.

    Comments carry ADR numbers and explanations, and those change for reasons
    that leave the schema alone: an ADR renumbered to settle a merge conflict
    made every database that had applied 001 refuse to migrate. The guard is
    there to catch schema drift, so it looks only at the SQL.
    """
    statements = []
    for line in body.splitlines():
        code = line.split("--", 1)[0].strip()
        if code:
            statements.append(" ".join(code.split()))
    return hashlib.sha256("\n".join(statements).encode("utf-8")).hexdigest()


def _raw_checksum(body: str) -> str:
    """The checksum recorded before comments were ignored; still accepted."""
    return hashlib.sha256(body.encode("utf-8")).hexdigest()


def applied(handle: Any) -> dict[str, str]:
    with handle.cursor() as cursor:
        cursor.execute(_SCHEMA_MIGRATIONS)
        cursor.execute("SELECT filename, checksum FROM schema_migrations")
        rows = cursor.fetchall()
    handle.commit()
    return {str(row[0]): str(row[1]) for row in rows}


def apply(handle: Any, migrations: tuple[Migration, ...]) -> list[str]:
    """Applies the migrations not yet recorded; each one commits on its own.

    A file whose checksum no longer matches what was applied is an error: editing
    an applied migration makes the schema unreproducible, so add a new file instead.
    """
    already = applied(handle)
    for migration in migrations:
        previous = already.get(migration.filename)
        if previous is None or previous in (migration.checksum, _raw_checksum(migration.statements)):
            continue
        raise MigrationError(
            f"{migration.filename} changed after it was applied. "
            "Add a new migration instead of editing an applied one. "
            "A demo database can be reset with wearable-memory-wipe --yes and migrated again.",
        )
    pending = [migration for migration in migrations if migration.filename not in already]
    for migration in pending:
        try:
            with handle.cursor() as cursor:
                cursor.execute(migration.statements)
                cursor.execute(
                    "INSERT INTO schema_migrations(filename, checksum) VALUES (%s, %s)",
                    (migration.filename, migration.checksum),
                )
            handle.commit()
        except Exception as error:
            handle.rollback()
            raise MigrationError(f"{migration.filename} failed: {error}") from error
    return [migration.filename for migration in pending]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="wearable-memory-migrate",
        description="Apply memory database migrations (ADR 0040).",
    )
    parser.add_argument("--dsn", help="Connection string; defaults to the environment.")
    parser.add_argument("--migrations", type=Path, default=DEFAULT_MIGRATIONS)
    parser.add_argument("--list", action="store_true", help="Show migration state and apply nothing.")
    args = parser.parse_args(argv)

    try:
        migrations = load(args.migrations)
        with connection(args.dsn) as handle:
            if args.list:
                already = applied(handle)
                for migration in migrations:
                    state = "applied" if migration.filename in already else "pending"
                    print(f"{migration.filename}  {state}")
                return 0
            pending = apply(handle, migrations)
    except (MemoryNotConfigured, MigrationError) as error:
        print(str(error), file=sys.stderr)
        return 1
    if not pending:
        print("Already up to date.")
        return 0
    for filename in pending:
        print(f"Applied {filename}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
