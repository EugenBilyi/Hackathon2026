"""Recap for a period and automation suggestions from session memory (ADR 0046).

Both read sessions from memory (ADR 0043), ask the LLM for a structured answer and
then check that answer against the data: every cited session must exist, and a
suggested recurrence must actually match the dates of the recordings it cites.
Results are cached per set of sessions, so opening the screen twice costs one call.

Logging rule as everywhere: identifiers, counts and timings, never text.
"""
from __future__ import annotations

import hashlib
import logging
import threading
import time
from collections import OrderedDict
from collections.abc import Callable, Sequence
from datetime import datetime, timedelta, tzinfo
from importlib.resources import files
from typing import Any, Literal
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from dateutil.rrule import rrulestr
from pydantic import BaseModel, ConfigDict, Field

_LOG = logging.getLogger(__name__)

RECAP_PROMPT = "recap.v1"
AUTOMATIONS_PROMPT = "automations.v1"
AUTOMATION_WINDOW = timedelta(days=70)
MIN_EVIDENCE = 3
# Share of cited recordings that must fall on a day the rule produces.
MIN_MATCH = 0.75
SUMMARY_CHARS = 600
EXCERPT_CHARS = 500


def load_prompt(name: str) -> str:
    return files("wearable_backend.llm.prompts").joinpath(f"{name}.txt").read_text(encoding="utf-8")


# ---------------------------------------------------------------- model output


class RecapItem(BaseModel):
    model_config = ConfigDict(extra="forbid")
    text: str = Field(min_length=1, max_length=300)
    owner: str | None
    due: str | None
    session_id: str


class RecapEvent(BaseModel):
    model_config = ConfigDict(extra="forbid")
    title: str = Field(min_length=1, max_length=200)
    when: str
    session_id: str


class RecapOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    headline: str = Field(min_length=1, max_length=300)
    highlights: list[str] = Field(max_length=8)
    decisions: list[str] = Field(max_length=8)
    open_items: list[RecapItem] = Field(max_length=15)
    upcoming: list[RecapEvent] = Field(max_length=10)


class AutomationOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: Literal["recurring_event", "recurring_task"]
    title: str = Field(min_length=1, max_length=200)
    rrule: str
    time: str | None
    duration_minutes: int | None
    items: list[str] = Field(max_length=30)
    evidence: list[str]
    reason: str = Field(max_length=300)


class AutomationsOut(BaseModel):
    model_config = ConfigDict(extra="forbid")
    suggestions: list[AutomationOut] = Field(max_length=8)


# ---------------------------------------------------------------- helpers


def zone(name: str | None) -> tzinfo:
    """The phone's IANA zone, or the server's local zone when absent or unknown."""
    if name:
        try:
            return ZoneInfo(name)
        except (ZoneInfoNotFoundError, ValueError):
            pass
    return datetime.now().astimezone().tzinfo  # type: ignore[return-value]


def period_bounds(period: str, now: datetime) -> tuple[datetime, datetime]:
    """today: since local midnight; week: the last 7 days including today (a calendar week is empty on Mondays)."""
    midnight = now.replace(hour=0, minute=0, second=0, microsecond=0)
    if period == "today":
        return midnight, now + timedelta(minutes=1)
    if period == "week":
        return midnight - timedelta(days=6), now + timedelta(minutes=1)
    raise ValueError("period must be today or week")


def _items_text(items: Any) -> list[str]:
    """Memory stores action items free-form: backend {text, owner, due_date}, seed {task, owner, due}."""
    lines = []
    for item in items or []:
        if not isinstance(item, dict):
            continue
        text = item.get("text") or item.get("task")
        if not text:
            continue
        extra = [str(value) for value in (item.get("owner"), item.get("due_date") or item.get("due")) if value]
        lines.append(f"{text}" + (f" ({'; '.join(extra)})" if extra else ""))
    return lines


def render_sessions(sessions: Sequence[Any], zone_: tzinfo, with_excerpt: bool) -> str:
    """Compact, numbered view of sessions for the LLM; ids are what the answer must cite."""
    lines = []
    for digest in sessions:
        local = digest.recorded_at.astimezone(zone_)
        lines.append(
            f"## session {digest.session_id} | {local:%Y-%m-%d %A %H:%M} | {round(digest.duration_ms / 60000, 1)} min"
            + (f" | {digest.language}" if digest.language else ""),
        )
        if digest.summary:
            lines.append(f"Summary: {' '.join(digest.summary.split())[:SUMMARY_CHARS]}")
        for text in _items_text(digest.action_items):
            lines.append(f"Task: {text}")
        if digest.tags:
            lines.append(f"Topics: {', '.join(digest.tags)}")
        if with_excerpt or not digest.summary:
            excerpt = " ".join(digest.text.split())[:EXCERPT_CHARS]
            if excerpt:
                lines.append(f"Transcript excerpt: {excerpt}")
    return "\n".join(lines)


LANGUAGE_NAMES = {"en": "English", "ru": "Russian", "uk": "Ukrainian", "sk": "Slovak", "cs": "Czech", "de": "German"}


def answer_language(code: str | None) -> str:
    """The reader's language (phone locale) overrides "the recordings' main language" in the prompts."""
    name = LANGUAGE_NAMES.get((code or "").lower())
    return f"Answer language: write all text fields in {name}; keep names and quotes as spoken.\n" if name else ""


def fingerprint(sessions: Sequence[Any], *extra: str) -> str:
    digest = hashlib.sha256()
    for part in extra:
        digest.update(part.encode())
    for session in sessions:
        digest.update(f"{session.session_id}|{session.recorded_at.isoformat()}|{session.summary or ''}".encode())
    return digest.hexdigest()


class _Cache:
    def __init__(self, size: int = 32) -> None:
        self._items: OrderedDict[str, dict[str, Any]] = OrderedDict()
        self._size = size
        self._lock = threading.Lock()

    def get(self, key: str) -> dict[str, Any] | None:
        with self._lock:
            value = self._items.get(key)
            if value is not None:
                self._items.move_to_end(key)
            return value

    def put(self, key: str, value: dict[str, Any]) -> None:
        with self._lock:
            self._items[key] = value
            self._items.move_to_end(key)
            while len(self._items) > self._size:
                self._items.popitem(last=False)


# ---------------------------------------------------------------- service


def session_card(digest: Any, zone_: tzinfo) -> dict[str, Any]:
    return {
        "session_id": digest.session_id,
        "recorded_at": digest.recorded_at.astimezone(zone_).isoformat(),
        "duration_ms": digest.duration_ms,
        "summary": digest.summary,
        "tags": list(digest.tags),
        "is_test_data": digest.is_test_data,
    }


class Insights:
    """Recap and automations over memory. `llm` is an `LlmEnricher` (anything with `complete_json`)."""

    def __init__(self, store_source: Callable[[], Any], llm: Any, clock: Callable[[], datetime] | None = None) -> None:
        self._store = store_source
        self._llm = llm
        self._clock = clock or (lambda: datetime.now().astimezone())
        self._recaps = _Cache()
        self._automations = _Cache(8)
        self._recap_prompt = load_prompt(RECAP_PROMPT)
        self._automations_prompt = load_prompt(AUTOMATIONS_PROMPT)

    def recap(self, period: str, timezone_name: str | None, language: str | None = None) -> dict[str, Any]:
        zone_ = zone(timezone_name)
        now = self._clock().astimezone(zone_)
        start, end = period_bounds(period, now)
        sessions = self._store().sessions_between(start, end)
        response: dict[str, Any] = {
            "period": period,
            "start": start.isoformat(),
            "end": end.isoformat(),
            "generated_at": now.isoformat(),
            "session_count": len(sessions),
            "sessions": [session_card(digest, zone_) for digest in sessions],
            "recap": None,
        }
        if not sessions:
            return response
        key = fingerprint(sessions, period, str(start.date()), str(zone_), language or "")
        cached = self._recaps.get(key)
        if cached is not None:
            return {**response, "recap": cached, "generated_at": cached.get("_generated_at", response["generated_at"])}
        label = "today" if period == "today" else "the last 7 days"
        user = (
            f"Period: {label}, {start:%Y-%m-%d %A} to {now:%Y-%m-%d %A %H:%M} (local time).\n"
            f"Now: {now.isoformat(timespec='minutes')} ({now:%A}).\n"
            + answer_language(language)
            + "\n" + render_sessions(sessions, zone_, with_excerpt=len(sessions) <= 12)
        )
        started = time.monotonic()
        result, usage = self._llm.complete_json(self._recap_prompt, user, RecapOut, "recap")
        known = {digest.session_id for digest in sessions}
        recap = result.model_copy(update={
            "open_items": [item for item in result.open_items if item.session_id in known],
            "upcoming": [event for event in result.upcoming if event.session_id in known],
        }).model_dump(mode="json")
        _LOG.info("Recap %s: %d session(s), %d open item(s), %s+%s tokens, %.1f s", period, len(sessions),
                  len(recap["open_items"]), usage.prompt_tokens, usage.completion_tokens, time.monotonic() - started)
        recap["_generated_at"] = now.isoformat()
        self._recaps.put(key, recap)
        return {**response, "recap": recap}

    def automations(self, timezone_name: str | None, language: str | None = None) -> dict[str, Any]:
        zone_ = zone(timezone_name)
        now = self._clock().astimezone(zone_)
        sessions = self._store().sessions_between(now - AUTOMATION_WINDOW, now + timedelta(minutes=1), excerpt_chars=300)
        if len(sessions) < MIN_EVIDENCE:
            return {"generated_at": now.isoformat(), "session_count": len(sessions), "suggestions": []}
        key = fingerprint(sessions, str(zone_), str(now.date()), language or "")
        cached = self._automations.get(key)
        if cached is not None:
            return cached
        user = (
            f"Now: {now.isoformat(timespec='minutes')} ({now:%A}). Recordings from the last "
            f"{AUTOMATION_WINDOW.days} days, oldest first.\n" + answer_language(language)
            + "\n" + render_sessions(sessions, zone_, with_excerpt=False)
        )
        started = time.monotonic()
        result, usage = self._llm.complete_json(self._automations_prompt, user, AutomationsOut, "automations")
        by_id = {digest.session_id: digest for digest in sessions}
        suggestions = []
        for suggestion in result.suggestions:
            checked = verify(suggestion, by_id, zone_, now)
            if checked is not None:
                suggestions.append(checked)
        _LOG.info("Automations: %d session(s), %d proposed, %d verified, %s+%s tokens, %.1f s", len(sessions),
                  len(result.suggestions), len(suggestions), usage.prompt_tokens, usage.completion_tokens,
                  time.monotonic() - started)
        response = {"generated_at": now.isoformat(), "session_count": len(sessions), "suggestions": suggestions}
        self._automations.put(key, response)
        return response


def verify(suggestion: AutomationOut, sessions: dict[str, Any], zone_: tzinfo, now: datetime) -> dict[str, Any] | None:
    """Keeps a suggestion only when the cited recordings really follow its rule; adds the next occurrence."""
    evidence = sorted({sid for sid in suggestion.evidence if sid in sessions},
                      key=lambda sid: sessions[sid].recorded_at)
    if len(evidence) < MIN_EVIDENCE:
        return None
    times = [sessions[sid].recorded_at.astimezone(zone_) for sid in evidence]
    hour, minute = _clock_time(suggestion.time, times)
    first = times[0].replace(hour=hour, minute=minute, second=0, microsecond=0)
    rule_text = suggestion.rrule.strip().upper().removeprefix("RRULE:")
    if not rule_text.startswith("FREQ="):
        return None
    try:
        # Anchored at the first cited recording: a rule without BYDAY repeats on its weekday,
        # and INTERVAL=2 counts fortnights from it.
        rule = rrulestr(rule_text, dtstart=first, ignoretz=False)
        occurrences = rule.between(first - timedelta(days=2), times[-1] + timedelta(days=2), inc=True)
        upcoming = rule.after(now)
    except (ValueError, TypeError):
        return None
    # Exact days: with a day of slack a Tuesday rule would pass for Monday meetings.
    days = {occurrence.date() for occurrence in occurrences}
    matched = sum(1 for moment in times if moment.date() in days)
    if matched / len(times) < MIN_MATCH:
        return None
    return {
        "kind": suggestion.kind,
        "title": suggestion.title,
        "rrule": rule_text,
        "time": f"{hour:02d}:{minute:02d}",
        "duration_minutes": suggestion.duration_minutes,
        "items": suggestion.items,
        "reason": suggestion.reason,
        "evidence": [session_card(sessions[sid], zone_) for sid in evidence],
        "next_start": upcoming.isoformat() if upcoming is not None else None,
        "match": round(matched / len(times), 2),
    }


def _clock_time(text: str | None, times: Sequence[datetime]) -> tuple[int, int]:
    """The model's HH:MM when it is close to the recordings, else their median, rounded to 5 minutes."""
    minutes = sorted(moment.hour * 60 + moment.minute for moment in times)
    median = minutes[len(minutes) // 2]
    if text:
        try:
            hour, minute = (int(part) for part in text.split(":", 1))
            if 0 <= hour < 24 and 0 <= minute < 60 and abs(hour * 60 + minute - median) <= 90:
                return hour, minute
        except ValueError:
            pass
    rounded = int(round(median / 5) * 5) % (24 * 60)
    return rounded // 60, rounded % 60
