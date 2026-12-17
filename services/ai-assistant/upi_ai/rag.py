"""RAG: the project's Markdown docs, chunked, embedded and searched in PostgreSQL.

Storage: table ai.doc_chunks in the same PostgreSQL as the ledger, but in its own
schema that only this service touches (the ledger's Flyway history is untouched).

Retrieval is hybrid:
  * semantic: pgvector cosine distance over nomic-embed-text embeddings (HNSW index)
  * keyword:  PostgreSQL full-text search over a generated tsvector (GIN index)
The two rankings are merged with Reciprocal Rank Fusion. Exact codes such as
"insufficient_funds" are found by keyword; paraphrases ("not enough money") by
meaning. If Ollama is down, search falls back to keyword-only instead of failing.
"""
from __future__ import annotations

import hashlib
import logging
import re
from dataclasses import dataclass
from pathlib import Path

import psycopg
from pgvector import Vector
from pgvector.psycopg import register_vector
from psycopg_pool import ConnectionPool

from . import metrics
from .ollama import Ollama, OllamaError

log = logging.getLogger(__name__)

EMBED_DIMS = 768
MAX_CHUNK_CHARS = 1400
RRF_K = 60
# nomic-embed-text is trained with these task prefixes; they measurably improve retrieval.
DOC_PREFIX = "search_document: "
QUERY_PREFIX = "search_query: "

_HEADING = re.compile(r"^(#{1,4})\s+(.+?)\s*#*\s*$")


@dataclass(frozen=True)
class Chunk:
    source: str
    heading: str
    content: str

    @property
    def hash(self) -> str:
        return hashlib.sha256(f"{self.source}\n{self.heading}\n{self.content}".encode()).hexdigest()


@dataclass(frozen=True)
class Hit:
    source: str
    heading: str
    content: str
    score: float
    matched_by: str          # "meaning", "keywords" or "both"

    def as_dict(self, max_chars: int = 900) -> dict:
        text = self.content if len(self.content) <= max_chars else self.content[:max_chars] + " …"
        return {"source": self.source, "section": self.heading, "text": text,
                "score": round(self.score, 4), "matchedBy": self.matched_by}


# --------------------------------------------------------------------------- chunking
def chunk_markdown(text: str, source: str) -> list[Chunk]:
    """One chunk per section, titled with its heading path ("Security > JWT"); long
    sections are split on paragraph boundaries. Fenced code stays with its section."""
    chunks: list[Chunk] = []
    path: list[str] = []
    lines: list[str] = []
    in_code = False

    def flush():
        body = "\n".join(lines).strip()
        lines.clear()
        if not body:
            return
        heading = " > ".join(path) if path else Path(source).stem
        for piece in _split(body):
            chunks.append(Chunk(source, heading, piece))

    for line in text.splitlines():
        if line.strip().startswith("```"):
            in_code = not in_code
        m = None if in_code else _HEADING.match(line)
        if m:
            flush()
            level = len(m.group(1))
            path[:] = path[: level - 1] + [m.group(2).strip()]
        else:
            lines.append(line)
    flush()
    return chunks


def _split(body: str) -> list[str]:
    if len(body) <= MAX_CHUNK_CHARS:
        return [body]
    pieces, current = [], ""
    for para in re.split(r"\n\s*\n", body):
        if current and len(current) + len(para) + 2 > MAX_CHUNK_CHARS:
            pieces.append(current.strip())
            current = ""
        current += para + "\n\n"
    if current.strip():
        pieces.append(current.strip())
    return pieces


def load_corpus(docs_dir: str | Path) -> list[Chunk]:
    """Every *.md in docs_dir, plus README.md next to it when present."""
    root = Path(docs_dir)
    files = sorted(root.glob("*.md"))
    readme = root.parent / "README.md"
    if not readme.exists():
        readme = root / "README.md"
    if readme.exists() and readme not in files:
        files.append(readme)
    out: list[Chunk] = []
    for f in files:
        out.extend(chunk_markdown(f.read_text(encoding="utf-8"), f.name))
    return out


# --------------------------------------------------------------------------- storage + search
SCHEMA_SQL = f"""
CREATE EXTENSION IF NOT EXISTS vector;
CREATE SCHEMA IF NOT EXISTS ai;
CREATE TABLE IF NOT EXISTS ai.doc_chunks (
    id           bigserial PRIMARY KEY,
    source       text NOT NULL,
    heading      text NOT NULL,
    content      text NOT NULL,
    content_hash text NOT NULL UNIQUE,
    embedding    vector({EMBED_DIMS}),
    indexed_at   timestamptz NOT NULL DEFAULT now()
);
-- Approximate nearest neighbour search on cosine distance.
CREATE INDEX IF NOT EXISTS doc_chunks_embedding_hnsw
    ON ai.doc_chunks USING hnsw (embedding vector_cosine_ops);
-- Full-text search. Words in the section heading weigh more (A) than words in the body (B);
-- '_' becomes a space so codes like insufficient_funds match "insufficient funds".
-- (v1 had an unweighted column "tsv": replaced here, so old databases migrate on start-up.)
ALTER TABLE ai.doc_chunks DROP COLUMN IF EXISTS tsv;
ALTER TABLE ai.doc_chunks ADD COLUMN IF NOT EXISTS fts tsvector GENERATED ALWAYS AS (
    setweight(to_tsvector('english', replace(heading, '_', ' ')), 'A') ||
    setweight(to_tsvector('english', replace(content, '_', ' ')), 'B')) STORED;
CREATE INDEX IF NOT EXISTS doc_chunks_fts_gin ON ai.doc_chunks USING gin (fts);
"""

_LOCK_ID = 774411  # advisory lock: one replica migrates / syncs at a time


class DocStore:
    def __init__(self, dsn: str, ollama: Ollama, embed_model: str):
        self.dsn = dsn
        self.ollama = ollama
        self.embed_model = embed_model
        self.pool: ConnectionPool | None = None

    # -- lifecycle
    def open(self) -> None:
        with psycopg.connect(self.dsn, autocommit=True) as conn:
            conn.execute("SELECT pg_advisory_lock(%s)", (_LOCK_ID,))
            try:
                conn.execute(SCHEMA_SQL)
            finally:
                conn.execute("SELECT pg_advisory_unlock(%s)", (_LOCK_ID,))
        self.pool = ConnectionPool(self.dsn, min_size=1, max_size=5, configure=register_vector, open=True)

    def close(self) -> None:
        if self.pool:
            self.pool.close()

    # -- indexing
    def sync(self, chunks: list[Chunk]) -> dict:
        """Make the table match `chunks`: drop removed sections, add new ones, then embed
        whatever has no embedding yet. Safe to run on every start and on every replica."""
        assert self.pool
        wanted = {c.hash: c for c in chunks}
        with self.pool.connection() as conn:
            conn.execute("SELECT pg_advisory_xact_lock(%s)", (_LOCK_ID,))
            existing = {r[0] for r in conn.execute("SELECT content_hash FROM ai.doc_chunks")}
            stale = existing - wanted.keys()
            if stale:
                conn.execute("DELETE FROM ai.doc_chunks WHERE content_hash = ANY(%s)", (list(stale),))
            new = [wanted[h] for h in wanted.keys() - existing]
            with conn.cursor() as cur:
                cur.executemany(
                    "INSERT INTO ai.doc_chunks (source, heading, content, content_hash) "
                    "VALUES (%s, %s, %s, %s) ON CONFLICT (content_hash) DO NOTHING",
                    [(c.source, c.heading, c.content, c.hash) for c in new])
        embedded = self.embed_missing()
        return {"added": len(new), "removed": len(stale), "embedded": embedded, **self.stats()}

    def embed_missing(self, batch: int = 16) -> int:
        """Embed rows that have no vector yet. Returns how many were embedded; stops quietly
        if Ollama is unavailable (keyword search keeps working meanwhile)."""
        assert self.pool
        done = 0
        while True:
            with self.pool.connection() as conn:
                rows = conn.execute(
                    "SELECT id, heading, content FROM ai.doc_chunks WHERE embedding IS NULL ORDER BY id LIMIT %s",
                    (batch,)).fetchall()
                if not rows:
                    return done
                try:
                    vectors = self.ollama.embed(self.embed_model,
                                                [f"{DOC_PREFIX}{h}\n{c}" for _, h, c in rows])
                except OllamaError as e:
                    log.warning("Embedding paused, %d done this round: %s", done, e)
                    return done
                with conn.cursor() as cur:
                    cur.executemany("UPDATE ai.doc_chunks SET embedding = %s WHERE id = %s",
                                    [(_vec(v), r[0]) for v, r in zip(vectors, rows)])
                done += len(rows)

    def stats(self) -> dict:
        assert self.pool
        with self.pool.connection() as conn:
            total, embedded = conn.execute(
                "SELECT count(*), count(embedding) FROM ai.doc_chunks").fetchone()
        return {"chunks": total, "embeddedChunks": embedded}

    # -- search
    def search(self, query: str, k: int = 4) -> tuple[list[Hit], str]:
        """Returns (hits, mode); mode is 'hybrid' or 'keyword' (when embeddings are unavailable)."""
        assert self.pool
        query = query.strip()[:500]
        if not query:
            return [], "keyword"
        pool_size = max(k * 3, 10)
        keyword_ids = self._keyword(query, pool_size)
        try:
            qvec = self.ollama.embed(self.embed_model, [QUERY_PREFIX + query])[0]
            semantic_ids = self._semantic(qvec, pool_size)
            mode = "hybrid"
        except OllamaError:
            semantic_ids, mode = [], "keyword"
        metrics.RAG_SEARCHES.labels(mode).inc()

        scores: dict[int, float] = {}
        via: dict[int, set[str]] = {}
        for ranking, label in ((semantic_ids, "meaning"), (keyword_ids, "keywords")):
            for rank, row_id in enumerate(ranking):
                scores[row_id] = scores.get(row_id, 0.0) + 1.0 / (RRF_K + rank + 1)
                via.setdefault(row_id, set()).add(label)
        top = sorted(scores, key=scores.get, reverse=True)[:k]
        if not top:
            return [], mode
        with self.pool.connection() as conn:
            rows = {r[0]: r for r in conn.execute(
                "SELECT id, source, heading, content FROM ai.doc_chunks WHERE id = ANY(%s)", (top,))}
        hits = []
        for row_id in top:
            if row_id in rows:
                _, source, heading, content = rows[row_id]
                matched = via[row_id]
                hits.append(Hit(source, heading, content, scores[row_id],
                                "both" if len(matched) == 2 else next(iter(matched))))
        return hits, mode

    def _semantic(self, qvec: list[float], limit: int) -> list[int]:
        with self.pool.connection() as conn:
            return [r[0] for r in conn.execute(
                "SELECT id FROM ai.doc_chunks WHERE embedding IS NOT NULL "
                "ORDER BY embedding <=> %s LIMIT %s", (_vec(qvec), limit))]

    def _keyword(self, query: str, limit: int) -> list[int]:
        # OR the words together: a question rarely contains every word of the answer.
        words = re.findall(r"[A-Za-z0-9]{2,}", query.replace("_", " "))
        if not words:
            return []
        any_word = " or ".join(words)
        # Rank: weighted (heading > body), normalised by length (flag 1) so a long section
        # does not win by size alone, plus a bonus where the words appear as a phrase.
        with self.pool.connection() as conn:
            return [r[0] for r in conn.execute(
                "SELECT id FROM ai.doc_chunks, websearch_to_tsquery('english', %s) q, "
                "     phraseto_tsquery('english', %s) ph "
                "WHERE fts @@ q "
                "ORDER BY ts_rank(fts, q, 1) + CASE WHEN fts @@ ph THEN 2 * ts_rank(fts, ph, 1) ELSE 0 END DESC "
                "LIMIT %s", (any_word, " ".join(words), limit))]


def _vec(v: list[float]) -> Vector:
    return Vector(v)
