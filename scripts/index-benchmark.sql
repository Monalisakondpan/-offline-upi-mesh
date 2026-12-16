-- Index benchmark: proves the indexes in V4__add_transaction_query_indexes.sql
-- are actually used, and how much they help.
--
-- Run (while the app is idle):
--   docker exec -i upimesh-postgres psql -U upimesh -d upimesh < scripts/index-benchmark.sql
--
-- Everything happens inside one transaction that is ROLLED BACK at the end,
-- so the 500,000 fake rows and the dropped indexes never become permanent.

BEGIN;

-- 500k fake transactions from 5,000 users; ~1% still stuck in RECEIVED.
INSERT INTO transactions (packet_hash, status, sender_vpa, receiver_vpa, amount,
                          signed_at, received_at, updated_at, bridge_node_id, hop_count)
SELECT encode(sha256(('bench-' || i)::bytea), 'hex'),
       CASE WHEN i % 100 = 0 THEN 'RECEIVED' ELSE 'SETTLED' END,
       'user' || (i % 5000) || '@demo',
       'user' || ((i * 7) % 5000) || '@demo',
       (i % 900) + 1,
       now() - (i || ' seconds')::interval,
       now() - (i || ' seconds')::interval,
       now() - (i || ' seconds')::interval,
       'bridge-' || (i % 50),
       (i % 5) + 1
FROM generate_series(1, 500000) AS i;

ANALYZE transactions;

\echo
\echo '================ WITH indexes ================'
\echo '--- Q1: user42 sent payments, newest 20'
EXPLAIN (ANALYZE, COSTS OFF)
SELECT id, receiver_vpa, amount, received_at FROM transactions
WHERE sender_vpa = 'user42@demo' ORDER BY received_at DESC LIMIT 20;

\echo '--- Q2: retry job batch: oldest 100 packets stuck in RECEIVED for > 1 hour'
EXPLAIN (ANALYZE, COSTS OFF)
SELECT id FROM transactions
WHERE status = 'RECEIVED' AND received_at < now() - interval '1 hour'
ORDER BY received_at LIMIT 100;

\echo '--- Q3: ALL stuck packets (~5,000 rows scattered over the table, no LIMIT)'
EXPLAIN (ANALYZE, COSTS OFF)
SELECT id FROM transactions
WHERE status = 'RECEIVED' AND received_at < now() - interval '1 hour';

DROP INDEX idx_tx_sender_received;
DROP INDEX idx_tx_status_received;

\echo
\echo '================ WITHOUT indexes ================'
\echo '--- Q1: user42 sent payments, newest 20'
EXPLAIN (ANALYZE, COSTS OFF)
SELECT id, receiver_vpa, amount, received_at FROM transactions
WHERE sender_vpa = 'user42@demo' ORDER BY received_at DESC LIMIT 20;

\echo '--- Q2: retry job batch: oldest 100 packets stuck in RECEIVED for > 1 hour'
EXPLAIN (ANALYZE, COSTS OFF)
SELECT id FROM transactions
WHERE status = 'RECEIVED' AND received_at < now() - interval '1 hour'
ORDER BY received_at LIMIT 100;

\echo '--- Q3: ALL stuck packets (~5,000 rows scattered over the table, no LIMIT)'
EXPLAIN (ANALYZE, COSTS OFF)
SELECT id FROM transactions
WHERE status = 'RECEIVED' AND received_at < now() - interval '1 hour';

ROLLBACK;
