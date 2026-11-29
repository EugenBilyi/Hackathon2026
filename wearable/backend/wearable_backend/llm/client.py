from __future__ import annotations

import json
import logging
import time
from dataclasses import dataclass
from importlib.resources import files
from typing import Any, Protocol, TypeVar

from openai import OpenAI, OpenAIError
from pydantic import BaseModel, ValidationError

from wearable_backend.llm.config import LlmSettings
from wearable_backend.llm.models import Enrichment, EnrichmentRequest

_LOG = logging.getLogger(__name__)

PROMPT_VERSION = "enrichment.v3"


class EnrichmentProvider(Protocol):
    @property
    def model(self) -> str: ...

    def enrich(self, request: EnrichmentRequest) -> Enrichment: ...


class LlmError(RuntimeError):
    pass


class LlmResponseError(LlmError):
    pass


@dataclass(frozen=True)
class Usage:
    prompt_tokens: int | None
    completion_tokens: int | None
    seconds: float


def load_prompt(version: str = PROMPT_VERSION) -> str:
    return files("wearable_backend.llm.prompts").joinpath(f"{version}.txt").read_text(encoding="utf-8")


def render_transcript(request: EnrichmentRequest) -> str:
    """User message for the model. Segments carry the text once, with times the model can cite."""
    lines = []
    if request.recorded_at is not None:
        lines.append(f"Recorded at: {request.recorded_at.isoformat(timespec='minutes')} ({request.recorded_at:%A})")
    if request.language:
        lines.append(f"Language: {request.language}")
    if request.stores:
        lines.append("Stores: " + "; ".join(request.stores))
    if request.segments:
        lines.append("Transcript segments, one per line as [start_ms-end_ms] text:")
        gaps = sorted(gap for gap in request.gaps_ms if gap >= 0)
        for segment in request.segments:
            while gaps and gaps[0] <= segment.start_ms:
                gaps.pop(0)
                lines.append("[gap]")
            lines.append(f"[{segment.start_ms}-{segment.end_ms}] {' '.join(segment.text.split())}")
        lines.extend("[gap]" for _ in gaps)
    else:
        lines.append("Transcript (no segment times):")
        lines.append(request.transcript)
    return "\n".join(lines)


class LlmEnricher:
    """Transcript enrichment through any OpenAI-compatible chat API (PERUN or a local fallback)."""

    def __init__(self, client: Any, model: str, prompt: str, reasoning_effort: str | None = "low") -> None:
        self._client = client
        self._model = model
        self._prompt = prompt
        self._reasoning_effort = reasoning_effort

    @classmethod
    def from_settings(cls, settings: LlmSettings, max_retries: int = 5) -> LlmEnricher:
        client = OpenAI(
            base_url=settings.base_url,
            api_key=settings.api_key,
            max_retries=max_retries,
            timeout=settings.timeout_seconds,
        )
        _LOG.info("Using %s LLM at %s, model %s, prompt %s",
                  settings.provider, settings.base_url, settings.model, PROMPT_VERSION)
        return cls(client, settings.model, load_prompt(), settings.reasoning_effort)

    @classmethod
    def from_env(cls) -> LlmEnricher:
        return cls.from_settings(LlmSettings.from_env())

    @property
    def model(self) -> str:
        return self._model

    def enrich(self, request: EnrichmentRequest) -> Enrichment:
        return self.enrich_with_usage(request)[0]

    def enrich_with_usage(self, request: EnrichmentRequest) -> tuple[Enrichment, Usage]:
        enrichment, usage = self.complete_json(self._prompt, render_transcript(request), Enrichment, "meeting_enrichment")
        # Token counts and timing only: transcripts and model output never go to the log.
        _LOG.info(
            "Enriched transcript: model %s, %d segment(s), %s prompt + %s completion tokens, %.1f s",
            self._model, len(request.segments), usage.prompt_tokens, usage.completion_tokens, usage.seconds,
        )
        return enrichment, usage

    def complete_json(self, system: str, user: str, schema: type[_Model], name: str) -> tuple[_Model, Usage]:
        """One chat call whose answer must validate against `schema` (enrichment, recap, automations)."""
        options: dict[str, Any] = {}
        if self._reasoning_effort:
            options["reasoning_effort"] = self._reasoning_effort
        started = time.monotonic()
        try:
            completion = self._client.chat.completions.create(
                model=self._model,
                messages=[{"role": "system", "content": system}, {"role": "user", "content": user}],
                response_format={
                    "type": "json_schema",
                    "json_schema": {"name": name, "strict": True, "schema": strict_schema(schema)},
                },
                **options,
            )
        except OpenAIError as error:
            raise LlmError(f"LLM request failed: {type(error).__name__}") from error
        usage = _usage(completion, time.monotonic() - started)
        content = completion.choices[0].message.content if completion.choices else None
        if not isinstance(content, str) or not content.strip():
            raise LlmResponseError("LLM returned an empty response")
        try:
            return schema.model_validate_json(_strip_code_fence(content)), usage
        except ValidationError as error:
            raise LlmResponseError(f"LLM returned invalid {name} JSON") from error


_Model = TypeVar("_Model", bound=BaseModel)


def strict_schema(model: type[BaseModel]) -> dict[str, Any]:
    """JSON schema with every property required, as strict structured output expects.

    Fields with defaults (such as `suggested_actions`, optional for older stored results)
    are still required from the model, so it always answers them explicitly.
    """
    schema = model.model_json_schema()

    def walk(node: Any) -> None:
        if isinstance(node, dict):
            if node.get("type") == "object" and "properties" in node:
                node["required"] = list(node["properties"])
                for value in node["properties"].values():
                    value.pop("default", None)
            for value in node.values():
                walk(value)
        elif isinstance(node, list):
            for value in node:
                walk(value)

    walk(schema)
    return schema


def _usage(completion: Any, seconds: float) -> Usage:
    usage = getattr(completion, "usage", None)
    return Usage(
        prompt_tokens=getattr(usage, "prompt_tokens", None),
        completion_tokens=getattr(usage, "completion_tokens", None),
        seconds=seconds,
    )


def _strip_code_fence(content: str) -> str:
    """Small local models sometimes wrap JSON in a Markdown fence despite the schema."""
    text = content.strip()
    if text.startswith("```") and text.endswith("```"):
        text = text.split("\n", 1)[1] if "\n" in text else ""
        text = text.rsplit("```", 1)[0]
    return text.strip()


def dumps(enrichment: Enrichment) -> str:
    return json.dumps(enrichment.model_dump(mode="json"), ensure_ascii=False, indent=2)
