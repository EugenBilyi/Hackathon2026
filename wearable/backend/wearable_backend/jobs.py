from __future__ import annotations

import hashlib
import json
import re
import sqlite3
import threading
import time
import uuid
import zipfile
from datetime import datetime
from dataclasses import dataclass
from io import BytesIO
from pathlib import Path
from typing import Any

MAX_ARCHIVE_BYTES = 16 * 1024 * 1024
MAX_EXPANDED_BYTES = 16 * 1024 * 1024
MAX_ARCHIVE_ENTRIES = 256
MAX_SESSION_MS = 30 * 60 * 1000
MAX_ACTIVE_JOBS = 4
RESULT_TTL_SECONDS = 24 * 60 * 60
_SEGMENT_FILE = re.compile(r"^\d{6}\.ogg$")
_SHA256 = re.compile(r"^[0-9a-f]{64}$")


class InvalidSession(ValueError):
    pass


class Busy(RuntimeError):
    pass


@dataclass(frozen=True)
class Segment:
    index: int
    start_ms: int
    duration_ms: int
    audio: bytes


@dataclass(frozen=True)
class ValidatedSession:
    session_id: str
    incomplete: bool
    segments: tuple[Segment, ...]
    language: str | None = None
    """Spoken language chosen by the user on the phone (ISO 639-1); None means detect."""
    recorded_at: datetime | None = None
    """Local start of the recording with UTC offset, from the phone (X-Recorded-At); None means unknown."""


@dataclass(frozen=True)
class Job:
    status: str
    incomplete: bool
    result: str | None
    enrichment_status: str | None = None
    enrichment: str | None = None
    """Enrichment JSON (summary, action items, topics) while it is waiting for the phone."""


def open_database(database_path: Path) -> sqlite3.Connection:
    if str(database_path) != ":memory:":
        database_path.parent.mkdir(parents=True, exist_ok=True)
    return sqlite3.connect(database_path, check_same_thread=False)


class JobStore:
    """Persists job status and short-lived transcripts; audio never reaches SQLite."""

    def __init__(self, database_path: Path, ttl_seconds: int = RESULT_TTL_SECONDS) -> None:
        self._connection = open_database(database_path)
        self._lock = threading.Lock()
        self._ttl = ttl_seconds
        with self._lock:
            self._connection.execute(
                """
                CREATE TABLE IF NOT EXISTS jobs (
                    session_id TEXT PRIMARY KEY,
                    status TEXT NOT NULL,
                    incomplete INTEGER NOT NULL,
                    result TEXT,
                    acknowledged INTEGER NOT NULL DEFAULT 0,
                    expires_at INTEGER
                )
                """,
            )
            columns = {row[1] for row in self._connection.execute("PRAGMA table_info(jobs)")}
            if "expires_at" not in columns:
                self._connection.execute("ALTER TABLE jobs ADD COLUMN expires_at INTEGER")
            if "enrichment_status" not in columns:
                self._connection.execute("ALTER TABLE jobs ADD COLUMN enrichment_status TEXT")
            if "enrichment" not in columns:
                self._connection.execute("ALTER TABLE jobs ADD COLUMN enrichment TEXT")
            # Enrichment that was running in the previous process will not finish; let the phone move on.
            self._connection.execute("UPDATE jobs SET enrichment_status = 'failed' WHERE enrichment_status = 'pending'")
            # Audio for queued/processing jobs lived only in the previous process.
            self._connection.execute(
                "UPDATE jobs SET status = 'interrupted', result = NULL WHERE status IN ('queued', 'processing')",
            )
            self._connection.commit()

    def reserve(self, session: ValidatedSession) -> bool:
        """Returns True when the caller must process the session, False when a job already covers it."""
        with self._lock:
            self._expire_results_locked()
            row = self._connection.execute(
                "SELECT status FROM jobs WHERE session_id = ?", (session.session_id,),
            ).fetchone()
            if row is not None and row[0] not in ("interrupted", "expired", "failed"):
                return False
            active = self._connection.execute(
                "SELECT COUNT(*) FROM jobs WHERE status IN ('queued', 'processing')",
            ).fetchone()[0]
            if active >= MAX_ACTIVE_JOBS:
                raise Busy("Too many active jobs")
            self._connection.execute(
                """
                INSERT INTO jobs(session_id, status, incomplete, result, acknowledged, expires_at)
                VALUES (?, 'queued', ?, NULL, 0, NULL)
                ON CONFLICT(session_id) DO UPDATE SET status = 'queued', incomplete = excluded.incomplete,
                    result = NULL, acknowledged = 0, expires_at = NULL, enrichment_status = NULL, enrichment = NULL
                """,
                (session.session_id, int(session.incomplete)),
            )
            self._connection.commit()
            return True

    def mark_processing(self, session_id: str) -> None:
        self._transition(session_id, "queued", "processing", None)

    def complete(self, session_id: str, result: str, enrichment_status: str | None = None) -> None:
        """Publishes the transcript; enrichment, if any, follows through `finish_enrichment`."""
        with self._lock:
            self._connection.execute(
                "UPDATE jobs SET status = 'completed', result = ?, expires_at = ?, enrichment_status = ?, "
                "enrichment = NULL WHERE session_id = ? AND status = 'processing'",
                (result, int(time.time()) + self._ttl, enrichment_status, session_id),
            )
            self._connection.commit()

    def finish_enrichment(self, session_id: str, status: str, enrichment: str | None = None) -> None:
        """Moves a pending enrichment to its final state unless the job was acknowledged or expired meanwhile."""
        with self._lock:
            self._connection.execute(
                "UPDATE jobs SET enrichment_status = ?, enrichment = ? WHERE session_id = ? AND status = 'completed' "
                "AND acknowledged = 0 AND enrichment_status = 'pending'",
                (status, enrichment, session_id),
            )
            self._connection.commit()

    def fail(self, session_id: str) -> None:
        self._transition(session_id, "processing", "failed", None)

    def get(self, session_id: str) -> Job | None:
        with self._lock:
            self._expire_results_locked()
            row = self._connection.execute(
                "SELECT status, incomplete, result, enrichment_status, enrichment FROM jobs WHERE session_id = ?",
                (session_id,),
            ).fetchone()
        if row is None:
            return None
        return Job(str(row[0]), bool(row[1]), row[2], row[3], row[4])

    def acknowledge(self, session_id: str) -> bool:
        with self._lock:
            self._expire_results_locked()
            row = self._connection.execute(
                "SELECT status FROM jobs WHERE session_id = ?", (session_id,),
            ).fetchone()
            if row is None or row[0] not in ("completed", "expired"):
                return False
            self._connection.execute(
                "UPDATE jobs SET acknowledged = 1, result = NULL, enrichment = NULL WHERE session_id = ?", (session_id,),
            )
            self._connection.commit()
            return True

    def close(self) -> None:
        with self._lock:
            self._connection.close()

    def _transition(
        self, session_id: str, expected: str, status: str, result: str | None, expires_at: int | None = None,
    ) -> None:
        with self._lock:
            self._connection.execute(
                "UPDATE jobs SET status = ?, result = ?, expires_at = ? WHERE session_id = ? AND status = ?",
                (status, result, expires_at, session_id, expected),
            )
            self._connection.commit()

    def _expire_results_locked(self) -> None:
        self._connection.execute(
            "UPDATE jobs SET status = 'expired', result = NULL, enrichment = NULL "
            "WHERE status = 'completed' AND acknowledged = 0 AND expires_at IS NOT NULL AND expires_at <= ?",
            (int(time.time()),),
        )
        self._connection.commit()


def validate_session_archive(archive: bytes) -> ValidatedSession:
    if len(archive) > MAX_ARCHIVE_BYTES:
        raise InvalidSession("Archive exceeds 16 MiB")
    try:
        with zipfile.ZipFile(BytesIO(archive)) as zip_file:
            infos = zip_file.infolist()
            if not 1 <= len(infos) <= MAX_ARCHIVE_ENTRIES:
                raise InvalidSession("Unexpected archive entry count")
            names = [info.filename for info in infos]
            if len(names) != len(set(names)) or names[0] != "manifest.json":
                raise InvalidSession("Invalid archive file list")
            if any("/" in name or "\\" in name or name == ".." for name in names):
                raise InvalidSession("Archive paths are not allowed")
            if sum(info.file_size for info in infos) > MAX_EXPANDED_BYTES:
                raise InvalidSession("Expanded archive exceeds 16 MiB")
            manifest = _strict_json(zip_file.read("manifest.json"))
            return _validate_manifest(manifest, zip_file, set(names))
    except zipfile.BadZipFile as error:
        raise InvalidSession("Invalid ZIP archive") from error


def _strict_json(raw: bytes) -> dict[str, Any]:
    def no_duplicates(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
        result: dict[str, Any] = {}
        for key, value in pairs:
            if key in result:
                raise InvalidSession("Duplicate JSON key")
            result[key] = value
        return result

    try:
        value = json.loads(raw.decode("utf-8"), object_pairs_hook=no_duplicates)
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise InvalidSession("Invalid manifest JSON") from error
    if not isinstance(value, dict):
        raise InvalidSession("Manifest must be an object")
    return value


def _validate_manifest(manifest: dict[str, Any], zip_file: zipfile.ZipFile, names: set[str]) -> ValidatedSession:
    if set(manifest) != {"version", "session_id", "incomplete", "segments"} or manifest["version"] != 1:
        raise InvalidSession("Unsupported manifest")
    try:
        session_id = str(uuid.UUID(manifest["session_id"]))
    except (ValueError, TypeError, AttributeError) as error:
        raise InvalidSession("Invalid session id") from error
    incomplete = manifest["incomplete"]
    entries = manifest["segments"]
    if not isinstance(incomplete, bool) or not isinstance(entries, list) or not entries:
        raise InvalidSession("Invalid manifest fields")
    expected_names = {"manifest.json"}
    segments: list[Segment] = []
    previous_end = 0
    previous_index = -1
    for entry in entries:
        if not isinstance(entry, dict) or set(entry) != {"index", "file", "start_ms", "duration_ms", "sha256"}:
            raise InvalidSession("Invalid segment fields")
        index, filename = entry["index"], entry["file"]
        start, duration, digest = entry["start_ms"], entry["duration_ms"], entry["sha256"]
        if not all(isinstance(value, int) and not isinstance(value, bool) for value in (index, start, duration)):
            raise InvalidSession("Invalid segment types")
        if not isinstance(filename, str):
            raise InvalidSession("Invalid segment types")
        if index < 0 or index <= previous_index or filename != f"{index:06d}.ogg" or not _SEGMENT_FILE.fullmatch(filename):
            raise InvalidSession("Invalid segment order")
        if start < previous_end or duration not in range(1, 10_001) or start + duration > MAX_SESSION_MS:
            raise InvalidSession("Invalid segment timeline")
        if not incomplete and (index != previous_index + 1 or start != previous_end):
            raise InvalidSession("Complete session contains a gap")
        if not isinstance(digest, str) or not _SHA256.fullmatch(digest):
            raise InvalidSession("Invalid segment hash")
        if filename not in names:
            raise InvalidSession("Segment file missing")
        contents = zip_file.read(filename)
        if hashlib.sha256(contents).hexdigest() != digest:
            raise InvalidSession("Segment hash mismatch")
        expected_names.add(filename)
        segments.append(Segment(index, start, duration, contents))
        previous_index, previous_end = index, start + duration
    if names != expected_names:
        raise InvalidSession("Archive files do not match manifest")
    return ValidatedSession(session_id, incomplete, tuple(segments))
