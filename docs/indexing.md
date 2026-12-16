# Database indexing

The indexes live in [`V4__add_transaction_query_indexes.sql`](../src/main/resources/db/migration/V4__add_transaction_query_indexes.sql),
plus the unique constraint on `packet_hash` in V2 and the foreign-key index in V3.
Every index exists because a specific query needs it.

| Index | Columns | Query it serves |
|---|---|---|
| `uq_transactions_packet_hash` (unique) | `packet_hash` | Duplicate check on every incoming packet. Also guarantees at the database level that a packet can never be stored twice. |
| `idx_tx_sender_received` | `sender_vpa, received_at DESC` | "My sent payments, newest first" |
| `idx_tx_receiver_received` | `receiver_vpa, received_at DESC` | "My received payments, newest first" |
| `idx_tx_status_received` | `status, received_at` | Retry job: "oldest packets stuck in RECEIVED" |
| `idx_tx_events_transaction_id` | `transaction_id` | Loading one transaction's history. PostgreSQL does **not** index foreign keys automatically. |

## Measured results

[`scripts/index-benchmark.sql`](../scripts/index-benchmark.sql) inserts 500,000 fake
transactions (5,000 users, ~1% stuck in `RECEIVED`), runs each query with `EXPLAIN ANALYZE`,
drops the indexes, runs them again, then **rolls everything back**.

```
docker exec -i upimesh-postgres psql -U upimesh -d upimesh < scripts/index-benchmark.sql
```

Results on a laptop (Intel Core Ultra 5 225H, PostgreSQL 17 in Docker):

| Query | With index | Without index | Plan without index | Speed-up |
|---|---|---|---|---|
| Q1: user's latest 20 sent payments | **0.24 ms** | 23.9 ms | parallel full table scan + sort | **~100×** |
| Q2: retry batch, oldest 100 stuck packets | **0.26 ms** | 24.5 ms | parallel full table scan + sort | **~95×** |
| Q3: *all* ~5,000 stuck packets, no `LIMIT` | 30.6 ms | 25.9 ms | parallel full table scan | none |

## What Q3 teaches

An index is not automatically faster. Q3 returns about 5,000 rows that are spread across
the whole table, so the database has to visit thousands of different table pages either way.
Reading the table from start to finish (in parallel) costs about the same.

Indexes win when a query needs a **small, ordered slice** of a big table:
- Q1 needs 20 rows out of 500,000.
- Q2 needs the oldest 100.

The index already stores rows in the order the query wants, so the database reads exactly
those rows and stops. This is why the retry job will process stuck packets **in batches**
(`ORDER BY received_at LIMIT 100`) instead of loading all of them at once.

Possible next step, PostgreSQL only: a *partial* index,
`ON transactions (received_at) WHERE status IN ('RECEIVED', 'DECRYPTED')`.
It would only contain in-flight rows, so it stays tiny even when the table holds millions
of finished transactions. It isn't used yet because the tests run the same migrations on
H2, which does not support partial indexes.
