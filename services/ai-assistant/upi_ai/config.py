"""Settings, read once from environment variables (same names in Compose and Kubernetes)."""
from __future__ import annotations

import os
import socket
from dataclasses import dataclass


def _env(name: str, default: str) -> str:
    value = os.environ.get(name)
    return value if value not in (None, "") else default


@dataclass(frozen=True)
class Settings:
    jwt_secret: str
    jwt_issuer: str = "upi-offline-mesh"
    bank_url: str = "http://localhost:8080"          # the gateway; payment-service sits behind it
    ollama_url: str = "http://localhost:11434"
    chat_model: str = "qwen2.5:3b"                   # the agent: picked by evals/agent_eval.py
    embed_model: str = "nomic-embed-text"            # 768-dimensional embeddings for RAG
    explain_model: str = "upi-explainer"             # the fine-tuned model, used when it is installed
    db_dsn: str = "postgresql://upimesh:upimesh@localhost:5434/upimesh"
    redis_url: str | None = "redis://localhost:6380/0"
    docs_dir: str = "../../docs"
    ai_per_minute: int = 10                          # questions per user per minute
    agent_max_steps: int = 5
    instance_id: str = "local"

    @staticmethod
    def from_env() -> "Settings":
        secret = _env("JWT_SECRET", "dev-only-secret-change-me-0123456789abcdef")
        if len(secret.encode()) < 32:
            raise ValueError("JWT_SECRET must be at least 32 bytes (same rule as payment-service)")
        redis_host = os.environ.get("REDIS_HOST")
        redis_url = (f"redis://{redis_host}:{_env('REDIS_PORT', '6379')}/0" if redis_host
                     else _env("REDIS_URL", "redis://localhost:6380/0"))
        return Settings(
            jwt_secret=secret,
            bank_url=_env("BANK_URL", "http://localhost:8080"),
            ollama_url=_env("OLLAMA_URL", "http://localhost:11434"),
            chat_model=_env("CHAT_MODEL", "qwen2.5:3b"),
            embed_model=_env("EMBED_MODEL", "nomic-embed-text"),
            explain_model=_env("EXPLAIN_MODEL", "upi-explainer"),
            db_dsn=_env("DB_DSN", "postgresql://upimesh:upimesh@localhost:5434/upimesh"),
            redis_url=None if redis_url == "none" else redis_url,
            docs_dir=_env("DOCS_DIR", "../../docs"),
            ai_per_minute=int(_env("AI_PER_MINUTE", "10")),
            agent_max_steps=int(_env("AGENT_MAX_STEPS", "5")),
            instance_id=_env("HOSTNAME", socket.gethostname()),
        )
