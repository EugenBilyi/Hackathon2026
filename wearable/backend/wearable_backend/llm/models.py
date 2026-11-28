from __future__ import annotations

from typing import TYPE_CHECKING

from pydantic import BaseModel, ConfigDict, Field, model_validator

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

    @classmethod
    def from_transcript(cls, transcript: Transcript) -> EnrichmentRequest:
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


class Enrichment(BaseModel):
    model_config = ConfigDict(extra="forbid")

    summary: str = Field(min_length=1)
    action_items: list[ActionItem]
    topics: list[str]
