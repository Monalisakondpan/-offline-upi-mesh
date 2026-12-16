-- Indexes for the queries the system actually runs (see docs/indexing.md).
--
-- "My sent payments, newest first"  ->  WHERE sender_vpa = ? ORDER BY received_at DESC
CREATE INDEX idx_tx_sender_received   ON transactions (sender_vpa, received_at DESC);

-- "My received payments, newest first"
CREATE INDEX idx_tx_receiver_received ON transactions (receiver_vpa, received_at DESC);

-- "Packets stuck in a state for too long" (used by the retry job later):
--   WHERE status = 'RECEIVED' AND received_at < now() - interval '5 minutes'
CREATE INDEX idx_tx_status_received   ON transactions (status, received_at);
