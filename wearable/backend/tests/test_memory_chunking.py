from __future__ import annotations

import pytest

from wearable_backend.memory.chunking import (
    MAX_CHUNK_CHARS,
    MAX_CHUNK_MS,
    chunk_transcript,
)
from wearable_backend.transcript import Transcript, TranscriptSegment, approximate


def segments(*texts: str, step_ms: int = 10_000) -> Transcript:
    """Builds an exact transcript of fixed-length segments, as the watch records them."""
    return Transcript(
        tuple(
            TranscriptSegment(index * step_ms, (index + 1) * step_ms, text)
            for index, text in enumerate(texts)
        ),
        timestamps_exact=True,
    )


def test_empty_transcript_produces_no_chunks():
    assert chunk_transcript(Transcript((), timestamps_exact=True)) == ()


def test_blank_segments_are_skipped():
    chunks = chunk_transcript(segments("", "   ", "spoken words", "\n"))
    assert len(chunks) == 1
    assert chunks[0].text == "spoken words"
    assert (chunks[0].start_ms, chunks[0].end_ms) == (20_000, 30_000)


def test_single_segment_keeps_its_own_timings():
    chunks = chunk_transcript(segments("ahoj"))
    assert len(chunks) == 1
    assert chunks[0].index == 0
    assert (chunks[0].start_ms, chunks[0].end_ms) == (0, 10_000)


def test_short_segments_join_into_one_chunk():
    chunks = chunk_transcript(segments("one", "two", "three"))
    assert len(chunks) == 1
    assert chunks[0].text == "one two three"
    assert (chunks[0].start_ms, chunks[0].end_ms) == (0, 30_000)


def test_character_budget_splits_the_transcript():
    chunks = chunk_transcript(segments(*["x" * 300] * 8), max_duration_ms=10**9)
    assert len(chunks) > 1
    assert all(len(chunk.text) <= MAX_CHUNK_CHARS for chunk in chunks)


def test_duration_cap_splits_even_when_text_is_short():
    chunks = chunk_transcript(segments(*["a"] * 20), max_chars=10**6)
    assert len(chunks) > 1
    assert all(chunk.end_ms - chunk.start_ms <= MAX_CHUNK_MS for chunk in chunks)


def test_boundaries_fall_only_on_segment_joints():
    transcript = segments(*["word " * 40] * 12)
    joints = {segment.start_ms for segment in transcript.segments}
    ends = {segment.end_ms for segment in transcript.segments}
    for chunk in chunk_transcript(transcript):
        assert chunk.start_ms in joints
        assert chunk.end_ms in ends


def test_consecutive_chunks_overlap_in_time_and_text():
    chunks = chunk_transcript(segments(*[f"segment-{index} " + "w" * 280 for index in range(10)]))
    assert len(chunks) > 1
    first, second = chunks[0], chunks[1]
    assert second.start_ms < first.end_ms, "the next chunk must repeat trailing context"
    assert second.start_ms >= first.start_ms


def test_coarse_segments_still_overlap_by_one():
    """A segment larger than the ratio's budget must not reduce overlap to nothing."""
    chunks = chunk_transcript(segments(*["k" * 400] * 9), overlap_ratio=0.01)
    assert len(chunks) > 1
    for first, second in zip(chunks, chunks[1:]):
        assert second.start_ms < first.end_ms


def test_realistic_ten_second_segments_overlap():
    """Watch segments are 10 s; a speaking turn is roughly 120 to 200 characters."""
    spoken = "ešte sme nedohodli termín dodania a Olga chce vidieť rozpočet do piatku"
    chunks = chunk_transcript(segments(*[spoken] * 30))
    assert len(chunks) > 1
    for first, second in zip(chunks, chunks[1:]):
        assert second.start_ms < first.end_ms
        assert len(second.text) <= MAX_CHUNK_CHARS


def test_no_overlap_when_ratio_is_zero():
    chunks = chunk_transcript(segments(*["y" * 300] * 8), overlap_ratio=0)
    for first, second in zip(chunks, chunks[1:]):
        assert second.start_ms == first.end_ms


def test_indices_and_timings_are_monotonic():
    chunks = chunk_transcript(segments(*["z" * 250] * 25))
    assert [chunk.index for chunk in chunks] == list(range(len(chunks)))
    for first, second in zip(chunks, chunks[1:]):
        assert second.start_ms >= first.start_ms
        assert second.end_ms > first.end_ms
    for chunk in chunks:
        assert chunk.end_ms > chunk.start_ms


def test_every_segment_reaches_at_least_one_chunk():
    texts = [f"unique-{index}" for index in range(30)]
    joined = " ".join(chunk.text for chunk in chunk_transcript(segments(*texts), max_chars=40))
    for text in texts:
        assert text in joined


def test_oversized_segment_becomes_its_own_chunk():
    long_text = "q" * (MAX_CHUNK_CHARS * 3)
    chunks = chunk_transcript(segments("short", long_text, "tail"))
    assert any(chunk.text == long_text for chunk in chunks), "a segment is never split mid-way"


def test_high_overlap_ratio_still_terminates():
    chunks = chunk_transcript(segments(*["p" * 300] * 12), overlap_ratio=0.99)
    assert len(chunks) > 1
    assert len(chunks) < 100


@pytest.mark.parametrize(
    "kwargs",
    [{"max_chars": 0}, {"max_duration_ms": 0}, {"overlap_ratio": 1.0}, {"overlap_ratio": -0.1}],
)
def test_invalid_limits_are_rejected(kwargs):
    with pytest.raises(ValueError):
        chunk_transcript(segments("text"), **kwargs)


def test_approximated_transcript_is_marked_inexact_and_chunks_normally():
    spans = [(index * 10_000, 10_000) for index in range(6)]
    transcript = approximate(" ".join(f"word{index}" for index in range(60)), spans)
    assert transcript.timestamps_exact is False
    assert len(transcript.segments) == 6
    assert transcript.segments[0].start_ms == 0
    assert transcript.segments[-1].end_ms == 60_000
    chunks = chunk_transcript(transcript)
    assert chunks and chunks[0].start_ms == 0


def test_approximation_keeps_every_word_once():
    spans = [(0, 5_000), (5_000, 15_000), (20_000, 10_000)]
    words = [f"w{index}" for index in range(23)]
    transcript = approximate(" ".join(words), spans)
    assert transcript.text.split() == words


def test_approximation_of_empty_input():
    assert approximate("", [(0, 10_000)]).segments == ()
    assert approximate("text", []).segments == ()
    assert approximate("text", [(0, 0)]).segments == ()


def test_transcript_text_joins_segments():
    assert segments("first", "second").text == "first second"
