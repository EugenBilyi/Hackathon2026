from __future__ import annotations

from dataclasses import dataclass

from wearable_backend.transcript import Transcript, TranscriptSegment

# A chunk is bounded by characters rather than tokens so that no tokenizer has to
# be loaded to split text. ADR 0040 targets roughly 300 to 500 tokens per chunk:
# 1200 characters lands inside that range for English (about 4 characters per
# token) and for Russian and Slovak (about 2.5), without a per-language setting.
MAX_CHUNK_CHARS = 1200
MAX_CHUNK_MS = 90_000
OVERLAP_RATIO = 0.15


@dataclass(frozen=True)
class Chunk:
    index: int
    start_ms: int
    end_ms: int
    text: str


def chunk_transcript(
    transcript: Transcript,
    max_chars: int = MAX_CHUNK_CHARS,
    max_duration_ms: int = MAX_CHUNK_MS,
    overlap_ratio: float = OVERLAP_RATIO,
) -> tuple[Chunk, ...]:
    """Groups consecutive transcript segments into overlapping chunks.

    Boundaries fall only on segment joints, so every chunk's `start_ms` and
    `end_ms` are timings that STT or the manifest actually reported, never
    interpolated inside a segment. The cost is that a single segment longer than
    `max_chars` becomes an oversized chunk of its own rather than being split.
    """
    if max_chars < 1 or max_duration_ms < 1:
        raise ValueError("Chunk limits must be positive")
    if not 0 <= overlap_ratio < 1:
        raise ValueError("Overlap ratio must be in [0, 1)")

    segments = tuple(
        TranscriptSegment(segment.start_ms, segment.end_ms, segment.text.strip())
        for segment in transcript.segments
        if segment.text.strip()
    )
    chunks: list[Chunk] = []
    start = 0
    while start < len(segments):
        end = _group_end(segments, start, max_chars, max_duration_ms)
        group = segments[start:end]
        chunks.append(
            Chunk(
                index=len(chunks),
                start_ms=group[0].start_ms,
                end_ms=group[-1].end_ms,
                text=" ".join(segment.text for segment in group),
            ),
        )
        if end >= len(segments):
            break
        # `_overlap_count` never returns the whole group, so `start` always advances.
        start = end - _overlap_count(group, overlap_ratio)
    return tuple(chunks)


def _group_end(
    segments: tuple[TranscriptSegment, ...], start: int, max_chars: int, max_duration_ms: int,
) -> int:
    """Returns the exclusive end index of the group starting at `start`, always past it."""
    end = start
    chars = 0
    while end < len(segments):
        width = chars + len(segments[end].text) + (1 if chars else 0)
        span = segments[end].end_ms - segments[start].start_ms
        if end > start and (width > max_chars or span > max_duration_ms):
            break
        chars = width
        end += 1
    return end


def _overlap_count(group: tuple[TranscriptSegment, ...], overlap_ratio: float) -> int:
    """Counts trailing segments to repeat in the next chunk, always fewer than the group.

    The ratio is a target, not a cap: whenever it is positive and the group holds
    more than one segment, at least one segment is repeated. A segment coarser
    than the ratio's budget would otherwise produce no overlap at all, which is
    the case overlapping exists to prevent — a sentence split across a boundary
    appearing whole in neither chunk.
    """
    if len(group) < 2 or overlap_ratio <= 0:
        return 0
    budget = overlap_ratio * sum(len(segment.text) for segment in group)
    limit = len(group) - 1
    count = 0
    taken = 0
    for segment in reversed(group):
        if count >= limit:
            break
        taken += len(segment.text)
        if taken > budget:
            break
        count += 1
    return max(1, count)
