# Load testing

`loadtest/payments.js` is a [k6](https://k6.io) script that behaves like a crowd of
phones and bridges:

1. Builds a payment (fresh nonce, SHA-256 of the PIN, timestamp).
2. **Encrypts it exactly like a phone does**: AES-256-GCM payload, AES key wrapped
   with the server's RSA-2048 public key (OAEP-SHA256), using k6's WebCrypto API.
3. POSTs it to the real `/api/bridge/ingest` endpoint with a user's JWT.
4. ~10% of packets are uploaded a second time by another bridge, so the
   duplicate check runs under load.

A second scenario plays 5 people refreshing the dashboard (`/api/me`, `/api/transactions`).
Money moves ₹1 at a time between only **four** accounts, which is a deliberately
hostile case: every payment competes for the same few rows.

Pass/fail thresholds: p95 ingest < 300 ms, p95 reads < 200 ms, < 1% HTTP errors,
no `ERROR` or `INVALID` outcomes, every first upload `SETTLED`, every second
upload `DUPLICATE_DROPPED`, and at least one payment settled (so a run that
silently sends nothing cannot pass).

## Run it

```bash
# 1. Start the stack with the rate limits raised (otherwise you measure the limiters)
INGEST_PER_MINUTE=100000 API_PER_MINUTE=100000 LOGIN_PER_MINUTE=100 GATEWAY_RPS=2000 \
  docker compose --profile app up -d --build

# 2. Run k6 in the gateway's network namespace (no install needed): every request
#    goes through NGINX to the payment-service replicas, like a real client's.
docker run --rm --network container:upimesh-gateway -v "$PWD/loadtest:/scripts:ro" \
  grafana/k6:1.4.2 run -e BASE_URL=http://localhost:8080 -e RATE=50 -e DURATION=1m /scripts/payments.js
```

PowerShell: use `${PWD}` and the same command on one line. `RATE` is payments
per second. Logins are limited to 5 per minute per IP, and each run logs in 4
users, so wait a minute between runs (or set `LOGIN_PER_MINUTE=100`).
Watch it live in Grafana (http://localhost:3001) while it runs.

## Results

### Phase 4: microservices behind the gateway

50 payments/s for 60 s through NGINX → 2 payment-service replicas → RabbitMQ →
1 settlement-worker:

| Metric | Result |
|---|---|
| Payments settled (from the ledger, after the queue drained) | **3,000 / 3,000** |
| Errors / invalid / failed | 0 / 0 / 0 |
| Upload p95 (bank answers 202 ACCEPTED) | **49 ms** |
| Dashboard reads p95 | 42 ms |
| Queue empty after the last upload | immediately |
| Uploads per API replica (`least_conn`) | 1,690 / 1,628 |
| Duplicate uploads correctly dropped | 318 |

The final outcomes come from `GET /api/admin/stats`, read from the database. With
several replicas, per-instance Prometheus counters would each show only part of
the traffic; the ledger gives one answer.

### Earlier phases (one process)

Laptop: Intel Core Ultra 5 225H, 16 GB, Docker Desktop (WSL 2). App container
capped at 768 MB. One app instance, PostgreSQL 17, Redis 7.

### Run 1: 20 payments/s → found a correctness bug

| | |
|---|---|
| Payments settled | 1,027 of ~1,330 |
| **`ERROR` outcomes** | **193 (~15%)** |
| p95 ingest latency | 364 ms ✗ |

Log: `Row was updated or deleted by another transaction [Account#bob@demo]`.
Settlement used **optimistic locking** (`@Version`, retry up to 4 times). With
four hot accounts, payments kept colliding and ran out of retries. Nothing was
double-spent (the bridges were told `ERROR`, which means "retry later"), but
in practice those payments failed.

**Fix:** `SettlementService` now takes row locks with `SELECT … FOR UPDATE`
(`AccountRepository.lockByVpa`) **in alphabetical VPA order**. Payments on the
same account now queue instead of failing, and opposite payments (A→B, B→A) can't
deadlock, because both always lock A first. `PostgresIntegrationTest.hotAccountsUnderConcurrencyAllSettleWithoutDeadlock`
reproduces the case (40 simultaneous payments, both directions, real Postgres).
It fails with the old code and passes with the new.

### Run 2: 20/s after the fix

| | |
|---|---|
| Payments settled | 1,200 / 1,200 |
| Duplicates dropped | 117 / 117 |
| Errors | 0 |
| p95 ingest | 134 ms ✓ |

### Run 3: 50/s → found a throughput ceiling

Correct (0 errors) but **p95 5.8 s**, ~25 payments/s max, 625 iterations dropped.
The PIN check uses BCrypt, which is slow on purpose (~60 ms, to resist
brute force), and it ran **while both account rows were locked**. With four
accounts, at most two payments can hold locks at once: 2 / 60 ms ≈ 30/s.

**Fix:** verify the PIN *before* opening the transaction (`SettlementService.settle`
step 1). Only the fast part (lock, check balance, debit, credit, commit) runs
under the lock. The lockout state is still re-checked under the lock, so a PIN
locked meanwhile is still refused.

### Run 4: after both fixes

| Rate | Settled | Errors | p95 ingest | p95 reads |
|---|---|---|---|---|
| 50/s for 30 s | 1,498 | 0 | 115 ms | 36 ms |
| 100/s for 30 s | 2,996 | 0 | 179 ms | 22 ms |

**About 4× the throughput of run 3, and zero failed payments.** Most of the
remaining ~70 ms per payment is RSA decryption plus BCrypt, which is CPU work. That
makes more app instances behind a load balancer the next step (phase 4).

## Lessons (interview version)

- **Optimistic locking suits low contention** and fails badly on hot rows.
  Pessimistic locks with a global lock order are the textbook fix for balances.
- **Keep critical sections short.** Slow work (crypto, hashing, network calls) does
  not belong inside a transaction that holds locks.
- **A load test needs correctness checks, not only latency numbers.** HTTP 200
  responses hid 193 failed payments; the `payments_error` threshold caught them.
- **Make "nothing happened" fail.** The first draft of the script crashed in every
  iteration and still "passed", which is why `payments_settled > 0` exists.
