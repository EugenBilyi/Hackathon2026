from __future__ import annotations

from pathlib import Path

import pytest

from wearable_backend.memory.migrate import DEFAULT_MIGRATIONS, MigrationError, apply, checksum_of, load

BASE = """-- Migration 001 (ADR 0038).
CREATE TABLE t (
    id integer PRIMARY KEY  -- the key
);
"""


def test_a_comment_only_edit_keeps_the_checksum():
    renumbered = BASE.replace("ADR 0038", "ADR 0040").replace("-- the key", "-- renamed note")
    assert checksum_of(renumbered) == checksum_of(BASE)


def test_reformatting_whitespace_keeps_the_checksum():
    reformatted = "CREATE TABLE t (\n  id   integer  PRIMARY KEY\n);\n\n\n"
    assert checksum_of(reformatted) == checksum_of(BASE)


def test_a_statement_edit_changes_the_checksum():
    assert checksum_of(BASE.replace("integer", "bigint")) != checksum_of(BASE)


def test_repository_migrations_load_in_filename_order():
    names = [migration.filename for migration in load(DEFAULT_MIGRATIONS)]
    assert names == sorted(names)
    assert names[:2] == ["001_memory.sql", "002_query_stopwords.sql"]


def test_an_empty_directory_is_an_error(tmp_path: Path):
    with pytest.raises(MigrationError):
        load(tmp_path)


class Recorded:
    """A connection stand-in that already holds one applied migration."""

    def __init__(self, checksum: str) -> None:
        self.rows = [("001_memory.sql", checksum)]

    def cursor(self):
        rows = self.rows

        class Cursor:
            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

            def execute(self, *args):
                pass

            def fetchall(self):
                return rows

        return Cursor()

    def commit(self):
        pass

    def rollback(self):
        pass


def test_an_applied_migration_with_a_changed_statement_is_refused(tmp_path: Path):
    (tmp_path / "001_memory.sql").write_text(BASE.replace("integer", "bigint"), encoding="utf-8")
    with pytest.raises(MigrationError) as caught:
        apply(Recorded(checksum_of(BASE)), load(tmp_path))
    assert "wearable-memory-wipe" in str(caught.value)


def test_a_checksum_recorded_the_old_way_is_still_accepted(tmp_path: Path):
    import hashlib

    (tmp_path / "001_memory.sql").write_text(BASE, encoding="utf-8")
    raw = hashlib.sha256(BASE.encode("utf-8")).hexdigest()
    assert apply(Recorded(raw), load(tmp_path)) == []
