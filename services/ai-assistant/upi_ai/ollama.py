"""Minimal client for the local Ollama server (free models, no API key)."""
from __future__ import annotations

import time

import httpx

from . import metrics


class OllamaError(Exception):
    """Ollama is not running, the model is not pulled, or it answered with an error."""


class Ollama:
    def __init__(self, base_url: str, timeout_s: float = 240.0, transport: httpx.BaseTransport | None = None):
        self.http = httpx.Client(base_url=base_url.rstrip("/"),
                                 timeout=httpx.Timeout(timeout_s, connect=3.0), transport=transport)

    def _post(self, path: str, body: dict, kind: str) -> dict:
        started = time.perf_counter()
        try:
            resp = self.http.post(path, json=body)
        except httpx.HTTPError as e:
            metrics.LLM_ERRORS.labels(kind).inc()
            raise OllamaError(f"Ollama unreachable: {e.__class__.__name__}") from e
        finally:
            metrics.LLM_SECONDS.labels(kind, body.get("model", "?")).observe(time.perf_counter() - started)
        if resp.status_code != 200:
            metrics.LLM_ERRORS.labels(kind).inc()
            detail = resp.text[:200]
            raise OllamaError(f"Ollama {path} returned {resp.status_code}: {detail}")
        return resp.json()

    def embed(self, model: str, texts: list[str]) -> list[list[float]]:
        data = self._post("/api/embed", {"model": model, "input": texts, "keep_alive": "30m"}, "embed")
        return data["embeddings"]

    def chat(self, model: str, messages: list[dict], tools: list[dict] | None = None,
             options: dict | None = None) -> dict:
        body: dict = {"model": model, "messages": messages, "stream": False, "keep_alive": "30m",
                      "options": {"temperature": 0, "num_ctx": 8192, **(options or {})}}
        if tools:
            body["tools"] = tools
        data = self._post("/api/chat", body, "chat")
        usage = data.get("eval_count")
        if usage:
            metrics.LLM_TOKENS.labels(model).inc(usage)
        return data["message"]

    def models(self) -> set[str]:
        """Installed model names, with and without the ':latest' tag."""
        try:
            resp = self.http.get("/api/tags", timeout=3.0)
            resp.raise_for_status()
        except httpx.HTTPError as e:
            raise OllamaError(f"Ollama unreachable: {e.__class__.__name__}") from e
        names: set[str] = set()
        for m in resp.json().get("models", []):
            name = m.get("name", "")
            names.add(name)
            if name.endswith(":latest"):
                names.add(name[: -len(":latest")])
        return names

    def has_model(self, name: str) -> bool:
        try:
            return name in self.models()
        except OllamaError:
            return False
