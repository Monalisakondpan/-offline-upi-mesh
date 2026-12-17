"""HTTP API: auth, roles, per-user rate limit, model routing and graceful failure."""
import fakeredis
import pytest
from fastapi.testclient import TestClient

from conftest import make_token
from upi_ai.main import create_app
from upi_ai.rag import Hit


class FakeStore:
    def __init__(self):
        self.synced = 0

    def search(self, q, k=4):
        return [Hit("payment-rules.md", "Why was my payment rejected?", "insufficient_funds: ...", 0.03,
                    "both")][:k], "hybrid"

    def sync(self, chunks):
        self.synced += 1
        return {"added": len(chunks), "removed": 0, "embedded": 0, "chunks": len(chunks), "embeddedChunks": 0}

    def stats(self):
        return {"chunks": 10, "embeddedChunks": 10}

    def close(self):
        pass


@pytest.fixture
def app_parts(settings, fake_ollama, fake_bank):
    store = FakeStore()
    app = create_app(settings, ollama=fake_ollama.client(), bank=fake_bank.client(), store=store,
                     redis=fakeredis.FakeRedis(), start_indexer=False)
    with TestClient(app) as client:
        yield client, fake_ollama, fake_bank, store


def auth(user="alice", role="USER", vpa="alice@demo"):
    return {"Authorization": f"Bearer {make_token(user, role, vpa)}"}


def test_requires_a_valid_token(app_parts):
    client, *_ = app_parts
    assert client.post("/api/ai/chat", json={"message": "hi"}).status_code == 401
    r = client.get("/api/ai/docs/search?q=pin", headers={"Authorization": "Bearer forged"})
    assert r.status_code == 401 and r.json()["error"] == "unauthorized"


def test_chat_returns_answer_steps_and_sources(app_parts):
    client, ollama, *_ = app_parts
    ollama.reply(tool_calls=[("search_docs", {"query": "insufficient_funds"})])
    ollama.reply("It means the balance was too low.")
    r = client.post("/api/ai/chat", json={"message": "What is insufficient_funds?"},
                    headers={**auth(), "X-Request-ID": "abc-1"})
    assert r.status_code == 200
    body = r.json()
    assert body["answer"] == "It means the balance was too low."
    model_steps = [s for s in body["steps"] if not s["prefetched"]]
    assert model_steps[0]["tool"] == "search_docs" and model_steps[0]["ok"]
    assert body["sources"][0]["source"] == "payment-rules.md"
    assert r.headers["X-Request-ID"] == "abc-1" and r.headers["X-Served-By"] == "test-1"


def test_chat_validates_input(app_parts):
    client, *_ = app_parts
    assert client.post("/api/ai/chat", json={"message": ""}, headers=auth()).status_code == 422
    assert client.post("/api/ai/chat", json={"message": "x" * 501}, headers=auth()).status_code == 422


def test_per_user_rate_limit(app_parts):
    client, ollama, *_ = app_parts            # settings: 3 per minute
    for _ in range(3):
        ollama.reply("ok")
        assert client.post("/api/ai/chat", json={"message": "hi"}, headers=auth()).status_code == 200
    r = client.post("/api/ai/chat", json={"message": "hi"}, headers=auth())
    assert r.status_code == 429 and "Retry-After" in r.headers
    ollama.reply("ok")
    assert client.post("/api/ai/chat", json={"message": "hi"}, headers=auth("bob", vpa="bob@demo")).status_code == 200


def test_explain_uses_few_shot_fallback_without_the_fine_tuned_model(app_parts):
    client, ollama, *_ = app_parts
    ollama.reply("Payment #3 was rejected because the PIN was wrong.")
    body = client.get("/api/ai/explain/3", headers=auth()).json()
    assert body == {**body, "paymentId": 3, "fineTuned": False, "model": "qwen2.5:3b"}
    msgs = ollama.chat_requests[-1]["messages"]
    assert len(msgs) == 6                      # system + 2 worked examples + the payment
    assert "reason: invalid_pin" in msgs[-1]["content"]


def test_explain_routes_to_the_fine_tuned_model_when_installed(app_parts):
    client, ollama, *_ = app_parts
    ollama.models.append("upi-explainer:latest")
    ollama.reply("Payment #1 went through.")
    body = client.get("/api/ai/explain/1", headers=auth()).json()
    assert body["fineTuned"] is True and body["model"] == "upi-explainer"
    assert len(ollama.chat_requests[-1]["messages"]) == 2     # no examples needed


def test_explain_someone_elses_payment_is_404(app_parts):
    client, *_ = app_parts
    r = client.get("/api/ai/explain/2", headers=auth())
    assert r.status_code == 404 and r.json()["error"] == "not_found"


def test_model_down_gives_clear_503(app_parts):
    client, ollama, *_ = app_parts
    ollama.down = True
    r = client.post("/api/ai/chat", json={"message": "hi"}, headers=auth())
    assert r.status_code == 503 and r.json()["error"] == "model_unavailable"
    assert "ollama pull" in r.json()["message"]


def test_docs_search(app_parts):
    client, *_ = app_parts
    body = client.get("/api/ai/docs/search", params={"q": "pin locked", "k": 2}, headers=auth()).json()
    assert body["mode"] == "hybrid" and body["results"][0]["source"] == "payment-rules.md"


def test_reindex_is_admin_only(app_parts):
    client, _, _, store = app_parts
    assert client.post("/api/ai/admin/reindex", headers=auth()).status_code == 403
    r = client.post("/api/ai/admin/reindex", headers=auth("admin", "ADMIN", None))
    assert r.status_code == 200 and store.synced == 1 and r.json()["chunks"] > 20


def test_health_reports_models_and_index(app_parts):
    client, ollama, *_ = app_parts
    body = client.get("/api/ai/health").json()
    assert body["status"] == "UP" and body["ollama"] is True
    assert body["models"] == {"chat": True, "embed": True, "explainFineTuned": False}
    ollama.down = True
    body = client.get("/api/ai/health").json()
    assert body["status"] == "UP" and body["ollama"] is False     # still ready without Ollama


def test_metrics_endpoint(app_parts):
    client, ollama, *_ = app_parts
    ollama.reply("ok")
    client.post("/api/ai/chat", json={"message": "hi"}, headers=auth())
    text = client.get("/metrics").text
    assert "upi_ai_requests_total" in text and "upi_ai_llm_seconds_bucket" in text
