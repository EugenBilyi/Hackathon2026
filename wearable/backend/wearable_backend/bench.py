"""`wearable-stt-bench`: compare STT settings on local recordings, with optional WER.

Each input is a session ZIP (as uploaded by the phone) or any audio file ffmpeg can read.
Settings come from the same `WEARABLE_STT_*` variables as the server; flags override them.
Transcripts are printed to the terminal only; nothing is written to disk.
"""
from __future__ import annotations

import argparse
import dataclasses
import re
import sys
import time
import unicodedata
import uuid
from pathlib import Path

from wearable_backend.jobs import Segment, ValidatedSession, validate_session_archive
from wearable_backend.stt import FasterWhisperSpeechToText, RemoteSpeechToText, SttConfig, _parse_languages


def word_error_rate(reference: str, hypothesis: str) -> float:
    ref, hyp = _words(reference), _words(hypothesis)
    if not ref:
        return 0.0 if not hyp else 1.0
    previous = list(range(len(hyp) + 1))
    for i, ref_word in enumerate(ref, start=1):
        current = [i] + [0] * len(hyp)
        for j, hyp_word in enumerate(hyp, start=1):
            current[j] = min(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + (ref_word != hyp_word))
        previous = current
    return previous[-1] / len(ref)


def _words(text: str) -> list[str]:
    text = unicodedata.normalize("NFKC", text).lower().replace("ё", "е").replace("’", "'")
    text = text.replace("[gap]", " ")
    return re.findall(r"[\w']+", text)


def load_session(path: Path) -> ValidatedSession:
    data = path.read_bytes()
    if path.suffix.lower() == ".zip":
        return validate_session_archive(data)
    return ValidatedSession(str(uuid.uuid4()), False, (Segment(0, 0, 0, data),))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="wearable-stt-bench", description=__doc__.splitlines()[0])
    parser.add_argument("inputs", nargs="+", type=Path, help="Session ZIP or audio files.")
    parser.add_argument("--backend", choices=["faster-whisper", "remote"])
    parser.add_argument("--model")
    parser.add_argument("--device")
    parser.add_argument("--compute-type")
    parser.add_argument("--language", help="Force one language code, e.g. uk.")
    parser.add_argument("--languages", help="Allowed languages for detection, e.g. en,uk,ru,sk, or 'any'.")
    parser.add_argument("--multilingual", action="store_true", help="Detect language per segment.")
    parser.add_argument("--references", type=Path, help="Directory with <input stem>.txt reference transcripts.")
    args = parser.parse_args(argv)

    config = SttConfig.from_env()
    overrides = {
        "backend": args.backend, "model": args.model, "device": args.device,
        "compute_type": args.compute_type, "language": args.language,
    }
    config = dataclasses.replace(config, **{k: v for k, v in overrides.items() if v})
    if args.languages:
        config = dataclasses.replace(config, languages=_parse_languages(args.languages))
    if args.multilingual:
        config = dataclasses.replace(config, multilingual=True)
    if config.backend not in {"faster-whisper", "remote"}:
        config = dataclasses.replace(config, backend="faster-whisper")

    loaded = time.monotonic()
    stt = FasterWhisperSpeechToText(config) if config.backend == "faster-whisper" else RemoteSpeechToText(config)
    print(f"model {config.model} ({config.backend}, {config.device}/{config.compute_type}) "
          f"loaded in {time.monotonic() - loaded:.1f} s")

    total_audio = total_time = 0.0
    errors: list[float] = []
    for path in args.inputs:
        started = time.monotonic()
        result = stt.transcribe(load_session(path))
        elapsed = time.monotonic() - started
        seconds = result.audio_ms / 1000
        total_audio += seconds
        total_time += elapsed
        rtf = elapsed / seconds if seconds else 0.0
        probability = f" p={result.language_probability:.2f}" if result.language_probability is not None else ""
        line = f"{path.name}: {seconds:.1f} s, {elapsed:.1f} s, RTF {rtf:.2f}, lang {result.language}{probability}"
        reference = args.references / f"{path.stem}.txt" if args.references else None
        if reference and reference.exists():
            wer = word_error_rate(reference.read_text(encoding="utf-8"), result.text)
            errors.append(wer)
            line += f", WER {wer:.1%}"
        print(line)
        print(f"  {result.text}")
    if total_audio:
        summary = f"total: {total_audio:.1f} s audio in {total_time:.1f} s, RTF {total_time / total_audio:.2f}"
        if errors:
            summary += f", mean WER {sum(errors) / len(errors):.1%}"
        print(summary)
    return 0


if __name__ == "__main__":
    sys.exit(main())
