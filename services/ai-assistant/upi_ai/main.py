"""ai-assistant: HTTP API behind the gateway at /api/ai/**.

    POST /api/ai/chat              agent answer {message}            USER/ADMIN, rate limited
    GET  /api/ai/explain/{id}      plain-words explanation of a payment  (fine-tuned model if installed)
    GET  /api/ai/docs/search?q=    hybrid RAG search over the docs
    POST /api/ai/admin/reindex     rebuild the document index          ADMIN
    GET  /api/ai/health            readiness: database, Ollama, models, index
    GET  /health/live              liveness (process up)
    GET  /metrics                  Prometheus (not routed by the gateway)
"""
from __future__ import annotations

import logging
import re
import threading
import time
from contextlib import asynccontextmanager

from fastapi import Depends, FastAPI, HTTPException, Query, Request
from fastapi.responses import JSONResponse, PlainTextResponse
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest
from pydantic import BaseModel, Field

from . import metrics
from .agent import Agent
from .auth import AuthError, Principal, bearer, verify
from .bank import Bank, BankError
from .config import Settings
from .explain import explain as explain_tx
from .ollama import Ollama, OllamaError
from .rag import DocStore, load_corpus
from .ratelimit import RateLimiter
from .tools import ToolContext

log = logging.getLogger("upi_ai")
_RID = re.compile(r"^[A-Za-z0-9-]{1,64}$")


class ChatRequest(BaseModel):
    message: str = Field(min_length=1, max_length=500)


def _error(status: int, code: str, message: str, headers: dict | None = None) -> HTTPException:
    return HTTPException(status_code=status, detail={"error": code, "message": message}, headers=headers)


class Indexer:
    """Opens the store and keeps the doc index in sync in the background, so the API
    starts fast and keeps working (keyword search) while Ollama is still starting."""

    def __init__(self, store: DocStore, docs_dir: str, interval_s: float = 30.0):
        self.store, self.docs_dir, self.interval_s = store, docs_dir, interval_s
        self.ready = threading.Event()
        self.stop = threading.Event()
        self.last: dict = {}

    def run(self) -> None:
        while not self.stop.is_set():
            try:
                if not self.ready.is_set():
                    self.store.open()
                    self.ready.set()
                self.last = self.store.sync(load_corpus(self.docs_dir))
                log.info("Doc index: %s", self.last)
                if self.last["embeddedChunks"] >= self.last["chunks"]:
                    return
            except Exception as e:  # database not up yet, etc.: try again shortly
                log.warning("Doc indexing will retry: %s", e)
            self.stop.wait(self.interval_s)


def create_app(settings: Settings, *, ollama: Ollama | None = None, bank: Bank | None = None,
               store: DocStore | None = None, redis=None, start_indexer: bool = True) -> FastAPI:
    ollama = ollama or Ollama(settings.ollama_url)
    bank = bank or Bank(settings.bank_url)
    store = store or DocStore(settings.db_dsn, ollama, settings.embed_model)
    if redis is None and settings.redis_url:
        import redis as redis_lib
        redis = redis_lib.Redis.from_url(settings.redis_url, socket_timeout=0.5, socket_connect_timeout=0.5)
    limiter = RateLimiter(redis, settings.ai_per_minute)
    agent = Agent(ollama, settings.chat_model, settings.agent_max_steps)
    indexer = Indexer(store, settings.docs_dir)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        if start_indexer:
            threading.Thread(target=indexer.run, name="doc-indexer", daemon=True).start()
        else:
            indexer.ready.set()
        yield
        indexer.stop.set()
        store.close()

    app = FastAPI(title="UPI mesh AI assistant", lifespan=lifespan, docs_url="/api/ai/docs-ui",
                  openapi_url="/api/ai/openapi.json")
    app.state.indexer = indexer

    @app.exception_handler(HTTPException)
    async def http_error(_req: Request, exc: HTTPException):
        body = exc.detail if isinstance(exc.detail, dict) else {"error": "error", "message": str(exc.detail)}
        return JSONResponse(status_code=exc.status_code, content=body, headers=exc.headers)

    @app.middleware("http")
    async def served_by(request: Request, call_next):
        rid = request.headers.get("x-request-id", "")
        request.state.rid = rid if _RID.match(rid) else None
        response = await call_next(request)
        response.headers["X-Served-By"] = settings.instance_id
        if request.state.rid:
            response.headers["X-Request-ID"] = request.state.rid
        return response

    # ------------------------------------------------------------ dependencies
    def principal(request: Request) -> Principal:
        try:
            return verify(bearer(request.headers.get("authorization")), settings.jwt_secret,
                          settings.jwt_issuer, redis)
        except AuthError as e:
            raise _error(401, "unauthorized", str(e), {"WWW-Authenticate": "Bearer"}) from e

    def admin(p: Principal = Depends(principal)) -> Principal:
        if not p.is_admin:
            raise _error(403, "forbidden", "Admins only.")
        return p

    def rate_limited(p: Principal = Depends(principal)) -> Principal:
        ok, retry = limiter.allow(p.username)
        if not ok:
            metrics.RATE_LIMITED.inc()
            raise _error(429, "rate_limited",
                         f"Max {settings.ai_per_minute} AI questions per minute. Try again in {retry}s.",
                         {"Retry-After": str(retry)})
        return p

    def search(query: str, k: int) -> list[dict]:
        if not indexer.ready.is_set():
            return []
        hits, _ = store.search(query, k)
        return [h.as_dict() for h in hits]

    def model_unavailable(e: OllamaError) -> HTTPException:
        log.warning("Model call failed: %s", e)
        return _error(503, "model_unavailable",
                      f"The local AI model is not available. Start Ollama and run "
                      f"'ollama pull {settings.chat_model}'.")

    # ------------------------------------------------------------ routes
    @app.post("/api/ai/chat")
    def chat(body: ChatRequest, request: Request, p: Principal = Depends(rate_limited)):
        ctx = ToolContext(bank=bank, principal=p, search_docs=search, request_id=request.state.rid)
        try:
            answer = agent.ask(body.message.strip(), ctx)
        except OllamaError as e:
            metrics.REQUESTS.labels("chat", "model_unavailable").inc()
            raise model_unavailable(e) from e
        metrics.REQUESTS.labels("chat", "ok").inc()
        log.info("chat user=%s turns=%d tools=%s ms=%d", p.username, answer.turns,
                 [s.tool for s in answer.steps], answer.ms)
        return answer.as_dict()

    @app.get("/api/ai/explain/{tx_id}")
    def explain(tx_id: int, request: Request, p: Principal = Depends(rate_limited)):
        try:
            tx = bank.transaction(p.token, tx_id, request.state.rid)
        except BankError as e:
            raise _error(502 if e.status >= 500 else e.status, e.code, "The bank could not answer.") from e
        if tx is None:
            raise _error(404, "not_found", f"No payment #{tx_id} that you are allowed to see.")
        try:
            result = explain_tx(tx, ollama, settings.explain_model, settings.chat_model)
        except OllamaError as e:
            metrics.REQUESTS.labels("explain", "model_unavailable").inc()
            raise model_unavailable(e) from e
        metrics.REQUESTS.labels("explain", "ok").inc()
        return result

    @app.get("/api/ai/docs/search")
    def docs_search(q: str = Query(min_length=1, max_length=500), k: int = Query(4, ge=1, le=10),
                    _p: Principal = Depends(principal)):
        if not indexer.ready.is_set():
            raise _error(503, "index_not_ready", "The document index is still being built.")
        hits, mode = store.search(q, k)
        metrics.REQUESTS.labels("docs_search", "ok").inc()
        return {"query": q, "mode": mode, "results": [h.as_dict() for h in hits]}

    @app.post("/api/ai/admin/reindex")
    def reindex(_p: Principal = Depends(admin)):
        if not indexer.ready.is_set():
            raise _error(503, "index_not_ready", "The database is not connected yet.")
        return store.sync(load_corpus(settings.docs_dir))

    @app.get("/api/ai/health")
    def health():
        db_ok = indexer.ready.is_set()
        try:
            models = ollama.models()
            ollama_ok = True
        except OllamaError:
            models, ollama_ok = set(), False
        body = {
            "status": "UP" if db_ok else "DOWN",
            "database": db_ok,
            "ollama": ollama_ok,
            "models": {"chat": settings.chat_model in models, "embed": settings.embed_model in models,
                       "explainFineTuned": settings.explain_model in models},
            "index": store.stats() if db_ok else None,
            "instance": settings.instance_id,
        }
        # Ready needs only the database: without Ollama the service still serves
        # keyword search and clear 503s, so it should stay in the load balancer.
        return JSONResponse(body, status_code=200 if db_ok else 503)

    @app.get("/health/live")
    def live():
        return {"status": "UP"}

    @app.get("/metrics")
    def prometheus():
        return PlainTextResponse(generate_latest(), media_type=CONTENT_TYPE_LATEST)

    return app


def create_app_from_env() -> FastAPI:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s - %(message)s")
    logging.getLogger("httpx").setLevel(logging.WARNING)   # one line per outgoing call is noise
    return create_app(Settings.from_env())
