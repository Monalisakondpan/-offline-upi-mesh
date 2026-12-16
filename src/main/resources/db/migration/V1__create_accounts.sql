-- Simulated bank accounts. In a real system these live in the bank's core;
-- for the demo we own the ledger.
CREATE TABLE accounts (
    vpa          VARCHAR(100)   PRIMARY KEY,          -- e.g. alice@demo
    holder_name  VARCHAR(100)   NOT NULL,
    balance      NUMERIC(19, 2) NOT NULL,
    version      BIGINT         NOT NULL DEFAULT 0,   -- optimistic locking (@Version)
    CONSTRAINT ck_accounts_balance_non_negative CHECK (balance >= 0)
);
