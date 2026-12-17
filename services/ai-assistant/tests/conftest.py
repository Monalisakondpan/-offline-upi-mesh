"""Test doubles: a scripted Ollama, a fake bank with the real ownership rules, JWT helpers,
and (for the RAG tests) a real PostgreSQL + pgvector started with Testcontainers."""
from __future__ import annotations

import hashlib
import json
import math
import re
import sys
import time
import uuid
from pathlib import Path

import httpx
import jwt
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from upi_ai.bank import Bank  # noqa: E402
from upi_ai.config import Settings  # noqa: E402
from upi_ai.ollama import Ollama  # noqa: E402

SECRET = "test-secret-0123456789abcdef0123456789"
ISSUER = "upi-offline-mesh"
DOCS_DIR = Path(__file__).resolve().parents[3] / "docs"


def make_token(sub="alice", role="USER", vpa="alice@demo", secret=SECRET, issuer=ISSUER,
               exp_in=3600, jti=None) -> str:
    now = int(time.time())
    claims = {"sub": sub, "role": role, "iss": issuer, "iat": now, "exp": now + exp_in,
              "jti": jti or str(uuid.uuid4())}
    if vpa:
        claims["vpa"] = vpa
    return jwt.encode(claims, secret.encode(), algorithm="HS256")


@pytest.fixture
def settings() -> Settings:
    return Settings(jwt_secret=SECRET, docs_dir=str(DOCS_DIR), redis_url=None, ai_per_minute=3,
                    instance_id="test-1")


# ------------------------------------------------------------------ fake Ollama
def fake_embedding(text: str, dims: int = 768) -> list[float]:
    """Bag-of-words hashed into a vector: texts sharing words are close, like a real embedding."""
    v = [0.0] * dims
    for word in re.findall(r"[a-z0-9]+", text.lower().replace("search_document:", "").replace("search_query:", "")):
        h = int(hashlib.md5(word.encode()).hexdigest(), 16)
        v[h % dims] += 1.0
    norm = math.sqrt(sum(x * x for x in v)) or 1.0
    return [x / norm for x in v]


class FakeOllama:
    def __init__(self, models=("qwen2.5:3b", "nomic-embed-text:latest")):
        self.models = list(models)
        self.chat_replies: list[dict] = []     # each: an Ollama "message" dict
        self.chat_requests: list[dict] = []
        self.down = False
        self.embed_down = False

    def reply(self, content: str = "", tool_calls: list[tuple[str, dict]] | None = None):
        msg = {"role": "assistant", "content": content}
        if tool_calls:
            msg["tool_calls"] = [{"function": {"name": n, "arguments": a}} for n, a in tool_calls]
        self.chat_replies.append(msg)

    def handler(self, request: httpx.Request) -> httpx.Response:
        if self.down:
            raise httpx.ConnectError("connection refused", request=request)
        if request.url.path == "/api/tags":
            return httpx.Response(200, json={"models": [{"name": m} for m in self.models]})
        body = json.loads(request.content)
        if request.url.path == "/api/embed":
            if self.embed_down:
                return httpx.Response(404, json={"error": "model not found"})
            return httpx.Response(200, json={"embeddings": [fake_embedding(t) for t in body["input"]]})
        if request.url.path == "/api/chat":
            self.chat_requests.append(body)
            if not self.chat_replies:
                return httpx.Response(200, json={"message": {"role": "assistant", "content": "(no reply scripted)"}})
            return httpx.Response(200, json={"message": self.chat_replies.pop(0), "eval_count": 12})
        return httpx.Response(404)

    def client(self) -> Ollama:
        return Ollama("http://ollama.test", transport=httpx.MockTransport(self.handler))


@pytest.fixture
def fake_ollama() -> FakeOllama:
    return FakeOllama()


# ------------------------------------------------------------------ fake bank
def tx(id, status, sender, receiver, amount, reason=None):
    steps = ["RECEIVED", "DECRYPTED", status] if status in ("SETTLED", "REJECTED") else ["RECEIVED", status]
    return {"id": id, "packetHash": "ab" * 32, "status": status, "failureReason": reason,
            "senderVpa": sender, "receiverVpa": receiver, "amount": amount,
            "signedAt": "2026-12-16T10:00:00Z", "receivedAt": "2026-12-16T10:05:00Z",
            "completedAt": "2026-12-16T10:05:01Z", "bridgeNodeId": "phone-bridge", "hopCount": 2,
            "history": [{"from": None, "to": s, "reason": reason if s == status else None,
                         "at": "2026-12-16T10:05:00Z"} for s in steps]}


class FakeBank:
    """Applies the real API's rules: USER sees only own payments (404 otherwise), admin endpoints 403."""

    def __init__(self):
        self.txs = [tx(1, "SETTLED", "alice@demo", "bob@demo", 500),
                    tx(2, "REJECTED", "dave@demo", "carol@demo", 1000, "insufficient_funds"),
                    tx(3, "REJECTED", "alice@demo", "carol@demo", 40, "invalid_pin")]
        self.requests: list[httpx.Request] = []
        self.revoked_tokens: set[str] = set()
        self.logins = 0

    def handler(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(request)
        path = request.url.path
        if path == "/api/auth/login":
            body = json.loads(request.content)
            if body.get("password") != "demo1234":
                return httpx.Response(401, json={"error": "invalid_credentials"})
            self.logins += 1
            role = "ADMIN" if body["username"] == "admin" else "USER"
            vpa = None if role == "ADMIN" else f"{body['username']}@demo"
            return httpx.Response(200, json={"accessToken": make_token(body["username"], role, vpa)})
        auth = request.headers.get("authorization", "")
        token = auth.removeprefix("Bearer ")
        try:
            claims = jwt.decode(token, SECRET.encode(), algorithms=["HS256"], issuer=ISSUER)
        except jwt.PyJWTError:
            return httpx.Response(401)
        if token in self.revoked_tokens:
            return httpx.Response(401)
        admin, vpa = claims.get("role") == "ADMIN", claims.get("vpa")
        mine = [t for t in self.txs if admin or vpa in (t["senderVpa"], t["receiverVpa"])]
        if path == "/api/me":
            account = None if admin else {"vpa": vpa, "holderName": claims["sub"].title(), "balance": 2750,
                                          "pinLocked": False, "pinFailedAttempts": 0}
            return httpx.Response(200, json={"username": claims["sub"], "role": claims.get("role"),
                                             "vpa": vpa, "account": account})
        if path == "/api/transactions":
            return httpx.Response(200, json=mine)
        m = re.fullmatch(r"/api/transactions/(\d+)", path)
        if m:
            found = [t for t in mine if t["id"] == int(m.group(1))]
            return httpx.Response(200, json=found[0]) if found else httpx.Response(404)
        if path.startswith("/api/admin/"):
            if not admin:
                return httpx.Response(403)
            if path == "/api/admin/stats":
                return httpx.Response(200, json={"total": 3, "inFlight": 0,
                                                 "byStatus": {"SETTLED": 1, "REJECTED": 2}})
            return httpx.Response(200, json={"mode": "async (RabbitMQ)", "settlementQueue": {"messages": 0}})
        return httpx.Response(404)

    def client(self) -> Bank:
        return Bank("http://bank.test", transport=httpx.MockTransport(self.handler))


@pytest.fixture
def fake_bank() -> FakeBank:
    return FakeBank()


# ------------------------------------------------------------------ real pgvector
@pytest.fixture(scope="session")
def pg_dsn():
    try:
        from testcontainers.community.postgres import PostgresContainer
        container = PostgresContainer("pgvector/pgvector:pg17", username="t", password="t", dbname="t", driver=None)
        container.start()
    except Exception as e:  # no Docker available
        pytest.skip(f"Docker not available for the pgvector tests: {e}")
    try:
        yield container.get_connection_url()
    finally:
        container.stop()
