"""Chunking (pure) and hybrid search on a real PostgreSQL + pgvector (Testcontainers)."""
import psycopg
import pytest

from conftest import DOCS_DIR
from upi_ai.rag import MAX_CHUNK_CHARS, Chunk, DocStore, chunk_markdown, load_corpus

DOC = """# Security

Intro text.

## JWT

Tokens are signed with HS256.

```bash
# not a heading inside code
curl /api
```

### Logout

Revoked in Redis.

## Rate limits

Five logins per minute.
"""


def test_chunks_follow_heading_path_and_ignore_hashes_in_code():
    chunks = chunk_markdown(DOC, "security.md")
    assert [c.heading for c in chunks] == ["Security", "Security > JWT", "Security > JWT > Logout",
                                           "Security > Rate limits"]
    assert "# not a heading inside code" in chunks[1].content


def test_long_sections_split_on_paragraphs():
    body = "\n\n".join(f"Paragraph {i} " + "x" * 300 for i in range(12))
    chunks = chunk_markdown("# Big\n\n" + body, "big.md")
    assert len(chunks) > 1
    assert all(len(c.content) <= MAX_CHUNK_CHARS + 400 for c in chunks)
    assert all(c.heading == "Big" for c in chunks)


def test_corpus_includes_docs_and_readme():
    sources = {c.source for c in load_corpus(DOCS_DIR)}
    assert {"payment-rules.md", "security.md", "README.md"} <= sources


@pytest.fixture
def store(pg_dsn, fake_ollama):
    s = DocStore(pg_dsn, fake_ollama.client(), "nomic-embed-text")
    s.open()
    with psycopg.connect(pg_dsn, autocommit=True) as c:
        c.execute("TRUNCATE ai.doc_chunks")
    yield s
    s.close()


def test_sync_embeds_and_hybrid_search_finds_the_rule(store):
    result = store.sync(load_corpus(DOCS_DIR))
    assert result["chunks"] > 20 and result["embeddedChunks"] == result["chunks"]

    hits, mode = store.search("why was my payment rejected insufficient_funds", k=3)
    assert mode == "hybrid"
    assert hits[0].source == "payment-rules.md"
    assert "insufficient_funds" in " ".join(h.content for h in hits)
    assert hits[0].matched_by in ("both", "keywords", "meaning")


def test_resync_is_incremental_and_removes_stale_chunks(store):
    store.sync([Chunk("a.md", "A", "alpha text"), Chunk("b.md", "B", "beta text")])
    again = store.sync([Chunk("a.md", "A", "alpha text"), Chunk("c.md", "C", "gamma text")])
    assert (again["added"], again["removed"], again["chunks"]) == (1, 1, 2)


def test_search_falls_back_to_keywords_when_embeddings_are_down(store, fake_ollama):
    fake_ollama.embed_down = True
    store.sync([Chunk("rules.md", "PIN", "After 3 wrong PINs the PIN is locked."),
                Chunk("other.md", "Queue", "RabbitMQ quorum queue.")])
    assert store.stats()["embeddedChunks"] == 0           # stored, waiting for embeddings
    hits, mode = store.search("locked PIN", k=2)
    assert mode == "keyword"
    assert hits[0].source == "rules.md" and hits[0].matched_by == "keywords"

    fake_ollama.embed_down = False                         # Ollama back: embed the backlog
    assert store.embed_missing() == 2


def test_schema_has_vector_and_fulltext_indexes(store, pg_dsn):
    with psycopg.connect(pg_dsn) as c:
        idx = {r[0]: r[1] for r in c.execute(
            "SELECT indexname, indexdef FROM pg_indexes WHERE schemaname = 'ai'")}
    assert "hnsw" in idx["doc_chunks_embedding_hnsw"] and "vector_cosine_ops" in idx["doc_chunks_embedding_hnsw"]
    assert "gin" in idx["doc_chunks_fts_gin"]


def test_empty_query_returns_nothing(store):
    assert store.search("   ") == ([], "keyword")


def test_keyword_ranking_prefers_the_defining_section_over_long_mentions(store, fake_ollama):
    """Without embeddings: the section titled with the term beats a long one that mentions it often."""
    fake_ollama.embed_down = True
    long_mentions = " ".join(["A run had insufficient funds here and funds there."] * 12 + ["Other text."] * 40)
    store.sync([Chunk("notes.md", "Load test diary", long_mentions),
                Chunk("rules.md", "Why was my payment rejected? insufficient_funds",
                      "insufficient_funds: the balance was lower than the amount.")])
    hits, mode = store.search("insufficient_funds", k=2)
    assert mode == "keyword" and hits[0].source == "rules.md"


def test_v1_schema_is_migrated(pg_dsn, fake_ollama):
    """A database created by v1 (unweighted 'tsv' column) gets the new 'fts' column on start-up."""
    with psycopg.connect(pg_dsn, autocommit=True) as c:
        c.execute("DROP TABLE IF EXISTS ai.doc_chunks")
        c.execute("CREATE TABLE ai.doc_chunks (id bigserial PRIMARY KEY, source text NOT NULL, heading text NOT NULL,"
                  " content text NOT NULL, content_hash text NOT NULL UNIQUE, embedding vector(768),"
                  " tsv tsvector GENERATED ALWAYS AS (to_tsvector('english', heading || ' ' || content)) STORED,"
                  " indexed_at timestamptz NOT NULL DEFAULT now())")
    s = DocStore(pg_dsn, fake_ollama.client(), "nomic-embed-text")
    s.open()
    try:
        with psycopg.connect(pg_dsn) as c:
            cols = {r[0] for r in c.execute(
                "SELECT column_name FROM information_schema.columns WHERE table_schema='ai' AND table_name='doc_chunks'")}
        assert "fts" in cols and "tsv" not in cols
    finally:
        s.close()
