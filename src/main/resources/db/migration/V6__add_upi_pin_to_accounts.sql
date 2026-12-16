-- UPI PIN per account. The sender's phone puts SHA-256(PIN) inside the
-- encrypted packet; the server stores only a BCrypt hash of that value and
-- compares the two during settlement.
--
-- Three wrong PINs in a row lock the account's PIN until an admin unlocks it,
-- which stops anyone holding the server's public key from guessing PINs.
ALTER TABLE accounts ADD COLUMN pin_hash VARCHAR(100);
ALTER TABLE accounts ADD COLUMN pin_failed_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE accounts ADD COLUMN pin_locked BOOLEAN NOT NULL DEFAULT FALSE;

-- Demo PIN for every seeded account: 1234
UPDATE accounts SET pin_hash = '$2a$10$yy2RCXLT2mZyP3drIiOjZOBSWbdAfvqwcpOa9xqsHKvHRwZGogPES';

ALTER TABLE accounts ALTER COLUMN pin_hash SET NOT NULL;
