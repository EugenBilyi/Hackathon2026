from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

from dotenv import load_dotenv

DEFAULT_BASE_URL = "https://api.telit-hackathon2026.com/v1"
DEFAULT_MODEL = "deepseek-v4.1-flash"


class LlmConfigurationError(RuntimeError):
    pass


@dataclass(frozen=True)
class Settings:
    base_url: str
    api_key: str
    model: str
    timeout_seconds: float

    @classmethod
    def from_env(cls) -> Settings:
        load_dotenv(Path(__file__).resolve().parents[2] / ".env")
        api_key = os.environ.get("PERUN_API_KEY", "").strip()
        if not api_key:
            raise LlmConfigurationError("PERUN_API_KEY is required")

        timeout = os.environ.get("PERUN_TIMEOUT_SECONDS", "300").strip()
        try:
            timeout_seconds = float(timeout)
        except ValueError as error:
            raise LlmConfigurationError("PERUN_TIMEOUT_SECONDS must be a number") from error
        if timeout_seconds <= 0:
            raise LlmConfigurationError("PERUN_TIMEOUT_SECONDS must be positive")

        return cls(
            base_url=os.environ.get("PERUN_BASE_URL", DEFAULT_BASE_URL).rstrip("/"),
            api_key=api_key,
            model=os.environ.get("PERUN_MODEL", DEFAULT_MODEL).strip() or DEFAULT_MODEL,
            timeout_seconds=timeout_seconds,
        )
