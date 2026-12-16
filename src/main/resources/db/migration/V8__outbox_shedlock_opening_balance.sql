-- Phase 3: queue-based settlement, background jobs, reconciliation.

-- Transactional outbox. Accepting a packet inserts the RECEIVED transaction and
-- this row in ONE database transaction. A relay then publishes it to RabbitMQ.
-- Without it, "save to DB" and "publish to queue" are two separate writes:
-- a crash between them would leave a payment that is never processed.
-- The ciphertext stays here (not in the message) and is deleted once the
-- payment reaches a final state.
CREATE TABLE settlement_outbox (
    transaction_id  BIGINT       NOT NULL PRIMARY KEY REFERENCES transactions (id),
    ciphertext      TEXT         NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    published_at    TIMESTAMP WITH TIME ZONE,          -- NULL = not yet handed to RabbitMQ
    publish_count   INT          NOT NULL DEFAULT 0    -- > 1 means the stuck-payment job re-sent it
);
-- The relay's query: rows never published (published_at IS NULL), oldest first.
-- (A partial index WHERE published_at IS NULL would be smaller on PostgreSQL,
-- but the H2 database used by the unit tests does not support them.)
CREATE INDEX idx_outbox_published_created ON settlement_outbox (published_at, created_at);

-- ShedLock: a scheduled job takes a row lock here before running, so with
-- several app instances each job still runs on only one of them at a time.
CREATE TABLE shedlock (
    name        VARCHAR(64)  NOT NULL PRIMARY KEY,
    lock_until  TIMESTAMP WITH TIME ZONE NOT NULL,
    locked_at   TIMESTAMP WITH TIME ZONE NOT NULL,
    locked_by   VARCHAR(255) NOT NULL
);

-- Reconciliation: balance must always equal
--   opening_balance + settled money received - settled money sent.
-- Money only ever moves through SETTLED transactions, so the opening balance
-- of an existing database can be recovered from its ledger.
ALTER TABLE accounts ADD COLUMN opening_balance NUMERIC(19, 2) NOT NULL DEFAULT 0;
UPDATE accounts a SET opening_balance = a.balance
    - COALESCE((SELECT SUM(t.amount) FROM transactions t
                WHERE t.status = 'SETTLED' AND t.receiver_vpa = a.vpa), 0)
    + COALESCE((SELECT SUM(t.amount) FROM transactions t
                WHERE t.status = 'SETTLED' AND t.sender_vpa = a.vpa), 0);
