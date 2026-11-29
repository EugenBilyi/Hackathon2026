from __future__ import annotations

import dataclasses
import io
import logging
import os
import subprocess
import threading
import time
import wave
from collections.abc import Callable, Iterable, Mapping
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Any, Protocol
from urllib.parse import urlsplit

import numpy as np

from wearable_backend import enrichment
from wearable_backend.jobs import MAX_ACTIVE_JOBS, JobStore, ValidatedSession

_LOG = logging.getLogger(__name__)

SAMPLE_RATE = 16_000
GAP_MARKER = "[gap]"
DEFAULT_LANGUAGES = ("en", "uk", "ru", "sk")
_LOOPBACK_HOSTS = {"localhost", "127.0.0.1", "::1"}


class SpeechToText(Protocol):
    def transcribe(self, session: ValidatedSession) -> Transcript: ...


@dataclass(frozen=True)
class TranscriptSegment:
    """One recognized phrase; times are milliseconds on the session timeline (manifest `start_ms`)."""

    start_ms: int
    end_ms: int
    text: str


@dataclass(frozen=True)
class Transcript:
    """STT result: timed segments plus where recording time is missing (incomplete sessions)."""

    segments: tuple[TranscriptSegment, ...]
    gaps_ms: tuple[int, ...] = ()
    language: str | None = None
    language_probability: float | None = None
    audio_ms: int = 0

    @property
    def text(self) -> str:
        """Plain text for the phone, with `[gap]` where recording time is missing."""
        return join_with_gaps(self.segments, self.gaps_ms)


@dataclass(frozen=True)
class SttConfig:
    """STT settings, read from `WEARABLE_STT_*` environment variables (see backend README)."""

    backend: str = "fake"
    model: str = "large-v3-turbo"
    device: str = "auto"
    compute_type: str = "default"
    cpu_threads: int = 0
    beam_size: int = 5
    language: str | None = None
    languages: tuple[str, ...] = DEFAULT_LANGUAGES
    multilingual: bool = False
    prompt: str | None = None
    url: str | None = None
    api_key: str | None = None
    timeout_seconds: float = 600.0

    @classmethod
    def from_env(cls, env: Mapping[str, str] | None = None) -> SttConfig:
        env = os.environ if env is None else env

        def text(name: str) -> str | None:
            value = env.get(name, "").strip()
            return value or None

        languages = text("WEARABLE_STT_LANGUAGES")
        return cls(
            backend=(text("WEARABLE_STT_BACKEND") or "fake").lower(),
            model=text("WEARABLE_STT_MODEL") or cls.model,
            device=text("WEARABLE_STT_DEVICE") or cls.device,
            compute_type=text("WEARABLE_STT_COMPUTE_TYPE") or cls.compute_type,
            cpu_threads=int(text("WEARABLE_STT_CPU_THREADS") or 0),
            beam_size=int(text("WEARABLE_STT_BEAM_SIZE") or 5),
            language=(text("WEARABLE_STT_LANGUAGE") or "").lower() or None,
            languages=DEFAULT_LANGUAGES if languages is None else _parse_languages(languages),
            multilingual=(text("WEARABLE_STT_MULTILINGUAL") or "0").lower() in {"1", "true", "yes"},
            prompt=text("WEARABLE_STT_PROMPT"),
            url=text("WEARABLE_STT_URL"),
            api_key=text("WEARABLE_STT_API_KEY"),
            timeout_seconds=float(text("WEARABLE_STT_TIMEOUT") or 600),
        )


def _parse_languages(raw: str) -> tuple[str, ...]:
    if raw.strip().lower() in {"any", "auto", "*"}:
        return ()
    return tuple(code.strip().lower() for code in raw.split(",") if code.strip())


class FakeSpeechToText:
    def transcribe(self, session: ValidatedSession) -> Transcript:
        end_ms = max((s.start_ms + s.duration_ms for s in session.segments), default=0)
        text = f"Test transcript for {len(session.segments)} segment(s)."
        return Transcript((TranscriptSegment(0, end_ms, text),), audio_ms=end_ms)


def decode_audio_bytes(audio: bytes) -> np.ndarray:
    """Decodes any ffmpeg-readable audio to 16 kHz mono float32, through pipes only (no files)."""
    command = [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin",
        "-i", "pipe:0", "-vn", "-ac", "1", "-ar", str(SAMPLE_RATE), "-f", "f32le", "pipe:1",
    ]
    completed = subprocess.run(command, input=audio, capture_output=True, check=False)
    if completed.returncode != 0:
        detail = completed.stderr.decode("utf-8", "replace").strip() or "unknown error"
        raise RuntimeError(f"ffmpeg decode failed: {detail}")
    return np.frombuffer(completed.stdout, dtype=np.float32)


def session_audio(
    session: ValidatedSession, decode: Callable[[bytes], np.ndarray] = decode_audio_bytes,
) -> tuple[np.ndarray, list[int]]:
    """Joins all segments into one 16 kHz stream on the session timeline.

    Missing time between segments (an incomplete recording) is filled with silence so
    timestamps stay aligned; the start of each such gap is returned in milliseconds.
    Whole-session decoding lets the model keep context across 10-second boundaries.
    """
    parts: list[np.ndarray] = []
    gaps: list[int] = []
    position = 0
    previous_end_ms = 0
    for segment in session.segments:
        # A gap is missing recording time in the manifest; decoded Opus may also be a few
        # milliseconds shorter than its declared duration, which is padded but not marked.
        if segment.start_ms > previous_end_ms:
            gaps.append(previous_end_ms)
        previous_end_ms = segment.start_ms + segment.duration_ms
        start = segment.start_ms * SAMPLE_RATE // 1000
        if start > position:
            parts.append(np.zeros(start - position, dtype=np.float32))
            position = start
        samples = decode(segment.audio)
        parts.append(samples)
        position += samples.size
    if not parts:
        return np.zeros(0, dtype=np.float32), gaps
    return np.concatenate(parts), gaps


def join_with_gaps(segments: Iterable[TranscriptSegment], gaps_ms: Iterable[int]) -> str:
    """Joins segment texts, inserting `[gap]` before the first segment that starts after a gap."""
    words: list[str] = []
    pending = sorted(gaps_ms)
    for segment in segments:
        while pending and pending[0] <= segment.start_ms:
            pending.pop(0)
            words.append(GAP_MARKER)
        cleaned = segment.text.strip()
        if cleaned:
            words.append(cleaned)
    words.extend(GAP_MARKER for _ in pending)
    return " ".join(words)


def _segments(items: Iterable[Any], audio_ms: int) -> tuple[TranscriptSegment, ...]:
    result: list[TranscriptSegment] = []
    for item in items:
        text = str(_field(item, "text", "")).strip()
        if not text:
            continue
        start = round(float(_field(item, "start", 0.0)) * 1000)
        end = round(float(_field(item, "end", 0.0) or 0.0) * 1000)
        result.append(TranscriptSegment(start, max(end, start) if end else audio_ms, text))
    return tuple(result)


def pick_language(probabilities: Iterable[tuple[str, float]], allowed: tuple[str, ...]) -> tuple[str, float] | None:
    """Most likely language within the allowed set; Whisper alone often confuses sk/cs and uk/ru."""
    candidates = [(code, prob) for code, prob in probabilities if not allowed or code in allowed]
    if not candidates:
        return None
    return max(candidates, key=lambda item: item[1])


class FasterWhisperSpeechToText:
    """Local Whisper through faster-whisper (CTranslate2): CPU int8 or CUDA float16.

    The whole session is decoded in memory and transcribed as one stream with VAD.
    Language comes from the session (chosen on the phone), else the forced `language`,
    else Whisper's detection restricted to `languages`, or per-segment detection
    (`multilingual`) for conversations that switch languages.
    """

    def __init__(
        self,
        config: SttConfig | None = None,
        model_factory: Callable[[SttConfig], Any] | None = None,
        decode: Callable[[bytes], np.ndarray] = decode_audio_bytes,
    ) -> None:
        self._config = config or SttConfig(backend="faster-whisper")
        self._decode = decode
        self._model = (model_factory or self._default_factory)(self._config)

    @staticmethod
    def _default_factory(config: SttConfig) -> Any:
        try:
            from faster_whisper import WhisperModel
        except ModuleNotFoundError as exc:  # pragma: no cover - exercised when dependency is absent.
            raise RuntimeError("faster-whisper is not installed. Install it with: pip install faster-whisper") from exc
        device, compute_type = config.device, config.compute_type
        if compute_type == "default":
            # Models are stored as float16; on CPU that falls back to slow float32, so use int8.
            import ctranslate2

            on_gpu = device == "cuda" or (device == "auto" and ctranslate2.get_cuda_device_count() > 0)
            compute_type = "float16" if on_gpu else "int8"
        return WhisperModel(config.model, device=device, compute_type=compute_type, cpu_threads=config.cpu_threads)

    def transcribe(self, session: ValidatedSession) -> Transcript:
        audio, gaps = session_audio(session, self._decode)
        seconds = audio.size / SAMPLE_RATE
        audio_ms = audio.size * 1000 // SAMPLE_RATE
        if audio.size == 0:
            return Transcript((), tuple(gaps))
        started = time.monotonic()
        language, probability = (session.language, None) if session.language else self._choose_language(audio)
        segments, info = self._model.transcribe(
            audio,
            language=language,
            multilingual=self._config.multilingual and language is None,
            beam_size=self._config.beam_size,
            vad_filter=True,
            initial_prompt=self._config.prompt,
        )
        result = _segments(segments, audio_ms)
        if language is None and info is not None:
            language = getattr(info, "language", None)
            probability = getattr(info, "language_probability", None)
        elapsed = time.monotonic() - started
        _LOG.info(
            "Transcribed session %s: %.1f s audio in %.1f s (RTF %.2f), language %s (p=%s), model %s",
            session.session_id, seconds, elapsed, elapsed / seconds if seconds else 0.0, language,
            f"{probability:.2f}" if probability is not None else "n/a", self._config.model,
        )
        return Transcript(result, tuple(gaps), language, probability, audio_ms)

    def _choose_language(self, audio: np.ndarray) -> tuple[str | None, float | None]:
        config = self._config
        if config.language:
            return config.language, None
        if config.multilingual or not config.languages:
            return None, None
        if len(config.languages) == 1:
            return config.languages[0], None
        try:
            _, _, probabilities = self._model.detect_language(
                audio=audio, vad_filter=True, language_detection_segments=3,
            )
        except ValueError:
            # VAD found no speech at all; let transcribe() return its (empty) result.
            return config.languages[0], None
        choice = pick_language(probabilities, config.languages)
        return choice if choice else (None, None)


class RemoteSpeechToText:
    """Client for an OpenAI-compatible `/v1/audio/transcriptions` endpoint we operate ourselves.

    Intended for a GPU Whisper server on the supercomputer (vLLM, speaches/faster-whisper-server
    and similar). Session audio leaves this host as an in-memory 16 kHz WAV over HTTPS or a
    loopback tunnel; see ADR 0039.
    """

    def __init__(
        self,
        config: SttConfig,
        client: Any | None = None,
        decode: Callable[[bytes], np.ndarray] = decode_audio_bytes,
    ) -> None:
        if not config.url:
            raise ValueError("WEARABLE_STT_URL is required for the remote STT backend")
        parts = urlsplit(config.url)
        if parts.scheme != "https" and not (parts.scheme == "http" and parts.hostname in _LOOPBACK_HOSTS):
            raise ValueError("WEARABLE_STT_URL must be https:// or a loopback http:// tunnel")
        self._config = config
        self._decode = decode
        self._endpoint = config.url.rstrip("/") + "/v1/audio/transcriptions"
        if client is None:
            import httpx

            client = httpx.Client(timeout=config.timeout_seconds)
        self._client = client

    def transcribe(self, session: ValidatedSession) -> Transcript:
        audio, gaps = session_audio(session, self._decode)
        seconds = audio.size / SAMPLE_RATE
        audio_ms = audio.size * 1000 // SAMPLE_RATE
        if audio.size == 0:
            return Transcript((), tuple(gaps))
        data = {"model": self._config.model, "response_format": "verbose_json"}
        language = session.language or self._config.language
        if language:
            data["language"] = language
        if self._config.prompt:
            data["prompt"] = self._config.prompt
        headers = {"Authorization": f"Bearer {self._config.api_key}"} if self._config.api_key else {}
        response = self._client.post(
            self._endpoint, data=data, files={"file": ("session.wav", to_wav_bytes(audio), "audio/wav")},
            headers=headers,
        )
        response.raise_for_status()
        body = response.json()
        segments = body.get("segments")
        if not (isinstance(segments, list) and segments):
            segments = [{"start": 0.0, "end": 0.0, "text": body.get("text", "")}]
        result = _segments(segments, audio_ms)
        language = body.get("language") or language
        _LOG.info("Transcribed session %s remotely: %.1f s audio, language %s", session.session_id, seconds, language)
        return Transcript(result, tuple(gaps), language, None, audio_ms)


def to_wav_bytes(audio: np.ndarray) -> bytes:
    pcm = (np.clip(audio, -1.0, 1.0) * 32767).astype("<i2").tobytes()
    stream = io.BytesIO()
    with wave.open(stream, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(SAMPLE_RATE)
        wav.writeframes(pcm)
    return stream.getvalue()


def _field(item: Any, name: str, default: Any) -> Any:
    if isinstance(item, dict):
        return item.get(name, default)
    return getattr(item, name, default)


def build_stt(config: SttConfig) -> SpeechToText:
    if config.backend == "faster-whisper":
        _LOG.info(
            "Using Faster-Whisper STT: model %s, device %s, compute %s, languages %s%s",
            config.model, config.device, config.compute_type, config.language or ",".join(config.languages) or "any",
            " (per-segment)" if config.multilingual else "",
        )
        return FasterWhisperSpeechToText(config)
    if config.backend == "remote":
        _LOG.info("Using remote STT at %s, model %s", config.url, config.model)
        return RemoteSpeechToText(config)
    if config.backend != "fake":
        raise ValueError(f"Unknown WEARABLE_STT_BACKEND: {config.backend}")
    _LOG.info("Using fake STT backend")
    return FakeSpeechToText()


def default_stt() -> SpeechToText:
    return build_stt(SttConfig.from_env())


# Receives the full STT result: timed segments, language, gaps.
# Also receives the enrichment when it completed (ADR 0046), so memory stores the summary with the text.
CompletionHook = Callable[[ValidatedSession, Transcript, Any], None]


class JobRunner:
    """Runs transcription off the request thread; session audio lives only in this process."""

    def __init__(self, store: JobStore, stt: SpeechToText, enricher: Any | None = None,
                 on_completed: CompletionHook | None = None) -> None:
        self._store = store
        self._stt = stt
        self._enricher = enricher
        self._on_completed = on_completed
        self._stores = enrichment.shop_stores() if enricher is not None else ()
        self._executor = ThreadPoolExecutor(max_workers=MAX_ACTIVE_JOBS, thread_name_prefix="stt")
        self._closed = threading.Event()

    def submit(self, session: ValidatedSession) -> None:
        self._executor.submit(self._run, session)

    def close(self) -> None:
        self._closed.set()
        self._executor.shutdown(wait=True, cancel_futures=True)

    def _run(self, session: ValidatedSession) -> None:
        if self._closed.is_set():
            return
        self._store.mark_processing(session.session_id)
        try:
            transcript = self._stt.transcribe(session)
        except Exception:
            _LOG.exception("Transcription failed for job %s", session.session_id)
            self._store.fail(session.session_id)
            return
        # The job store keeps plain text for the phone. The timed segments and the
        # language go to session memory through the hook (roadmap 5.4).
        if self._enricher is None:
            status = enrichment.DISABLED
        elif not enrichment.has_speech(transcript):
            status = enrichment.SKIPPED
        else:
            status = enrichment.PENDING
        # The transcript is published first: the phone shows it at once and waits for enrichment.
        self._store.complete(session.session_id, transcript.text, status)
        if session.recorded_at is None:
            # Phones before ADR 0046 send no recording time; the upload moment minus the audio is close enough.
            session = dataclasses.replace(
                session, recorded_at=datetime.now().astimezone() - timedelta(milliseconds=transcript.audio_ms or 0),
            )
        result = self._enrich(session, transcript) if status == enrichment.PENDING else None
        if self._on_completed is None:
            return
        # Runs after the result is stored (and after enrichment, which the phone waits for),
        # so the phone gets its transcript whatever the hook does. A failure is logged by
        # class name only: the hook handles transcript text, and a message could carry it.
        try:
            self._on_completed(session, transcript, result)
        except Exception as error:
            _LOG.warning("Post-completion hook failed for job %s: %s", session.session_id, type(error).__name__)

    def _enrich(self, session: ValidatedSession, transcript: Transcript) -> Any:
        session_id = session.session_id
        started = time.monotonic()
        try:
            result = self._enricher.enrich(enrichment.request_for(transcript, session.recorded_at, self._stores))
        except Exception as error:
            # Never log transcript content; the provider error type is enough to diagnose.
            _LOG.warning("Enrichment failed for job %s after %.1f s: %s", session_id,
                         time.monotonic() - started, type(error).__name__)
            self._store.finish_enrichment(session_id, enrichment.FAILED)
            return None
        _LOG.info("Enriched job %s in %.1f s: %d action items, %d topics", session_id,
                  time.monotonic() - started, len(result.action_items), len(result.topics))
        try:
            stored = enrichment.stored_json(result, self._stores)
        except Exception as error:
            # A catalog problem must not cost the summary; the carts are simply left out.
            _LOG.warning("Cart building failed for job %s: %s", session_id, type(error).__name__)
            stored = enrichment.stored_json(result)
        self._store.finish_enrichment(session_id, enrichment.COMPLETED, stored)
        return result
