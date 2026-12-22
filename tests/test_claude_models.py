"""Request fields per Claude model, and the schema_enforcement_failed stop reason. No network."""
import asyncio
import json

import httpx
import pytest

from backend.services.ai import client as ai
from backend.services.ai import pricing


@pytest.mark.parametrize("model", ["claude-sonnet-5-6", "claude-opus-5-6", "claude-opus-5-5"])
def test_models_that_always_think_get_low_effort_and_no_thinking_field(model):
    p = ai._model_params(model, 1000, 0.7)
    assert "thinking" not in p and "temperature" not in p
    assert p["output_config"] == {"effort": "low"} and p["max_tokens"] > 1000
    assert p["fallbacks"] == "default"
    assert "anthropic-beta" in ai.request_headers("k", model)


def test_older_sonnets_keep_their_thinking_off_modes():
    assert ai._model_params("claude-sonnet-5-5", 1000, None)["thinking"] == {"type": "between_tools"}
    assert ai._model_params("claude-sonnet-5", 1000, None)["thinking"] == {"type": "disabled"}


@pytest.mark.parametrize("model", ["claude-sonnet-5-6", "claude-opus-5-6"])
def test_new_models_have_prices(model):
    assert pricing.is_known_model(model)


def test_schema_failure_is_asked_again_without_the_schema(monkeypatch):
    bodies, rows = [], []

    def handler(request):
        body = json.loads(request.content)
        bodies.append(body)
        failed = "format" in body.get("output_config", {})
        return httpx.Response(200, json={
            "stop_reason": "schema_enforcement_failed" if failed else "end_turn",
            "content": [{"type": "text", "text": '{"a": ' if failed else '{"a": 1}'}],
            "usage": {"input_tokens": 5, "output_tokens": 3},
        })

    async def record(**kw):
        rows.append((kw["success"], kw.get("error")))

    class Settings:
        class assistant:
            claude_api_key = "k"
            claude_model = "claude-sonnet-5-6"

    monkeypatch.setattr(ai, "get_settings", lambda: Settings)
    monkeypatch.setattr(ai, "_record_usage", record)

    async def go():
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as http:
            monkeypatch.setattr(ai, "_get_http_client", lambda: http)
            return await ai.call_claude("q", output_schema={"type": "object"})

    out = asyncio.run(go())
    assert out["parsed"] == {"a": 1}
    assert len(bodies) == 2 and "format" not in bodies[1]["output_config"]
    assert rows == [(False, "schema_enforcement_failed"), (True, None)]
