"""Recap, automation suggestions, suggested actions and recording time (ADR 0046)."""
from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from zoneinfo import ZoneInfo

import pytest
from fastapi.testclient import TestClient

from wearable_backend.insights import AutomationOut, AutomationsOut, Insights, RecapOut, period_bounds, verify
from wearable_backend.llm.client import render_transcript, strict_schema
from wearable_backend.llm.models import Enrichment, EnrichmentRequest, SuggestedAction
from wearable_backend.main import create_app
from test_api import SESSION, issue, session_zip

ZONE = ZoneInfo("Europe/Bratislava")
NOW = datetime(2026, 11, 27, 19, 0, tzinfo=ZONE)  # a Friday


@dataclass(frozen=True)
class Digest:
    session_id: str
    recorded_at: datetime
    duration_ms: int = 60_000
    language: str | None = "sk"
    summary: str | None = "Summary."
    action_items: object = None
    tags: tuple[str, ...] = ()
    is_test_data: bool = True
    text: str = "text"


@dataclass
class Store:
    sessions: list[Digest]
    calls: list[tuple[datetime, datetime]] = field(default_factory=list)

    def sessions_between(self, start, end, excerpt_chars=1_200, limit=200):
        self.calls.append((start, end))
        return tuple(sorted((s for s in self.sessions if start <= s.recorded_at < end), key=lambda s: s.recorded_at))


class Llm:
    def __init__(self, answer) -> None:
        self.answer = answer
        self.prompts: list[str] = []

    def complete_json(self, system, user, schema, name):
        self.prompts.append(user)
        return schema.model_validate(self.answer), SimpleNamespace(prompt_tokens=1, completion_tokens=1)


def mondays(count: int, hour: int = 7, minute: int = 45) -> list[Digest]:
    first = datetime(2026, 10, 19, hour, minute, tzinfo=ZONE)
    return [Digest(f"mon-{i}", first + timedelta(weeks=i)) for i in range(count)]


def test_period_bounds_today_and_week() -> None:
    assert period_bounds("today", NOW)[0] == datetime(2026, 11, 27, tzinfo=ZONE)
    assert period_bounds("week", NOW)[0] == datetime(2026, 11, 21, tzinfo=ZONE)  # 7 days including today
    with pytest.raises(ValueError):
        period_bounds("year", NOW)


def test_recap_drops_unknown_sessions_caches_and_uses_answer_language() -> None:
    store = Store([Digest("a", NOW - timedelta(hours=3)), Digest("b", NOW - timedelta(days=2))])
    llm = Llm({
        "headline": "Week.", "highlights": ["x"], "decisions": [],
        "open_items": [{"text": "Call", "owner": None, "due": None, "session_id": "a"},
                       {"text": "Invented", "owner": None, "due": None, "session_id": "zzz"}],
        "upcoming": [{"title": "Visit", "when": "2026-12-01", "session_id": "nope"}],
    })
    insights = Insights(lambda: store, llm, clock=lambda: NOW)
    first = insights.recap("week", "Europe/Bratislava", "ru")
    assert first["session_count"] == 2 and [s["session_id"] for s in first["sessions"]] == ["b", "a"]
    assert [item["text"] for item in first["recap"]["open_items"]] == ["Call"]
    assert first["recap"]["upcoming"] == []
    assert "Answer language: write all text fields in Russian" in llm.prompts[0]
    insights.recap("week", "Europe/Bratislava", "ru")
    assert len(llm.prompts) == 1, "same sessions must come from the cache"
    today = insights.recap("today", "Europe/Bratislava")
    assert today["session_count"] == 1 and len(llm.prompts) == 2


def test_recap_without_sessions_does_not_call_the_llm() -> None:
    llm = Llm({})
    result = Insights(lambda: Store([]), llm, clock=lambda: NOW).recap("today", None)
    assert result["recap"] is None and result["session_count"] == 0 and llm.prompts == []


def test_verify_accepts_a_real_weekly_pattern_and_computes_the_next_one() -> None:
    sessions = {s.session_id: s for s in mondays(5)}
    suggestion = AutomationOut(kind="recurring_event", title="Briefing", rrule="FREQ=WEEKLY;BYDAY=MO", time="07:45",
                               duration_minutes=15, items=[], evidence=list(sessions), reason="Every Monday.")
    checked = verify(suggestion, sessions, ZONE, NOW)
    assert checked is not None and checked["match"] == 1.0 and checked["time"] == "07:45"
    assert checked["next_start"] == "2026-11-30T07:45:00+01:00"


@pytest.mark.parametrize(("rrule", "evidence", "time"), [
    ("FREQ=WEEKLY;BYDAY=TU", 5, "07:45"),  # wrong weekday
    ("FREQ=WEEKLY;BYDAY=MO", 2, "07:45"),  # too little evidence
    ("FREQ=WEEKLY;INTERVAL=3;BYDAY=MO", 5, "07:45"),  # weekly data, three-weekly rule
    ("every monday", 5, "07:45"),  # not a rule
])
def test_verify_rejects_patterns_the_dates_do_not_support(rrule: str, evidence: int, time: str) -> None:
    sessions = {s.session_id: s for s in mondays(5)}
    suggestion = AutomationOut(kind="recurring_event", title="x", rrule=rrule, time=time, duration_minutes=None,
                               items=[], evidence=list(sessions)[:evidence], reason="")
    assert verify(suggestion, sessions, ZONE, NOW) is None


def test_verify_replaces_a_time_far_from_the_recordings_with_their_median() -> None:
    sessions = {s.session_id: s for s in mondays(4)}
    suggestion = AutomationOut(kind="recurring_event", title="x", rrule="FREQ=WEEKLY;BYDAY=MO", time="18:00",
                               duration_minutes=None, items=[], evidence=list(sessions), reason="")
    assert verify(suggestion, sessions, ZONE, NOW)["time"] == "07:45"


def test_automations_keep_only_verified_suggestions() -> None:
    store = Store(mondays(5))
    llm = Llm({"suggestions": [
        {"kind": "recurring_event", "title": "Briefing", "rrule": "FREQ=WEEKLY;BYDAY=MO", "time": "07:45",
         "duration_minutes": 15, "items": [], "evidence": [s.session_id for s in store.sessions], "reason": "r"},
        {"kind": "recurring_task", "title": "Invented", "rrule": "FREQ=MONTHLY", "time": None,
         "duration_minutes": None, "items": [], "evidence": ["x", "y", "z"], "reason": "r"},
    ]})
    result = Insights(lambda: store, llm, clock=lambda: NOW).automations("Europe/Bratislava")
    assert [s["title"] for s in result["suggestions"]] == ["Briefing"]
    assert len(result["suggestions"][0]["evidence"]) == 5


def test_suggested_actions_drop_unusable_entries_and_normalize_dates() -> None:
    enrichment = Enrichment.model_validate({
        "summary": "s", "action_items": [], "topics": [],
        "suggested_actions": [
            {"type": "calendar_event", "title": "Tyres", "items": [], "start": "2026-11-28T09:00:00+01:00",
             "end": None, "due": None, "rrule": "RRULE:freq=weekly;byday=th", "location": None, "reason": "r"},
            {"type": "calendar_event", "title": "No time", "items": [], "start": "soon", "end": None, "due": None,
             "rrule": None, "location": None, "reason": "r"},
            {"type": "list", "title": "Empty", "items": [], "start": None, "end": None, "due": None, "rrule": None,
             "location": None, "reason": "r"},
            {"type": "todo", "title": "Call", "items": ["Call hotel"], "start": None, "end": None, "due": "2026-11-27",
             "rrule": "every day", "location": None, "reason": "r"},
        ],
    })
    assert [a.title for a in enrichment.suggested_actions] == ["Tyres", "Call"]
    assert enrichment.suggested_actions[0].rrule == "FREQ=WEEKLY;BYDAY=TH"
    assert enrichment.suggested_actions[1].due == "2026-11-27" and enrichment.suggested_actions[1].rrule is None
    # Results stored before prompt v3 have no suggested actions.
    assert Enrichment.model_validate({"summary": "s", "action_items": [], "topics": []}).suggested_actions == []


def test_strict_schema_requires_every_field_and_request_shows_the_recording_time() -> None:
    schema = strict_schema(Enrichment)
    assert "suggested_actions" in schema["required"]
    assert set(schema["$defs"]["SuggestedAction"]["required"]) == set(SuggestedAction.model_fields)
    for model in (RecapOut, AutomationsOut):
        assert strict_schema(model)["required"]
    request = EnrichmentRequest(transcript="x", recorded_at=datetime(2026, 11, 26, 18, 15, tzinfo=ZONE))
    assert render_transcript(request).startswith("Recorded at: 2026-11-26T18:15+01:00 (Thursday)")


def test_recorded_at_header_is_validated(tmp_path: Path) -> None:
    app = create_app(tmp_path / "jobs.db", SimpleNamespace(transcribe=lambda s: None), auto_enricher=None)
    headers = issue(app)
    with TestClient(app) as client:
        for bad in ("yesterday", "2026-11-26T18:15:00", "1999-01-01T00:00:00+00:00"):
            response = client.post("/jobs", content=session_zip(), headers={**headers, "X-Recorded-At": bad})
            assert response.status_code == 400, bad
        recorded = datetime.now(ZONE).replace(microsecond=0).isoformat()
        assert client.post("/jobs", content=session_zip(),
                           headers={**headers, "X-Recorded-At": recorded}).status_code == 202
        assert app.state.store.get(SESSION) is not None


def test_a_title_without_letters_is_replaced_by_the_first_item() -> None:
    action = SuggestedAction.model_validate({"type": "todo", "title": ".", "items": ["Order samples"], "start": None,
                                            "end": None, "due": None, "rrule": None, "location": None, "reason": ""})
    assert action.title == "Order samples"
