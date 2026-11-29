from __future__ import annotations

from datetime import date, datetime
from typing import TYPE_CHECKING, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

if TYPE_CHECKING:
    from wearable_backend.stt import Transcript

# A 30-minute session gives a few hundred Whisper segments; leave headroom for short phrases.
MAX_SEGMENTS = 2_000


class TranscriptSegment(BaseModel):
    model_config = ConfigDict(extra="forbid")

    start_ms: int = Field(ge=0)
    end_ms: int = Field(ge=0)
    text: str = Field(min_length=1)

    @model_validator(mode="after")
    def validate_interval(self) -> TranscriptSegment:
        # STT may report a zero-length segment for a very short phrase.
        if self.end_ms < self.start_ms:
            raise ValueError("end_ms must not be earlier than start_ms")
        return self


class EnrichmentRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    transcript: str = Field(min_length=1, max_length=1_000_000)
    segments: list[TranscriptSegment] = Field(default_factory=list, max_length=MAX_SEGMENTS)
    language: str | None = Field(default=None, pattern=r"^[a-z]{2,3}$")
    # Session times where recording is missing (incomplete sessions), as in the STT `Transcript`.
    gaps_ms: list[int] = Field(default_factory=list, max_length=MAX_SEGMENTS)
    # Local start of the recording with UTC offset (ISO 8601), so the model can turn "tomorrow at 10"
    # into a calendar time for suggested actions (prompt v3). None: relative dates stay unresolved.
    recorded_at: datetime | None = None
    # Stores whose carts can be prefilled ("id: name (topics)"), so mentions can name one (ADR 0047).
    stores: list[str] = Field(default_factory=list, max_length=20)

    @classmethod
    def from_transcript(cls, transcript: Transcript, recorded_at: datetime | None = None) -> EnrichmentRequest:
        """Builds the request from the STT result (stage 5.1) on the same session timeline."""
        return cls(
            transcript=transcript.text,
            segments=[
                TranscriptSegment(start_ms=s.start_ms, end_ms=s.end_ms, text=s.text)
                for s in transcript.segments
                if s.text.strip()
            ],
            language=transcript.language,
            gaps_ms=list(transcript.gaps_ms),
            recorded_at=recorded_at,
        )


class ActionItem(BaseModel):
    model_config = ConfigDict(extra="forbid")

    text: str = Field(min_length=1)
    owner: str | None
    due_date: str | None
    start_ms: int | None = Field(ge=0)
    end_ms: int | None = Field(ge=0)

    @model_validator(mode="after")
    def validate_interval(self) -> ActionItem:
        if self.start_ms is not None and self.end_ms is not None and self.end_ms < self.start_ms:
            raise ValueError("end_ms must not be earlier than start_ms")
        return self


ACTION_TYPES = ("calendar_event", "todo", "list")


def _iso_or_none(value: object, parse) -> str | None:
    """A malformed date from the model drops the field, not the whole enrichment."""
    if value is None or not isinstance(value, str) or not value.strip():
        return None
    try:
        return parse(value.strip()).isoformat()
    except ValueError:
        return None


class SuggestedAction(BaseModel):
    """Something the user may want to do with the recording; the phone offers it, never runs it alone.

    - calendar_event: a meeting or appointment with a resolved start (and end), optionally recurring;
    - todo: tasks to put on a to-do list, optionally with a due date;
    - list: a shopping or parts list to share as is.
    """

    model_config = ConfigDict(extra="forbid")

    type: Literal["calendar_event", "todo", "list"]
    title: str = Field(min_length=1, max_length=200)
    items: list[str] = Field(max_length=50)
    start: str | None
    end: str | None
    due: str | None
    rrule: str | None
    location: str | None
    reason: str = Field(max_length=300)

    @model_validator(mode="before")
    @classmethod
    def _readable_title(cls, data: object) -> object:
        # Models sometimes answer "." as a title; the first entry says more than nothing.
        if isinstance(data, dict) and not any(char.isalpha() for char in str(data.get("title") or "")):
            items = [item for item in data.get("items") or [] if isinstance(item, str) and item.strip()]
            data = {**data, "title": items[0][:200] if items else ""}
        return data

    @field_validator("start", "end", mode="before")
    @classmethod
    def _datetime(cls, value: object) -> str | None:
        return _iso_or_none(value, datetime.fromisoformat)

    @field_validator("due", mode="before")
    @classmethod
    def _date(cls, value: object) -> str | None:
        return _iso_or_none(value, lambda text: datetime.fromisoformat(text) if "T" in text else date.fromisoformat(text))

    @field_validator("rrule", mode="before")
    @classmethod
    def _rrule(cls, value: object) -> str | None:
        # Only the simple RFC 5545 rules a phone calendar accepts, e.g. FREQ=WEEKLY;BYDAY=MO.
        if not isinstance(value, str) or not value.strip():
            return None
        text = value.strip().upper().removeprefix("RRULE:")
        return text if text.startswith("FREQ=") and all(part.count("=") == 1 for part in text.split(";")) else None

    @model_validator(mode="after")
    def _usable(self) -> SuggestedAction:
        if self.type == "calendar_event" and self.start is None:
            raise ValueError("a calendar event needs a start time")
        if self.type == "list" and not self.items:
            raise ValueError("a list needs items")
        return self


class ProductMention(BaseModel):
    """A product named in the conversation; the server matches it to a store catalog (ADR 0047)."""

    model_config = ConfigDict(extra="forbid")

    name: str = Field(min_length=1, max_length=120)
    variant: str | None = Field(max_length=80)
    quantity: int | None = Field(ge=1, le=99)
    store: str | None = Field(max_length=40)
    intent: Literal["order", "interest"]
    start_ms: int | None = Field(ge=0)

    @model_validator(mode="before")
    @classmethod
    def _pack_size_is_not_quantity(cls, data: object) -> object:
        # "a pack of 600 strips" is one pack of the 600 variant, not 600 packs.
        if isinstance(data, dict) and isinstance(data.get("quantity"), int) and data["quantity"] > 99:
            data = {**data, "variant": f"{data.get('variant') or ''} {data['quantity']}".strip(), "quantity": None}
        return data


class Enrichment(BaseModel):
    model_config = ConfigDict(extra="forbid")

    summary: str = Field(min_length=1)
    action_items: list[ActionItem]
    topics: list[str]
    # Prompt v3 (ADR 0046). Older results and providers omit it; unusable entries are dropped.
    suggested_actions: list[SuggestedAction] = Field(default_factory=list, max_length=5)
    products: list[ProductMention] = Field(default_factory=list, max_length=40)

    @field_validator("suggested_actions", mode="before")
    @classmethod
    def _drop_unusable(cls, value: object) -> object:
        if not isinstance(value, list):
            return value
        kept = []
        for item in value:
            try:
                kept.append(SuggestedAction.model_validate(item))
            except ValueError:
                continue
        return kept[:5]

    @field_validator("products", mode="before")
    @classmethod
    def _drop_unusable_products(cls, value: object) -> object:
        if not isinstance(value, list):
            return value
        kept = []
        for item in value:
            try:
                kept.append(ProductMention.model_validate(item))
            except ValueError:
                continue
        return kept[:40]
