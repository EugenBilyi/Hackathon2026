import subprocess
import tempfile
from pathlib import Path

import httpx
import numpy as np
import pytest

from wearable_backend.bench import word_error_rate
from wearable_backend.jobs import Segment, ValidatedSession
from wearable_backend.stt import (
    SAMPLE_RATE,
    FakeSpeechToText,
    FasterWhisperSpeechToText,
    RemoteSpeechToText,
    SttConfig,
    Transcript,
    TranscriptSegment,
    build_stt,
    decode_audio_bytes,
    join_with_gaps,
    pick_language,
    session_audio,
)

SESSION = "550e8400-e29b-41d4-a716-446655440000"


def session(*segments: Segment, incomplete: bool = False) -> ValidatedSession:
    return ValidatedSession(SESSION, incomplete, segments)


def fake_decode(audio: bytes) -> np.ndarray:
    """Test audio is `b"<seconds>"`: one second of samples per unit."""
    return np.full(int(float(audio.decode()) * SAMPLE_RATE), 0.1, dtype=np.float32)


class FakeInfo:
    language = "en"
    language_probability = 0.9


class FakeModel:
    def __init__(self, probabilities=None, segments=None) -> None:
        self.probabilities = probabilities or [("cs", 0.6), ("sk", 0.3), ("ru", 0.1)]
        self.segments = segments or [
            {"start": 0.0, "end": 9.5, "text": " hello "}, {"start": 12.0, "end": 14.25, "text": "world"},
        ]
        self.transcribe_calls: list[dict] = []
        self.detect_calls = 0

    def detect_language(self, audio, **kwargs):
        self.detect_calls += 1
        return self.probabilities[0][0], self.probabilities[0][1], self.probabilities

    def transcribe(self, audio, **kwargs):
        self.transcribe_calls.append({"samples": audio.size, **kwargs})
        return iter(self.segments), FakeInfo()


def whisper(config: SttConfig, model: FakeModel) -> FasterWhisperSpeechToText:
    return FasterWhisperSpeechToText(config, model_factory=lambda _: model, decode=fake_decode)


def test_config_reads_environment_with_multilingual_defaults() -> None:
    config = SttConfig.from_env({})
    assert (config.backend, config.model, config.languages) == ("fake", "large-v3-turbo", ("en", "uk", "ru", "sk"))
    config = SttConfig.from_env({
        "WEARABLE_STT_BACKEND": "Faster-Whisper", "WEARABLE_STT_MODEL": "small", "WEARABLE_STT_LANGUAGE": "UK",
        "WEARABLE_STT_LANGUAGES": "sk, cs", "WEARABLE_STT_MULTILINGUAL": "true", "WEARABLE_STT_DEVICE": "cuda",
    })
    assert (config.backend, config.model, config.language, config.languages, config.multilingual, config.device) == (
        "faster-whisper", "small", "uk", ("sk", "cs"), True, "cuda",
    )
    assert SttConfig.from_env({"WEARABLE_STT_LANGUAGES": "any"}).languages == ()


def test_build_stt_rejects_unknown_backend() -> None:
    assert isinstance(build_stt(SttConfig()), FakeSpeechToText)
    with pytest.raises(ValueError):
        build_stt(SttConfig(backend="deepgram"))


def test_whole_session_is_transcribed_once_with_context_across_segments() -> None:
    model = FakeModel()
    stt = whisper(SttConfig(backend="faster-whisper"), model)
    result = stt.transcribe(session(Segment(0, 0, 10_000, b"10"), Segment(1, 10_000, 10_000, b"10")))
    assert result.text == "hello world"
    assert result.segments == (TranscriptSegment(0, 9_500, "hello"), TranscriptSegment(12_000, 14_250, "world"))
    assert result.audio_ms == 20_000
    assert len(model.transcribe_calls) == 1
    call = model.transcribe_calls[0]
    assert call["samples"] == 20 * SAMPLE_RATE
    assert call["vad_filter"] is True and call["beam_size"] == 5


def test_language_detection_is_restricted_to_allowed_languages() -> None:
    model = FakeModel(probabilities=[("cs", 0.6), ("sk", 0.3), ("ru", 0.1)])
    result = whisper(SttConfig(backend="faster-whisper"), model).transcribe(session(Segment(0, 0, 5_000, b"5")))
    assert model.transcribe_calls[0]["language"] == "sk"
    assert (result.language, result.language_probability) == ("sk", 0.3)


def test_forced_language_skips_detection() -> None:
    model = FakeModel()
    whisper(SttConfig(backend="faster-whisper", language="uk"), model).transcribe(session(Segment(0, 0, 5_000, b"5")))
    assert model.detect_calls == 0
    assert model.transcribe_calls[0]["language"] == "uk"


def test_language_chosen_on_phone_overrides_detection_and_config() -> None:
    model = FakeModel()
    stt = whisper(SttConfig(backend="faster-whisper", language="ru"), model)
    result = stt.transcribe(ValidatedSession(SESSION, False, (Segment(0, 0, 5_000, b"5"),), language="sk"))
    assert model.detect_calls == 0
    assert model.transcribe_calls[0]["language"] == "sk"
    assert result.language == "sk"


def test_multilingual_mode_detects_language_per_segment() -> None:
    model = FakeModel()
    result = whisper(SttConfig(backend="faster-whisper", multilingual=True), model).transcribe(
        session(Segment(0, 0, 5_000, b"5")),
    )
    call = model.transcribe_calls[0]
    assert model.detect_calls == 0
    assert call["language"] is None and call["multilingual"] is True
    assert result.language == "en"


def test_incomplete_session_keeps_timeline_and_marks_gap() -> None:
    model = FakeModel(segments=[{"start": 1.0, "text": "before"}, {"start": 31.0, "text": "after"}])
    stt = whisper(SttConfig(backend="faster-whisper", language="ru"), model)
    result = stt.transcribe(session(Segment(0, 0, 10_000, b"10"), Segment(3, 30_000, 10_000, b"10"), incomplete=True))
    assert result.text == "before [gap] after"
    assert result.gaps_ms == (10_000,)
    assert [segment.start_ms for segment in result.segments] == [1_000, 31_000]
    assert model.transcribe_calls[0]["samples"] == 40 * SAMPLE_RATE


def test_session_audio_pads_gaps_with_silence() -> None:
    audio, gaps = session_audio(session(Segment(0, 0, 1_000, b"1"), Segment(2, 2_000, 1_000, b"1")), fake_decode)
    assert audio.size == 3 * SAMPLE_RATE
    assert gaps == [1_000]
    assert not audio[SAMPLE_RATE:2 * SAMPLE_RATE].any()


def test_slightly_short_decoded_segment_is_not_a_gap() -> None:
    audio, gaps = session_audio(session(Segment(0, 0, 1_000, b"0.98"), Segment(1, 1_000, 1_000, b"1")), fake_decode)
    assert gaps == []
    assert audio.size == 2 * SAMPLE_RATE


def test_join_with_gaps_marks_trailing_gap() -> None:
    assert join_with_gaps([TranscriptSegment(0, 1_000, "a")], [10_000]) == "a [gap]"
    assert Transcript((), (0,)).text == "[gap]"


def test_fake_stt_returns_one_segment_over_the_session() -> None:
    result = FakeSpeechToText().transcribe(session(Segment(0, 0, 10_000, b""), Segment(1, 10_000, 4_000, b"")))
    assert result.segments == (TranscriptSegment(0, 14_000, "Test transcript for 2 segment(s)."),)


def test_pick_language_without_allowed_list_uses_all() -> None:
    assert pick_language([("cs", 0.6), ("sk", 0.3)], ()) == ("cs", 0.6)
    assert pick_language([("de", 1.0)], ("en",)) is None


def ogg_opus(seconds: float, frequency: int = 440) -> bytes:
    command = [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
        f"sine=frequency={frequency}:duration={seconds}:sample_rate=48000",
        "-c:a", "libopus", "-b:a", "24k", "-f", "ogg", "pipe:1",
    ]
    return subprocess.run(command, capture_output=True, check=True).stdout


def test_real_ogg_opus_decodes_through_pipes_without_temp_files(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(tempfile, "tempdir", str(tmp_path))
    model = FakeModel()
    stt = FasterWhisperSpeechToText(SttConfig(backend="faster-whisper", language="en"), model_factory=lambda _: model)
    stt.transcribe(session(Segment(0, 0, 2_000, ogg_opus(2.0)), Segment(1, 2_000, 1_000, ogg_opus(1.0))))
    samples = model.transcribe_calls[0]["samples"]
    assert abs(samples - 3 * SAMPLE_RATE) < SAMPLE_RATE // 10
    assert list(tmp_path.iterdir()) == []


def test_decode_failure_raises_and_leaves_no_files(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(tempfile, "tempdir", str(tmp_path))
    with pytest.raises(RuntimeError, match="ffmpeg decode failed"):
        decode_audio_bytes(b"not audio")
    assert list(tmp_path.iterdir()) == []


def test_remote_adapter_posts_in_memory_wav_and_reads_segments() -> None:
    seen: dict = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["url"] = str(request.url)
        seen["auth"] = request.headers.get("authorization")
        seen["body"] = request.content
        return httpx.Response(200, json={
            "text": "ignored", "language": "slovak",
            "segments": [{"start": 0.0, "end": 0.9, "text": "dobrý deň"}, {"start": 3.0, "end": 3.8, "text": "ako sa máš"}],
        })

    config = SttConfig(backend="remote", url="https://gpu.example:9000/", api_key="k", language="sk", model="large-v3")
    stt = RemoteSpeechToText(config, client=httpx.Client(transport=httpx.MockTransport(handler)), decode=fake_decode)
    result = stt.transcribe(session(Segment(0, 0, 1_000, b"1"), Segment(2, 2_000, 2_000, b"2"), incomplete=True))
    assert seen["url"] == "https://gpu.example:9000/v1/audio/transcriptions"
    assert seen["auth"] == "Bearer k"
    assert b"RIFF" in seen["body"] and b'name="language"\r\n\r\nsk' in seen["body"]
    assert result.text == "dobrý deň [gap] ako sa máš"
    assert result.segments[1] == TranscriptSegment(3_000, 3_800, "ako sa máš")
    assert result.language == "slovak"


def test_remote_adapter_requires_https_or_loopback() -> None:
    with pytest.raises(ValueError):
        RemoteSpeechToText(SttConfig(backend="remote", url="http://10.0.0.5:9000"))
    RemoteSpeechToText(SttConfig(backend="remote", url="http://127.0.0.1:9000"), client=object())


def test_word_error_rate_normalizes_case_punctuation_and_yo() -> None:
    assert word_error_rate("Привет, всё хорошо!", "привет все хорошо") == 0.0
    assert word_error_rate("one two three four", "one too three") == pytest.approx(0.5)
