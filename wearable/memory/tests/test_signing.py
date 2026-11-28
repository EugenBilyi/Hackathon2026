from __future__ import annotations

import hashlib
import hmac

import pytest

from wearable_memory.signing import (
    MAX_SKEW_SECONDS,
    SECRET_VARIABLE,
    CallbackNotConfigured,
    CallbackRejected,
    callback_secret,
    sign,
    verify,
)

SECRET = "shared-with-n8n"
BODY = '{"summary":"Dohoda o zmluve"}'.encode("utf-8")
NOW = 1_800_000_000


def test_the_scheme_matches_the_backends_outgoing_webhooks():
    """Mirrors wearable_backend/orchestration/n8n.py byte for byte, so n8n signs both ways alike."""
    stamp = str(NOW)
    expected = hmac.new(SECRET.encode("utf-8"), stamp.encode("ascii") + b"." + BODY, hashlib.sha256).hexdigest()
    assert sign(SECRET, stamp, BODY) == "sha256=" + expected


def test_a_valid_signature_passes():
    verify(SECRET, str(NOW), sign(SECRET, str(NOW), BODY), BODY, now=NOW)


@pytest.mark.parametrize(
    ("timestamp", "signature", "body"),
    [
        (None, "sha256=x", BODY),
        (str(NOW), None, BODY),
        ("", "sha256=x", BODY),
        ("12.5", "sha256=x", BODY),
        (str(NOW), sign("other", str(NOW), BODY), BODY),
        (str(NOW), sign(SECRET, str(NOW), BODY), BODY + b" "),
        (str(NOW), sign(SECRET, str(NOW), BODY).replace("sha256=", "sha1="), BODY),
        (str(NOW - MAX_SKEW_SECONDS - 1), sign(SECRET, str(NOW - MAX_SKEW_SECONDS - 1), BODY), BODY),
        (str(NOW + MAX_SKEW_SECONDS + 1), sign(SECRET, str(NOW + MAX_SKEW_SECONDS + 1), BODY), BODY),
    ],
    ids=[
        "no-timestamp", "no-signature", "empty-timestamp", "fractional-timestamp", "wrong-secret",
        "body-changed", "other-scheme", "stale", "future",
    ],
)
def test_invalid_callbacks_are_rejected(timestamp, signature, body):
    with pytest.raises(CallbackRejected):
        verify(SECRET, timestamp, signature, body, now=NOW)


def test_the_edge_of_the_window_is_accepted():
    stamp = str(NOW - MAX_SKEW_SECONDS)
    verify(SECRET, stamp, sign(SECRET, stamp, BODY), BODY, now=NOW)


def test_a_rejection_never_carries_the_secret_or_the_expected_digest():
    stamp = str(NOW)
    with pytest.raises(CallbackRejected) as caught:
        verify(SECRET, stamp, "sha256=" + "0" * 64, BODY, now=NOW)
    message = str(caught.value)
    assert SECRET not in message
    assert sign(SECRET, stamp, BODY) not in message


def test_the_secret_comes_from_the_environment(monkeypatch):
    monkeypatch.setenv(SECRET_VARIABLE, "from-env")
    assert callback_secret() == "from-env"


@pytest.mark.parametrize("value", [None, "", "   "])
def test_a_missing_or_blank_secret_disables_callbacks(monkeypatch, value):
    if value is None:
        monkeypatch.delenv(SECRET_VARIABLE, raising=False)
    else:
        monkeypatch.setenv(SECRET_VARIABLE, value)
    with pytest.raises(CallbackNotConfigured):
        callback_secret()
