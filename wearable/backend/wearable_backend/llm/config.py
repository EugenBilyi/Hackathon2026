from __future__ import annotations

import os
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import urlsplit

from dotenv import load_dotenv

PERUN_BASE_URL = "https://api.telit-hackathon2026.com/v1"
PERUN_MODEL = "deepseek-v4.1-flash"
LOCAL_BASE_URL = "http://127.0.0.1:11434/v1"
LOCAL_MODEL = "qwen2.5:7b-instruct"
_LOOPBACK_HOSTS = {"localhost", "127.0.0.1", "::1"}


class LlmConfigurationError(RuntimeError):
    pass


def load_backend_dotenv() -> None:
    """Loads `backend/.env` without overriding variables already set in the environment."""
    load_dotenv(Path(__file__).resolve().parents[2] / ".env")


@dataclass(frozen=True)
class LlmSettings:
    """LLM provider settings: PERUN by default, a local OpenAI-compatible server as the demo fallback."""

    provider: str
    base_url: str
    api_key: str = field(repr=False)
    model: str
    timeout_seconds: float
    reasoning_effort: str | None

    @classmethod
    def from_env(cls, env: Mapping[str, str] | None = None) -> LlmSettings:
        if env is None:
            load_backend_dotenv()
            env = os.environ

        def text(name: str) -> str | None:
            value = env.get(name, "").strip()
            return value or None

        provider = (text("WEARABLE_LLM_BACKEND") or "perun").lower()
        if provider == "perun":
            api_key = text("PERUN_API_KEY")
            if not api_key:
                raise LlmConfigurationError("PERUN_API_KEY is required")
            return cls(
                provider=provider,
                base_url=_base_url(text("PERUN_BASE_URL") or PERUN_BASE_URL, "PERUN_BASE_URL"),
                api_key=api_key,
                model=text("PERUN_MODEL") or PERUN_MODEL,
                timeout_seconds=_timeout(text("PERUN_TIMEOUT_SECONDS"), "PERUN_TIMEOUT_SECONDS"),
                reasoning_effort="low",
            )
        if provider == "local":
            return cls(
                provider=provider,
                base_url=_base_url(text("LOCAL_LLM_BASE_URL") or LOCAL_BASE_URL, "LOCAL_LLM_BASE_URL"),
                # Ollama and llama.cpp ignore the key, but the OpenAI client requires a non-empty one.
                api_key=text("LOCAL_LLM_API_KEY") or "local",
                model=text("LOCAL_LLM_MODEL") or LOCAL_MODEL,
                timeout_seconds=_timeout(text("LOCAL_LLM_TIMEOUT_SECONDS"), "LOCAL_LLM_TIMEOUT_SECONDS"),
                reasoning_effort=None,
            )
        raise LlmConfigurationError(f"Unknown WEARABLE_LLM_BACKEND: {provider}")


def _base_url(url: str, name: str) -> str:
    parts = urlsplit(url)
    if parts.scheme != "https" and not (parts.scheme == "http" and parts.hostname in _LOOPBACK_HOSTS):
        raise LlmConfigurationError(f"{name} must be https:// or a loopback http:// address")
    return url.rstrip("/")


def _timeout(raw: str | None, name: str) -> float:
    try:
        value = float(raw or 300)
    except ValueError as error:
        raise LlmConfigurationError(f"{name} must be a number") from error
    if value <= 0:
        raise LlmConfigurationError(f"{name} must be positive")
    return value
