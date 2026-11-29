"""Automatic transcript enrichment after STT (ADR 0044).

The job becomes `completed` as soon as the transcript exists; enrichment then runs in the same
worker and moves `enrichment_status` from `pending` to a terminal state. The phone shows the
transcript at once and acknowledges the job only when the status is terminal, so a slow or
unavailable LLM never holds the transcript back.
"""
from __future__ import annotations

import dataclasses
import json
import logging
import os
import re
from collections.abc import Mapping
from dataclasses import dataclass
from datetime import timedelta

from wearable_backend import commerce
from wearable_backend.llm.client import EnrichmentProvider, LlmEnricher
from wearable_backend.llm.config import LlmConfigurationError, LlmSettings, load_backend_dotenv
from wearable_backend.llm.models import Enrichment, EnrichmentRequest, SuggestedAction

_LOG = logging.getLogger(__name__)
_LANGUAGE = re.compile(r"^[a-z]{2,3}$")

PENDING = "pending"
COMPLETED = "completed"
FAILED = "failed"
SKIPPED = "skipped"
DISABLED = "disabled"
TERMINAL = frozenset({COMPLETED, FAILED, SKIPPED, DISABLED})

MODES = ("off", "auto", "fake")


@dataclass(frozen=True)
class EnrichmentConfig:
    """`WEARABLE_ENRICHMENT`: off (default), auto (PERUN or the configured LLM), fake (offline test data)."""

    mode: str = "off"
    timeout_seconds: float = 45.0

    @classmethod
    def from_env(cls, env: Mapping[str, str] | None = None) -> EnrichmentConfig:
        if env is None:
            load_backend_dotenv()
            env = os.environ
        mode = (env.get("WEARABLE_ENRICHMENT", "").strip() or "off").lower()
        if mode not in MODES:
            raise ValueError(f"WEARABLE_ENRICHMENT must be one of {', '.join(MODES)}")
        timeout = float(env.get("WEARABLE_ENRICHMENT_TIMEOUT", "").strip() or 45)
        if timeout <= 0:
            raise ValueError("WEARABLE_ENRICHMENT_TIMEOUT must be positive")
        return cls(mode, timeout)


class FakeEnricher:
    """Deterministic enrichment for demos and device tests without network or keys."""

    model = "fake"

    def enrich(self, request: EnrichmentRequest) -> Enrichment:
        text = " ".join(request.transcript.split())
        first = re.split(r"(?<=[.!?…])\s+", text, maxsplit=1)[0][:200]
        actions = []
        if request.recorded_at is not None:
            # A fixed suggestion lets the phone's action buttons be checked without an LLM.
            start = request.recorded_at.replace(hour=10, minute=0, second=0, microsecond=0) + timedelta(days=1)
            actions.append(SuggestedAction(
                type="calendar_event", title="Test event", items=[], start=start.isoformat(),
                end=(start + timedelta(hours=1)).isoformat(), due=None, rrule=None, location=None,
                reason="Fake enrichment always suggests an event tomorrow at 10:00.",
            ))
        return Enrichment(summary=f"Test summary: {first}", action_items=[], topics=["test"], suggested_actions=actions)


def build_auto_enricher(config: EnrichmentConfig, env: Mapping[str, str] | None = None) -> EnrichmentProvider | None:
    """The provider for automatic enrichment, or None when it is off or not configured (status `disabled`)."""
    if config.mode == "off":
        _LOG.info("Automatic enrichment is off (WEARABLE_ENRICHMENT=off)")
        return None
    if config.mode == "fake":
        _LOG.info("Automatic enrichment uses fake test data")
        return FakeEnricher()
    try:
        settings = LlmSettings.from_env(env)
    except LlmConfigurationError as error:
        _LOG.warning("Automatic enrichment disabled: %s", error)
        return None
    # A short timeout and no retries: the phone waits for a terminal status before it acknowledges.
    settings = dataclasses.replace(settings, timeout_seconds=min(settings.timeout_seconds, config.timeout_seconds))
    return LlmEnricher.from_settings(settings, max_retries=0)


def shop_stores(env: Mapping[str, str] | None = None) -> tuple:
    """`WEARABLE_STORES`: all (default), off, or a comma list of store ids from commerce/stores.json."""
    env = os.environ if env is None else env
    value = (env.get("WEARABLE_STORES", "").strip() or "all").lower()
    if value == "off":
        return ()
    available = commerce.stores()
    if value == "all":
        return available
    wanted = {part.strip() for part in value.split(",") if part.strip()}
    unknown = wanted - {store.id for store in available}
    if unknown:
        raise ValueError(f"WEARABLE_STORES names unknown stores: {', '.join(sorted(unknown))}")
    return tuple(store for store in available if store.id in wanted)


def request_for(transcript, recorded_at=None, stores: tuple = ()) -> EnrichmentRequest:
    """Builds the LLM request; drops a language name the request schema does not accept (e.g. "slovak")."""
    if transcript.language and not _LANGUAGE.fullmatch(transcript.language):
        transcript = dataclasses.replace(transcript, language=None)
    request = EnrichmentRequest.from_transcript(transcript, recorded_at)
    return request.model_copy(update={"stores": commerce.store_lines(stores)}) if stores else request


def stored_json(result: Enrichment, stores: tuple = ()) -> str:
    """The enrichment as stored with the job: model output plus carts built from catalogs (ADR 0047)."""
    data = result.model_dump(mode="json")
    data["orders"] = commerce.orders_for(result.products, stores) if stores and result.products else []
    return json.dumps(data, ensure_ascii=False)


def has_speech(transcript) -> bool:
    return any(segment.text.strip() for segment in transcript.segments)
