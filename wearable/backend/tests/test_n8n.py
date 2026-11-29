import hashlib
import hmac
import json
from unittest.mock import patch

import pytest

from wearable_backend.orchestration.n8n import N8nClient, N8nServer, _NoRedirects, _read_env


def server(**overrides):
    return N8nServer(**{
        "base_url": "https://n8n.example.invalid",
        "api_key_env": "TEST_N8N_KEY",
        "webhook_secret_env": "TEST_N8N_SECRET",
        "transcript_webhook_url": "https://hooks.example.invalid/webhook/transcript",
        **overrides,
    })


def test_signature_matches_exact_transmitted_unicode_bytes(monkeypatch):
    monkeypatch.setenv("TEST_N8N_SECRET", "test-secret")
    with patch("wearable_backend.orchestration.n8n.time.time", return_value=123456):
        request = N8nClient(server()).webhook_request("transcript", {"transcript": "Привет"})
    body = request.data
    assert isinstance(body, bytes)
    assert json.loads(body) == {"transcript": "Привет"}
    expected = hmac.new(b"test-secret", b"123456." + body, hashlib.sha256).hexdigest()
    assert request.get_header("X-wearable-signature") == "sha256=" + expected
    assert request.get_header("X-wearable-timestamp") == "123456"
    assert request.get_header("X-n8n-api-key") is None


def test_missing_webhook_and_secret_fail_before_network(monkeypatch):
    monkeypatch.delenv("TEST_N8N_SECRET", raising=False)
    client = N8nClient(server())
    with pytest.raises(ValueError, match="not configured"):
        client.send("ask", {})
    with pytest.raises(ValueError, match="TEST_N8N_SECRET"):
        client.send("transcript", {})


def test_export_flow_posts_to_its_own_webhook(monkeypatch):
    monkeypatch.setenv("TEST_N8N_SECRET", "test-secret")
    export = server(export_webhook_url="https://hooks.example.invalid/webhook/export")
    request = N8nClient(export).webhook_request("export", {"event_id": "e1"})
    assert request.full_url == "https://hooks.example.invalid/webhook/export"
    # The export webhook URL must not leak into the other flows.
    with pytest.raises(ValueError, match="not configured"):
        N8nClient(server()).webhook_request("export", {})


def test_export_webhook_url_is_validated_and_resolved(tmp_path, monkeypatch):
    with pytest.raises(ValueError, match="HTTPS"):
        server(export_webhook_url="http://hooks.example.invalid/webhook/export")
    monkeypatch.delenv("TEST_N8N_EXPORT", raising=False)
    entry = vars(server()).copy()
    entry["export_webhook_url"] = "${TEST_N8N_EXPORT}"
    path = tmp_path / "servers.json"
    path.write_text(json.dumps({"servers": {"demo": entry}}), encoding="utf-8")
    assert N8nServer.load(path, "demo").export_webhook_url == ""
    monkeypatch.setenv("TEST_N8N_EXPORT", "https://hooks.example.invalid/webhook/export")
    assert N8nServer.load(path, "demo").export_webhook_url.endswith("/webhook/export")


@pytest.mark.parametrize("url", ["http://n8n.local", "https://user:secret@n8n.local", "https://n8n.local?key=secret"])
def test_reject_unsafe_urls(url):
    with pytest.raises(ValueError):
        server(base_url=url)


def test_multiple_servers_load_independently(tmp_path):
    path = tmp_path / "servers.json"
    path.write_text(json.dumps({"servers": {
        "a": vars(server()), "b": vars(server(api_key_env="OTHER_KEY")),
    }}))
    assert N8nServer.load(path, "a").api_key_env == "TEST_N8N_KEY"
    assert N8nServer.load(path, "b").api_key_env == "OTHER_KEY"


def test_redirects_do_not_forward_secrets():
    assert _NoRedirects().redirect_request(None, None, 302, "", {}, "https://other.invalid") is None


def test_api_check_uses_api_key_and_timeout(monkeypatch):
    monkeypatch.setenv("TEST_N8N_KEY", "api-test-key")
    client = N8nClient(server())
    with patch.object(client._opener, "open") as opening:
        opening.return_value.__enter__.return_value.status = 200
        assert client.check_api() == 200
    request = opening.call_args.args[0]
    assert request.full_url == "https://n8n.example.invalid/api/v1/workflows?limit=1"
    assert request.get_header("X-n8n-api-key") == "api-test-key"
    assert opening.call_args.kwargs["timeout"] == 10


@pytest.fixture
def env_config(tmp_path, monkeypatch):
    for key in ("TEST_N8N_URL", "TEST_N8N_KEY", "TEST_N8N_SECRET", "TEST_N8N_ASK"):
        monkeypatch.delenv(key, raising=False)
    entry = vars(server(base_url="https://placeholder.invalid")).copy()
    entry["base_url"] = "${TEST_N8N_URL}"
    entry["ask_webhook_url"] = "${TEST_N8N_ASK}"
    path = tmp_path / "servers.json"
    path.write_text(json.dumps({"servers": {"demo": entry, "unused": {
        **entry, "base_url": "${UNSET_OTHER_SERVER}",
    }}}), encoding="utf-8")
    return path


def test_load_env_relative_to_config_without_global_mutation(env_config, monkeypatch, tmp_path):
    import os

    (env_config.parent / ".env").write_text(
        '# local config\nTEST_N8N_URL="https://file.example.invalid"\n'
        "TEST_N8N_KEY='api-key'\nTEST_N8N_SECRET=secret==#literal\n"
        "TEST_N8N_ASK=https://file.example.invalid/webhook/ask\n", encoding="utf-8",
    )
    other = tmp_path / "different-cwd"
    other.mkdir()
    monkeypatch.chdir(other)
    loaded = N8nServer.load(env_config, "demo")
    assert loaded.base_url == "https://file.example.invalid"
    assert loaded.ask_webhook_url.endswith("/webhook/ask")
    assert loaded.secret("TEST_N8N_KEY") == "api-key"
    assert loaded.secret("TEST_N8N_SECRET") == "secret==#literal"
    assert "TEST_N8N_SECRET" not in os.environ
    assert "secret==#literal" not in repr(loaded)
    assert N8nClient(loaded).webhook_request("ask", {}).get_method() == "POST"


def test_environment_overrides_file_and_reload_is_isolated(env_config, monkeypatch):
    env_path = env_config.parent / ".env"
    env_path.write_text("TEST_N8N_URL=https://file.invalid\nTEST_N8N_SECRET=first\n")
    monkeypatch.setenv("TEST_N8N_URL", "https://process.invalid")
    first = N8nServer.load(env_config, "demo")
    assert first.base_url == "https://process.invalid"
    assert first.ask_webhook_url == ""
    env_path.write_text("TEST_N8N_SECRET=second\n")
    second = N8nServer.load(env_config, "demo")
    assert first.secret("TEST_N8N_SECRET") == "first"
    assert second.secret("TEST_N8N_SECRET") == "second"
    monkeypatch.setenv("TEST_N8N_SECRET", "")
    with pytest.raises(ValueError, match="TEST_N8N_SECRET"):
        N8nServer.load(env_config, "demo").secret("TEST_N8N_SECRET")


def test_missing_env_file_can_use_process_environment(env_config, monkeypatch):
    with pytest.raises(ValueError, match="TEST_N8N_URL"):
        N8nServer.load(env_config, "demo")
    monkeypatch.setenv("TEST_N8N_URL", "https://process.invalid")
    assert N8nServer.load(env_config, "demo").base_url == "https://process.invalid"


@pytest.mark.parametrize("contents", ["invalid", "X=1\nX=2", 'X="secret', "export X=secret"])
def test_invalid_env_never_echoes_values(tmp_path, contents):
    path = tmp_path / ".env"
    path.write_text(contents, encoding="utf-8")
    with pytest.raises(ValueError) as error:
        _read_env(path)
    assert "line" in str(error.value)
    assert "secret" not in str(error.value)


def test_env_values_are_literal(tmp_path):
    path = tmp_path / ".env"
    path.write_text("\ufeff# comment\n\nX='${OTHER}\\n==#suffix'\n", encoding="utf-8")
    assert _read_env(path) == {"X": "${OTHER}\\n==#suffix"}
