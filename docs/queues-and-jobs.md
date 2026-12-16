# Queues, background jobs and live updates

## Why a queue?

A bridge is a stranger's phone that just found 4G. It may upload dozens of
packets at once, and each packet costs the server ~70 ms of CPU (RSA decryption
plus a deliberately slow BCrypt PIN check). Doing that inside the HTTP request means:

- the phone waits for work it does not care about (it only carries the packet);
- a burst ties up web threads and database connections, and everyone's
  dashboard slows down;
- if the server is busy, the upload fails and the phone has to try again later.

So the server **accepts** a packet in a few milliseconds and **settles** it in the background:

```
 bridge ──POST /api/bridge/ingest──►  accept (few ms)                     202 ACCEPTED ──► bridge
                                       1 SHA-256 of ciphertext
                                       2 Redis SET NX            (duplicate? → 200 DUPLICATE_DROPPED)
                                       3 ONE DB transaction:
                                           transactions  RECEIVED
                                           settlement_outbox  (ciphertext)
                                       4 publish {txId} ─────────────┐ (publisher confirm)
                                                                     ▼
                                              ┌──────── RabbitMQ ─────────────────────┐
                                              │ upi.settlement.q  (quorum, durable)   │
                                              │      │ 3 failed attempts              │
                                              │      ▼                                │
                                              │ upi.settlement.dlq (dead letters)     │
                                              └──────┬────────────────────────────────┘
                                                     ▼
                              SettlementWorker ×4–8: decrypt → validate → fresh? → lock rows → settle
                                                     │
                                                     ▼  PaymentEvent
                                              upi.events (fanout) ──► every app instance
                                                                       └─► WebSocket: sender, receiver, admins
```

`upi.ingest.mode=sync` keeps the old one-step behaviour (no RabbitMQ needed);
most unit tests use it.

## Reliability design (interview version)

| Problem | Solution here |
|---|---|
| **Dual write:** DB commit succeeds, publish to RabbitMQ fails (or the app crashes in between): a payment nobody processes | **Transactional outbox.** The transaction row and the outbox row are one DB transaction. The publish happens after commit; if it fails, `OutboxRelayJob` re-publishes from the table within ~2 s. |
| Broker says "sent" but lost it | **Publisher confirms:** an outbox row is marked published only after RabbitMQ confirms it stored the message. |
| Broker or worker crashes mid-processing | **Durable quorum queue** and manual ack: a message is removed only after the worker finishes. Otherwise it is redelivered. |
| Redelivery means the same payment may be processed twice (**at-least-once**) | **Idempotent consumer:** the worker locks the transaction row (`SELECT … FOR UPDATE`) and skips payments that are already final. `markFailed` and `markDecrypted` are no-ops on repeat. |
| A message that keeps failing blocks or loops forever (**poison message**) | 3 attempts with back-off (0.5 s, 1 s), then **dead-letter queue**. Unknown transaction ids go straight there. Alert: `DeadLetteredPayments`. |
| Payment published but never finished (message dead-lettered during a DB outage) | **Rescue job** re-sends payments that are still unfinished 2 min after publishing, up to 5 times; then `upi_outbox_given_up` + alert for a human. |
| Ciphertexts kept forever | **Cleanup job** deletes outbox rows of finished payments (data minimisation). |
| Jobs run N times with N app instances | **ShedLock:** each job takes a lock row in the `shedlock` table, using DB time. One instance runs it. |
| Did money move outside the ledger? | **Reconciliation job** (every 5 min): for every account, `balance = opening_balance + settled received − settled sent`, in one SQL statement (one consistent snapshot). Mismatch → ERROR log, metric, `ReconciliationMismatch` alert. Admins can also run it from the dashboard. |

## Background jobs

| Job | Every | What |
|---|---|---|
| `outbox-relay` | 2 s | Publish accepted payments that RabbitMQ has not confirmed |
| `outbox-rescue` | 30 s | Re-send payments unfinished 2 min after publishing (max 5×) |
| `outbox-cleanup` | 60 s | Delete ciphertexts of finished payments |
| `reconciliation` | 5 min | Check every balance against the ledger |
| `abandoned-sweeper` | 60 s | Close payments unfinished for 15 min with nothing left to retry them (FAILED "abandoned") |
| idempotency cache sweep | 60 s | In-memory store only: drop expired hashes |

Intervals live in `application.properties` (`upi.jobs.*`).

## Live updates (WebSocket)

The dashboard opens one **STOMP over WebSocket** connection to `/ws`, which the
gateway routes to **notification-service** (its own service since phase 4: see
[system-design.md](system-design.md)).

- **Authentication:** browsers cannot add headers to a WebSocket handshake, so
  the JWT travels in the STOMP `CONNECT` frame. `StompAuthInterceptor` runs the
  same checks as the REST API (signature, expiry, issuer, not revoked).
- **Authorization:** `SUBSCRIBE /user/queue/payments` is allowed for any user,
  and Spring only routes a user's own messages there. `/topic/ledger` (every
  payment) is ADMIN only. Clients may not `SEND` anything.
- **Scaling:** the in-memory STOMP broker only knows its own instance's
  connections. Workers publish a `PaymentEvent` to the **fanout** exchange
  `upi.events`. Every instance has its own temporary queue on it and forwards
  events to its local browsers, so Bob is notified no matter which instance
  he is connected to or which one settled the payment.
- The STOMP JavaScript client is a **webjar served by the app**. The dashboard
  needs no internet, which fits a project about offline payments.
- Polling remains as a slow (5 s) safety net for mesh devices and dropped connections.

## Load test results (queue mode)

Same laptop and script as [load-testing.md](load-testing.md). "Drained" means
the time after the last upload until every accepted payment was final.

| Rate | Accepted | Settled | Lost | Upload p95 | Drained after |
|---|---|---|---|---|---|
| 100/s × 30 s | 2,997 | 2,997 | 0 | 82 ms | 17.7 s |
| 200/s × 30 s | 5,988 | 5,988 | 0 | 76 ms | 49 s |

- **Uploads stay fast under any burst.** Sync mode needed 179 ms at 100/s and would
  have timed out at 200/s. Queue mode keeps ~80 ms, because the request does almost no work.
- **The workers settle ~65–75 payments/s on this laptop**, and the queue absorbs the rest.
- **More workers did not help:** 16 workers drained 200/s in 51 s (vs 49 s with 4–8)
  and made uploads slower (p95 421 ms). Prometheus showed why: the app process was
  using **90% of all 14 CPU cores**, with zero lock retries. The limit is CPU
  (BCrypt + RSA per payment), not threads, locks or the queue. More workers only
  compete for the same cores. On real hardware, the fix is more machines (phase 4)
  or a cheaper PIN check (for example, a hardware security module doing the verification).

## Try it

1. Log in as **Bob** in one browser window and as **Alice** in a private window.
2. Alice: Inject → Gossip → Upload. The upload says **📥 accepted by the bank**.
3. A moment later Bob sees **💰 ₹… received from alice@demo** pop up, without clicking anything.
4. Admin: the "All Accounts" card shows queue depth, workers and dead letters, and has a
   **🧮 Reconcile ledger now** button.
5. RabbitMQ management UI: http://localhost:15673 (`upimesh` / `upimesh`) shows the
   queues, message rates and the dead-letter queue.
