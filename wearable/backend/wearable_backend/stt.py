from __future__ import annotations

import logging
import os
import subprocess
import tempfile
import threading
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any, Callable, Protocol

from wearable_backend.jobs import MAX_ACTIVE_JOBS, JobStore, ValidatedSession

_LOG = logging.getLogger(__name__)


class SpeechToText(Protocol):
    def transcribe(self, session: ValidatedSession) -> str: ...


class FakeSpeechToText:
    def transcribe(self, session: ValidatedSession) -> str:
        return f"Test transcript for {len(session.segments)} segment(s)."


class FasterWhisperSpeechToText:
    """Offline STT adapter backed by faster-whisper.

    Each Ogg/Opus segment is written to a temp file and transcribed in sequence.
    This keeps the production contract: the backend receives validated ZIP archives,
    performs transcription server-side, and stores only text in SQLite.
    """

    def __init__(
        self,
        model_size: str = "tiny",
        device: str = "cpu",
        compute_type: str = "int8",
        model_dir: str | os.PathLike[str] | None = None,
        model_factory: Callable[..., Any] | None = None,
        temp_dir: str | os.PathLike[str] | None = None,
    ) -> None:
        self._model_size = model_size
        self._device = device
        self._compute_type = compute_type
        self._model_dir = str(model_dir) if model_dir is not None else None
        self._temp_dir = Path(temp_dir) if temp_dir is not None else Path(tempfile.gettempdir())
        self._model_factory = model_factory or self._default_factory
        self._model = self._model_factory(
            model_size=model_size,
            device=device,
            compute_type=compute_type,
            model_dir=self._model_dir,
        )

    @staticmethod
    def _default_factory(**kwargs: Any) -> Any:
        try:
            from faster_whisper import WhisperModel
        except ModuleNotFoundError as exc:  # pragma: no cover - exercised when dependency is absent.
            raise RuntimeError(
                "faster-whisper is not installed. Install it with: pip install faster-whisper",
            ) from exc
        return WhisperModel(
            kwargs["model_size"],
            device=kwargs["device"],
            compute_type=kwargs["compute_type"],
            download_root=kwargs["model_dir"],
        )

    def transcribe(self, session: ValidatedSession) -> str:
        if not session.segments:
            return ""
        parts: list[str] = []
        for segment in session.segments:
            wav_bytes = self._to_wav(segment.audio)
            wav_path = self._temp_dir / f"segment-{segment.index:06d}.wav"
            wav_path.write_bytes(wav_bytes)
            result = self._model.transcribe(str(wav_path), beam_size=5, temperature=0.0)
            sequence = result[0] if isinstance(result, tuple) else result
            extracted: list[str] = []
            for item in sequence:
                if isinstance(item, dict):
                    text = item.get("text")
                else:
                    text = getattr(item, "text", None)
                if isinstance(text, str):
                    cleaned = text.strip()
                    if cleaned:
                        extracted.append(cleaned)
            excerpt = " ".join(extracted)
            if excerpt:
                parts.append(excerpt.strip())
        return " ".join(part for part in parts if part)

    def _to_wav(self, audio: bytes) -> bytes:
        command = [
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-i",
            "pipe:0",
            "-vn",
            "-acodec",
            "pcm_s16le",
            "-ar",
            "16000",
            "-ac",
            "1",
            "-f",
            "wav",
            "pipe:1",
        ]
        completed = subprocess.run(command, input=audio, capture_output=True, check=False)
        if completed.returncode != 0:
            raise RuntimeError(f"ffmpeg conversion failed: {completed.stderr.decode('utf-8', 'replace').strip() or 'unknown error'}")
        return completed.stdout


def default_stt() -> SpeechToText:
    backend = os.environ.get("WEARABLE_STT_BACKEND", "fake").lower()
    if backend == "faster-whisper":
        _LOG.info("Using Faster-Whisper STT backend")
        return FasterWhisperSpeechToText()
    _LOG.info("Using fake STT backend (WEARABLE_STT_BACKEND=%s)", backend)
    return FakeSpeechToText()


CompletionHook = Callable[[ValidatedSession, str], None]


class JobRunner:
    """Runs transcription off the request thread; session audio lives only in this process."""

    def __init__(self, store: JobStore, stt: SpeechToText, on_completed: CompletionHook | None = None) -> None:
        self._store = store
        self._stt = stt
        self._on_completed = on_completed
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
            result = self._stt.transcribe(session)
        except Exception:
            _LOG.exception("Transcription failed for job %s", session.session_id)
            self._store.fail(session.session_id)
            return
        self._store.complete(session.session_id, result)
        if self._on_completed is None:
            return
        # Runs after the result is stored, so the phone gets its transcript
        # whatever the hook does. A failure is logged by class name only: the
        # hook handles transcript text, and a message could carry it.
        try:
            self._on_completed(session, result)
        except Exception as error:
            _LOG.warning("Post-completion hook failed for job %s: %s", session.session_id, type(error).__name__)
