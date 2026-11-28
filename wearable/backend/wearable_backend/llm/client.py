from __future__ import annotations

import json
from importlib.resources import files
from typing import Any, Protocol

from openai import OpenAI, OpenAIError
from pydantic import ValidationError

from wearable_backend.llm.config import Settings
from wearable_backend.llm.models import Enrichment, EnrichmentRequest


class EnrichmentProvider(Protocol):
    @property
    def model(self) -> str: ...

    def enrich(self, request: EnrichmentRequest) -> Enrichment: ...


class PerunError(RuntimeError):
    pass


class PerunResponseError(PerunError):
    pass


class PerunEnricher:
    def __init__(self, client: Any, model: str, prompt: str) -> None:
        self._client = client
        self._model = model
        self._prompt = prompt

    @classmethod
    def from_env(cls) -> PerunEnricher:
        settings = Settings.from_env()
        client = OpenAI(
            base_url=settings.base_url,
            api_key=settings.api_key,
            max_retries=5,
            timeout=settings.timeout_seconds,
        )
        prompt_path = files("wearable_backend.llm.prompts").joinpath("enrichment.v1.txt")
        return cls(client, settings.model, prompt_path.read_text(encoding="utf-8"))

    @property
    def model(self) -> str:
        return self._model

    def enrich(self, request: EnrichmentRequest) -> Enrichment:
        payload = request.model_dump(mode="json")
        try:
            completion = self._client.chat.completions.create(
                model=self._model,
                messages=[
                    {"role": "system", "content": self._prompt},
                    {
                        "role": "user",
                        "content": json.dumps(payload, ensure_ascii=False, separators=(",", ":")),
                    },
                ],
                response_format={
                    "type": "json_schema",
                    "json_schema": {
                        "name": "meeting_enrichment",
                        "strict": True,
                        "schema": Enrichment.model_json_schema(),
                    },
                },
                reasoning_effort="low",
            )
        except OpenAIError as error:
            raise PerunError("PERUN request failed") from error
        content = completion.choices[0].message.content if completion.choices else None
        if not isinstance(content, str) or not content.strip():
            raise PerunResponseError("PERUN returned an empty response")
        try:
            return Enrichment.model_validate_json(content)
        except ValidationError as error:
            raise PerunResponseError("PERUN returned invalid enrichment JSON") from error
