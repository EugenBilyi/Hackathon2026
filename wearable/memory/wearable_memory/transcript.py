from __future__ import annotations

from dataclasses import dataclass
from typing import Sequence

# The 30-minute session limit from ADR 0001. Mirrored here rather than imported
# from the backend, so this package does not depend on it.
MAX_SESSION_MS = 30 * 60 * 1000


@dataclass(frozen=True)
class TranscriptSegment:
    """A stretch of recognized speech with its position in the session."""

    start_ms: int
    end_ms: int
    text: str


@dataclass(frozen=True)
class Transcript:
    """Recognized speech with timings.

    `timestamps_exact` is False when the timings were derived from the manifest
    rather than reported by STT. ADR 0040 forbids presenting an inexact timing
    as a citation point into a recording, so the flag travels with the text.
    """

    segments: tuple[TranscriptSegment, ...]
    timestamps_exact: bool

    @property
    def text(self) -> str:
        return " ".join(segment.text.strip() for segment in self.segments if segment.text.strip())


def approximate(text: str, spans: Sequence[tuple[int, int]]) -> Transcript:
    """Spreads plain STT text over known audio spans, proportionally to their duration.

    A fallback for an STT adapter that returns a single string: which words were
    spoken in which span is unknown, so duration share is the only defensible
    mapping. The result is marked inexact. `spans` are `(start_ms, duration_ms)`
    pairs in session order, as the manifest records them.
    """
    words = text.split()
    usable = [(start, duration) for start, duration in spans if duration > 0]
    if not words or not usable:
        return Transcript((), False)
    total = sum(duration for _, duration in usable)
    segments: list[TranscriptSegment] = []
    consumed = 0
    for position, (start, duration) in enumerate(usable):
        if position == len(usable) - 1:
            take = len(words) - consumed
        else:
            take = round(len(words) * duration / total)
            take = min(take, len(words) - consumed)
        if take <= 0:
            continue
        chunk_words = words[consumed:consumed + take]
        consumed += take
        segments.append(TranscriptSegment(start, start + duration, " ".join(chunk_words)))
    return Transcript(tuple(segments), False)
