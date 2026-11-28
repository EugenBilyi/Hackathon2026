"""Verification of signed callbacks from n8n (ADR 0043, contracts/memory-v1.md).

Same scheme as the backend's outgoing webhooks to n8n
(`wearable_backend/orchestration/n8n.py`), so one signing step in n8n serves
both directions:

    X-Wearable-Timestamp: <unix seconds>
    X-Wearable-Signature: sha256=<hex HMAC-SHA256(secret, timestamp + "." + body)>

The secret is a different one from the outgoing webhook secret. The signature
covers the timestamp and the body but not the URL, so with one shared secret a
captured outgoing webhook, which also carries `segments`, could be replayed
against the enrichment endpoint and overwrite a session's summary. Separate
secrets make a signature valid in one direction only.

The phone's bearer token never opens this endpoint: it is a client credential,
not a server secret (n8n README).
"""

from __future__ import annotations

import hashlib
import hmac
import os
import time

SECRET_VARIABLE = "WEARABLE_MEMORY_CALLBACK_SECRET"
TIMESTAMP_HEADER = "X-Wearable-Timestamp"
SIGNATURE_HEADER = "X-Wearable-Signature"
# Wide enough for clock drift between two hosts, narrow enough that a captured
# request goes stale quickly. A replay inside the window is harmless: enrichment
# replaces state, so the same body yields the same result.
MAX_SKEW_SECONDS = 300
_PREFIX = "sha256="


class CallbackNotConfigured(RuntimeError):
    """The callback secret is not set; the endpoint is disabled."""


class CallbackRejected(ValueError):
    """The request is not a valid signed callback. The message names no secret."""


def callback_secret() -> str:
    value = os.environ.get(SECRET_VARIABLE, "")
    if not value.strip():
        raise CallbackNotConfigured(f"Set {SECRET_VARIABLE} to accept callbacks from n8n.")
    return value


def sign(secret: str, timestamp: str, body: bytes) -> str:
    """Returns the header value n8n must send; also what the tests use to sign."""
    digest = hmac.new(secret.encode("utf-8"), timestamp.encode("ascii") + b"." + body, hashlib.sha256)
    return _PREFIX + digest.hexdigest()


def verify(
    secret: str,
    timestamp: str | None,
    signature: str | None,
    body: bytes,
    now: float | None = None,
) -> None:
    """Raises CallbackRejected unless the signature is valid and fresh."""
    if not timestamp or not signature:
        raise CallbackRejected("Missing signature headers")
    if not timestamp.isdigit():
        raise CallbackRejected("Malformed timestamp")
    current = time.time() if now is None else now
    if abs(current - int(timestamp)) > MAX_SKEW_SECONDS:
        raise CallbackRejected("Stale or future timestamp")
    if not signature.startswith(_PREFIX):
        raise CallbackRejected("Unsupported signature scheme")
    # Constant-time comparison, so response timing reveals nothing about the digest.
    if not hmac.compare_digest(signature, sign(secret, timestamp, body)):
        raise CallbackRejected("Invalid signature")
