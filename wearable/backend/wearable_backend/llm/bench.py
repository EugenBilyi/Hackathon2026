"""`wearable-llm-bench`: run transcript enrichment on sample transcripts and print timing and tokens.

Each input is a JSON file with the `POST /enrich` body or a plain-text transcript.
Settings come from the same environment and `backend/.env` as the server
(`WEARABLE_LLM_BACKEND`, `PERUN_*`, `LOCAL_LLM_*`); flags override them.
Results are printed to the terminal only; nothing is written to disk.
"""
from __future__ import annotations

import argparse
import dataclasses
import os
import sys
from pathlib import Path

from pydantic import ValidationError

from wearable_backend.llm.client import PROMPT_VERSION, LlmEnricher, LlmError, dumps
from wearable_backend.llm.config import LlmConfigurationError, LlmSettings, load_backend_dotenv
from wearable_backend.llm.models import EnrichmentRequest


def load_request(path: Path) -> EnrichmentRequest:
    text = path.read_text(encoding="utf-8")
    if path.suffix.lower() == ".json":
        return EnrichmentRequest.model_validate_json(text)
    return EnrichmentRequest(transcript=text.strip())


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="wearable-llm-bench", description=__doc__.splitlines()[0])
    parser.add_argument("inputs", nargs="+", type=Path, help="Request JSON or plain-text transcript files.")
    parser.add_argument("--backend", choices=["perun", "local"], help="Override WEARABLE_LLM_BACKEND.")
    parser.add_argument("--model", help="Override the model name.")
    args = parser.parse_args(argv)
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    load_backend_dotenv()
    env = dict(os.environ)
    if args.backend:
        env["WEARABLE_LLM_BACKEND"] = args.backend
    try:
        settings = LlmSettings.from_env(env)
    except LlmConfigurationError as error:
        print(f"configuration error: {error}", file=sys.stderr)
        return 2
    if args.model:
        settings = dataclasses.replace(settings, model=args.model)
    enricher = LlmEnricher.from_settings(settings)
    print(f"{settings.provider} model {settings.model} at {settings.base_url}, prompt {PROMPT_VERSION}")

    failures = 0
    total_seconds = 0.0
    for path in args.inputs:
        try:
            result, usage = enricher.enrich_with_usage(load_request(path))
        except (LlmError, ValidationError, OSError) as error:
            failures += 1
            print(f"{path.name}: FAILED: {error}")
            continue
        total_seconds += usage.seconds
        print(f"{path.name}: {usage.seconds:.1f} s, {usage.prompt_tokens} prompt + "
              f"{usage.completion_tokens} completion tokens, {len(result.action_items)} action item(s)")
        print(dumps(result))
    print(f"total: {len(args.inputs) - failures} ok, {failures} failed, {total_seconds:.1f} s")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
