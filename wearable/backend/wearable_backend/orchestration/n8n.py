"""Explicit, synchronous n8n calls. Invoke from a separate delivery worker later."""
from __future__ import annotations

import hashlib
import hmac
import json
import math
import os
import re
import time
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


def _read_env(path: Path) -> dict[str, str]:
    """Read literal single-line KEY=value pairs; never execute or interpolate."""
    values: dict[str, str] = {}
    if not path.exists():
        return values
    for number, line in enumerate(path.read_text(encoding="utf-8-sig").splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, separator, value = line.partition("=")
        key, value = key.strip(), value.strip()
        if not separator or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key) or key in values:
            raise ValueError(f"Invalid or duplicate .env entry at line {number}")
        if value.startswith(('"', "'")):
            if len(value) < 2 or value[-1] != value[0]:
                raise ValueError(f"Unclosed .env quote at line {number}")
            value = value[1:-1]
        values[key] = value
    return values


def _https_url(value: str) -> str:
    parsed = urlsplit(value)
    if (parsed.scheme != "https" or not parsed.hostname or parsed.username
            or parsed.password or parsed.fragment or parsed.query):
        raise ValueError("Use an HTTPS URL without credentials, query or fragment")
    return value.rstrip("/")


@dataclass(frozen=True)
class N8nServer:
    base_url: str
    api_key_env: str
    webhook_secret_env: str
    transcript_webhook_url: str = ""
    ask_webhook_url: str = ""
    export_webhook_url: str = ""
    timeout_seconds: float = 10
    _environment: dict[str, str] | None = field(default=None, repr=False, compare=False)

    def __post_init__(self) -> None:
        _https_url(self.base_url)
        for url in (self.transcript_webhook_url, self.ask_webhook_url, self.export_webhook_url):
            if url:
                _https_url(url)
        if not math.isfinite(self.timeout_seconds) or self.timeout_seconds <= 0:
            raise ValueError("timeout_seconds must be finite and positive")

    @classmethod
    def load(cls, path: str | Path, name: str) -> N8nServer:
        path = Path(path)
        config = json.loads(path.read_text(encoding="utf-8-sig"))
        environment = {**_read_env(path.parent / ".env"), **os.environ}
        entry = dict(config["servers"][name])
        for key in ("base_url", "transcript_webhook_url", "ask_webhook_url",
                    "export_webhook_url"):
            value = entry.get(key, "")
            match = re.fullmatch(r"\$\{([A-Za-z_][A-Za-z0-9_]*)\}", value)
            if match:
                variable = match.group(1)
                value = environment.get(variable, "")
                if key == "base_url" and not value.strip():
                    raise ValueError(f"Missing environment variable: {variable}")
            entry[key] = value
        entry["_environment"] = environment
        return cls(**entry)

    def secret(self, name: str) -> str:
        environment = self._environment if self._environment is not None else os.environ
        value = environment.get(name, "")
        if not value.strip():
            raise ValueError(f"Missing environment variable: {name}")
        return value


class _NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # Do not forward credentials or transcript bodies to another endpoint.
        return None


class N8nClient:
    def __init__(self, server: N8nServer) -> None:
        self.server = server
        self._opener = build_opener(_NoRedirects())

    def check_api(self) -> int:
        """Read-only check; needs permission to list workflows on this instance."""
        request = Request(
            self.server.base_url.rstrip("/") + "/api/v1/workflows?limit=1",
            headers={"X-N8N-API-KEY": self.server.secret(self.server.api_key_env)},
        )
        with self._opener.open(request, timeout=self.server.timeout_seconds) as response:
            return response.status

    def webhook_request(self, flow: str, payload: dict) -> Request:
        """Build without sending. Signature covers the exact UTF-8 request bytes."""
        urls = {"transcript": self.server.transcript_webhook_url,
                "ask": self.server.ask_webhook_url,
                "export": self.server.export_webhook_url}
        url = urls[flow]
        if not url:
            raise ValueError(f"Webhook URL is not configured for {flow}")
        body = json.dumps(payload, ensure_ascii=False, separators=(",", ":"),
                          allow_nan=False).encode("utf-8")
        timestamp = str(int(time.time()))
        signature = hmac.new(
            self.server.secret(self.server.webhook_secret_env).encode("utf-8"),
            timestamp.encode("ascii") + b"." + body,
            hashlib.sha256,
        ).hexdigest()
        return Request(url, data=body, method="POST", headers={
            "Content-Type": "application/json",
            "X-Wearable-Timestamp": timestamp,
            "X-Wearable-Signature": "sha256=" + signature,
        })

    def send(self, flow: str, payload: dict) -> bytes:
        """Explicit send, no retries. Network/HTTP errors propagate to the caller."""
        request = self.webhook_request(flow, payload)
        with self._opener.open(request, timeout=self.server.timeout_seconds) as response:
            return response.read()


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description="Read-only n8n API connection check")
    parser.add_argument("--config", required=True)
    parser.add_argument("--server", required=True)
    args = parser.parse_args()
    client = N8nClient(N8nServer.load(args.config, args.server))
    print(f"n8n API HTTP {client.check_api()}")
