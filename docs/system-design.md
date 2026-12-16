# System design

How the offline UPI mesh is built, why it is split the way it is, and what
happens when parts of it fail or get busy. Every number on this page was
measured on the setup in this repo (one laptop, Docker Desktop).

## 1. The problem

A person in a basement with no signal wants to pay someone. Their phone
encrypts the payment and hands it to nearby phones over Bluetooth. The phones
pass it along until one of them gets internet (a "bridge") and uploads it to
the bank. The bank must:

- read packets that untrusted phones carried, and notice any tampering
- move the money **exactly once**, even if three bridges upload the same packet at the same moment
- refuse old packets replayed later
- tell the sender and the receiver, live, how it ended

## 2. Architecture

```
                         ┌───────────────────────────── Docker Compose / Kubernetes ─────────────────────────────┐
                         │                                                                                        │
 browser ──HTTP/WS──► gateway (NGINX) ──┬── /api/mesh/**, /api/demo/** ──► mesh-simulator ×1                     │
 (dashboard)             │  routing      │                                   (simulated phones; encrypts,         │
                         │  balancing    │                                    gossips, uploads THROUGH the gateway)│
 k6 / real phones ──────►│  rate limits  ├── /ws ─────────────────────────► notification-service ×2              │
                         │  request ids  │                                   (STOMP over WebSocket)    ▲            │
                         │               │                                                             │ upi.events│
                         │               └── everything else ────────────► payment-service ×2..4 ─────┤ (fanout)  │
                         │                                                   login/JWT, accounts,       │            │
                         │                                                   bridge uploads, admin      │            │
                         │                                                        │ outbox + publish    │            │
                         │                                                        ▼                     │            │
                         │                                                   RabbitMQ: upi.settlement.q ┘            │
                         │                                                        │                                  │
                         │                                                        ▼                                  │
                         │                                                   settlement-worker ×1..4                 │
                         │                                                   (decrypt, PIN check, move money)        │
                         │                                                                                           │
                         │   PostgreSQL (ledger, outbox, locks)   ·   Redis (dedup, rate limits, revoked tokens, cache) │
                         └───────────────────────────────────────────────────────────────────────────────────────────┘
```

| Service | Replicas | Owns | Talks to |
|---|---|---|---|
| **gateway** (NGINX) | 1 (Compose), 2 (K8s) | nothing: routing only | all services |
| **payment-service** | 2..4, autoscaled on CPU | the ledger, users, JWT issuing | Postgres, Redis, RabbitMQ |
| **settlement-worker** | 1..4, autoscaled on CPU | nothing new: same code as payment-service, worker role | Postgres, Redis, RabbitMQ |
| **mesh-simulator** | 1 | the simulated phones (in memory) | payment-service, via the gateway |
| **notification-service** | 2 | open WebSocket connections | RabbitMQ, Redis |

Request path of one payment:

1. `POST /api/demo/send` → gateway → **mesh-simulator** encrypts it with the bank's public key (fetched once from `GET /api/server-key`) and puts it on `phone-sender`.
2. `POST /api/mesh/gossip`: copies hop between phones, and each hop uses one TTL.
3. `POST /api/mesh/flush`: the bridge phone uploads to `POST /api/bridge/ingest` **through the gateway**, forwarding the user's JWT.
4. **payment-service** hashes the ciphertext, claims the hash in Redis (`SET NX`), and writes the transaction (`RECEIVED`) and an outbox row in **one** database transaction. It publishes the id to RabbitMQ and answers `202 ACCEPTED`. The p95 of this step is about 50 ms.
5. A **settlement-worker** takes the message, decrypts it, checks freshness and the PIN, then locks both accounts in a fixed order and moves the money. The transaction ends `SETTLED` or `REJECTED`.
6. The worker publishes a `PaymentEvent` to the `upi.events` fanout. **Every** notification-service replica receives it and pushes it to whichever of its browsers belong to the sender, the receiver or an admin. About 100 ms after upload, the receiver sees it on screen.

## 3. Why these service boundaries

The split follows **how each part scales and fails**, not a "one service per noun" rule.

| Split | Why it is a separate deployable |
|---|---|
| **settlement-worker** vs **payment-service API** | Settling costs CPU: an RSA-2048 decrypt plus a BCrypt PIN check, about 60 ms of CPU each. Answering uploads is cheap. Running them as separate deployments lets each scale on its own: when the queue grows you add workers, and API latency does not suffer. They share code and a database on purpose, because they are one bounded context (the ledger). Splitting the database would trade a local ACID transaction for a distributed saga, with nothing gained here. |
| **notification-service** | WebSocket connections are long-lived and scale with *people online*, not *payments per second*. Keeping them in their own process means a payment-service deploy or crash does not drop every browser's connection, and the reverse. It needs no database: sessions are named by VPA, which the event already carries. |
| **mesh-simulator** | In real life this is the phone. Making it a separate service that may only use the bank's **public HTTP API** proves the API is enough: the same contract a real Android app would use. It holds no money and runs as one replica, because the mesh is a single shared in-memory world in this demo. |
| **gateway** | One entry point gives one place for routing, TLS (in production), per-IP rate limits, request ids and load balancing. The browser only ever talks to one origin, so there is no CORS. |

What is deliberately **not** split: users/auth into their own service. Login is
part of payment-service, and the other services verify its JWTs with the shared key.
A separate identity provider (Keycloak, Auth0) would be the next step. For a
demo it would add a moving part without showing anything new.

## 4. How the services talk

| From → to | How | Why that way |
|---|---|---|
| browser → services | HTTP/JSON and STOMP over WebSocket, through the gateway | one origin, one port |
| mesh-simulator → payment-service | HTTP, **through the gateway**, user's JWT forwarded | same path as a real phone; the bank applies its own auth, rate limits and audit |
| payment-service → settlement-worker | RabbitMQ quorum queue, plus a transactional outbox | the upload returns in ~50 ms whatever settlement costs; durable; retries; dead-letter queue |
| worker → notification-service | RabbitMQ **fanout** exchange | every replica needs every event; neither side knows about the other |
| everyone → Redis | revoked-token check (`upi:jwt:revoked:{jti}`) | logout works in every service at once |

Contracts between services are tested on both sides:
- `PhoneCryptoTest` (mesh-simulator) decrypts its own packets exactly the way payment-service does and checks the JSON field names.
- `RabbitEventsIntegrationTest` (notification-service) publishes a message byte-for-byte as payment-service does, on a real RabbitMQ, and checks that it reaches the browser.

## 5. Data and consistency

- **The ledger is in one PostgreSQL database.** Money moves in a single ACID transaction that locks both accounts in alphabetical VPA order, so there are no deadlocks and no lost updates. That design was proven at 200 payments/s in phase 3.
- **Exactly once, from at-least-once parts.** Uploads, queue deliveries and retries can all repeat. Three layers make repeats harmless:
  1. a Redis claim on the ciphertext hash (fast path)
  2. a **unique index** on `packet_hash` (the database has the final say)
  3. the worker locks the transaction row and skips payments that have already finished
- **No lost payments when RabbitMQ is down.** The outbox row is written in the same transaction as the payment. Relay and rescue jobs publish whatever is not yet confirmed (ShedLock makes sure only one instance runs each job).
- **Nothing stuck forever.** `AbandonedPaymentSweeper` closes payments that have been unfinished for 15 minutes with nothing left to retry them. On first run it found and closed 172 left over from an early load test. **Reconciliation** checks every 5 minutes that `balance = opening + received − sent` for every account.
- **Redis can be lost.** It holds only things that can be rebuilt: dedup claims (the database index still blocks duplicates), rate-limit buckets, the account cache and revoked tokens (which expire with the token anyway).

## 6. Scaling

| Knob | Compose | Kubernetes |
|---|---|---|
| API replicas | `--scale payment-service=N` | HPA 2→4 at 70 % CPU |
| Worker replicas | `--scale settlement-worker=N` | HPA 1→4 at 60 % CPU |
| WebSocket replicas | `--scale notification-service=N` | replicas: 2 |
| Consumers per worker | `upi.queue.workers=4-8` | same |

**Measured** (laptop, Docker Desktop, 14 cores):

| Test | Result |
|---|---|
| 50 payments/s for 60 s **through the gateway**, 2 API replicas + 1 worker | 3,000/3,000 settled, 0 errors, upload p95 **49 ms**, queue empty when uploads stopped |
| Load split across the 2 API replicas (`least_conn`) | 1,690 / 1,628 uploads |
| Earlier, 200 payments/s (one process) | 5,988/5,988 settled; the queue absorbed the burst and drained 49 s later |

Where it stops scaling: settlement is **CPU-bound** (RSA + BCrypt). Adding
workers helps only while there are free cores. Beyond one machine it needs
more nodes, and the database becomes the next limit: every settlement locks
two account rows. For a real bank-sized load you would partition accounts
(sharding by VPA), which the fixed lock order already makes safe.

## 7. Failure modes

| What fails | What happens | Why |
|---|---|---|
| One payment-service replica | Gateway health check marks it down; requests go to the others (`max_fails=3`). In K8s the readiness probe removes it from the Service. | stateless replicas |
| RabbitMQ | Uploads still answer 202; payments wait in the outbox; the relay publishes them when it is back. Live updates pause. | transactional outbox |
| A worker mid-payment | Message not acknowledged → redelivered to another worker → payment row locked, finished payments skipped. | at-least-once + idempotent settle |
| A payment that keeps failing | 3 attempts with back-off, then the **dead-letter queue**; Grafana alert fires. | poison-message isolation |
| Redis | Rate limiting fails **open** (logged), dedup falls back to the database unique index, revocation checks fail open (logged). | Redis holds nothing that can't be rebuilt |
| notification-service | Browsers reconnect (to any replica); the dashboard re-reads the ledger every 5 s anyway. | notifications are best-effort; the ledger is the truth |
| Postgres | Readiness probes fail → no traffic; nothing is accepted that cannot be recorded. | the ledger is the one thing that must not lie |
| The bank's RSA key changes | Packets already in the mesh can't be decrypted → `INVALID`. So the key is **shared and stable**: one Secret in K8s, one volume with a file lock in Compose. | |

## 8. Security, in one place

- **Authentication:** JWT (HS256) issued by payment-service. Logout writes the token id to Redis, and every service checks it.
- **Authorization:** roles (USER, ADMIN), checked by each service for its own endpoints. Users only ever see their own transactions.
- **PIN:** SHA-256 on the phone, BCrypt at the bank, locked after 3 wrong tries.
- **Packets:** hybrid RSA-OAEP + AES-256-GCM. Relay phones can't read them, and any tampering fails decryption.
- **Rate limiting:** the gateway limits per IP; payment-service limits per user. Tomcat only trusts `X-Forwarded-For` from private-network proxies.
- **Containers:** run as non-root uid 10001 with no Linux capabilities and the default seccomp profile. Kubernetes Secrets hold the keys.

Details: [security.md](security.md).

## 9. Trade-offs and what production would change

| Here | Production |
|---|---|
| Shared HMAC key for JWTs | Asymmetric keys (RS256/ES256) published as a JWKS, so services can verify tokens but never mint them |
| One Postgres, one RabbitMQ node, one Redis | Managed HA Postgres with replicas, a 3-node RabbitMQ cluster (quorum queues already support it), Redis Sentinel or Cluster |
| RSA private key in a Kubernetes Secret | HSM / cloud KMS; decryption as a KMS call |
| NGINX gateway Deployment | A cloud load balancer or the Kubernetes Gateway API, plus TLS |
| HPA on CPU | KEDA scaling the workers on queue length, which is more direct than CPU |
| Mesh simulated in memory | Android app with BLE GATT; the HTTP contract stays the same |
