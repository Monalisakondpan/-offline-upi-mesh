# Security, rate limiting and caching

This covers authentication, authorization, the UPI PIN, rate limiting, the Redis
features and vulnerability scanning. Every claim about the application's behaviour is
covered by a test in `src/test`.

## Authentication: who are you?

`POST /api/auth/login` takes a username and password and returns a **JWT access token**.
Every other API call sends it as `Authorization: Bearer <token>`.

```json
{ "iss": "upi-offline-mesh", "sub": "alice", "role": "USER", "vpa": "alice@demo",
  "iat": 1765871234, "exp": 1765874834, "jti": "0b7c…" }
```

| Decision | Why |
|---|---|
| Passwords stored as **BCrypt** hashes | Slow by design and salted per password, so a stolen table is expensive to crack. |
| Token signed with **HMAC-SHA256** | The server checks a token without a database lookup, and nobody can change `role` or `vpa` without breaking the signature (`SecurityTest.tamperedTokenIsRejected`). |
| **Stateless**: no sessions, no cookies | Any server instance can check any token, which is needed once there are several replicas behind a load balancer. And because the browser never attaches credentials by itself, CSRF does not apply. |
| Same error for unknown user and wrong password | The login endpoint does not reveal which usernames exist. |
| 60-minute lifetime | Limits the damage if a token leaks. |
| **Logout = revocation list in Redis** | JWTs can't be deleted. On logout the token's `jti` goes into Redis (`upi:jwt:revoked:{jti}`) with a TTL equal to the token's remaining life, and every request checks it. |

The signing key comes from the `JWT_SECRET` environment variable. The built-in value is for
local development only, and the app logs a warning while it is in use.

## Authorization: what may you do?

Two roles, enforced in `SecurityConfig` for each URL, plus ownership checks in the controllers.

| Action | USER | ADMIN |
|---|---|---|
| Send money (`POST /api/demo/send`) | from **their own account only** | ✗ (has no account) |
| Own balance (`GET /api/me`) | ✓ | ✓ (no account) |
| Transactions | only ones they sent or received | all |
| Someone else's transaction by id | **404**, so ids can't be probed | ✓ |
| All accounts (`GET /api/accounts`) | ✗ 403 | ✓ |
| Unlock a PIN, reset the mesh | ✗ 403 | ✓ |
| Upload packets as a bridge, drive the mesh simulator | ✓ | ✓ |

## UPI PIN

The sender's phone puts `SHA-256(PIN)` **inside the encrypted packet**, so phones relaying it
cannot see it. The server stores only `BCrypt(SHA-256(PIN))` and checks it during settlement,
in the same database transaction as the payment.

- Wrong PIN → `REJECTED (invalid_pin)`, and no money moves.
- **3 wrong PINs in a row lock the PIN** (`invalid_pin_now_locked`, then `pin_locked`)
  until an admin unlocks it. A correct PIN resets the counter.
- Known trade-off: anyone with the server's public key can create packets, so an attacker
  could lock someone's PIN on purpose with three bad packets. Real UPI accepts the same
  trade-off: PIN lockouts protect the money first, at the cost of availability.

## Rate limiting

A **token bucket** for each caller: a bucket holds N tokens and refills steadily, and each
request spends one. Short bursts are allowed; sustained floods get **HTTP 429** with a
`Retry-After` header.

| Endpoint | Limit | Counted per | Protects against |
|---|---|---|---|
| `POST /api/auth/login` | 5 / min | client IP | password guessing |
| `POST /api/bridge/ingest` | 60 / min | user | one bridge flooding the server |
| any other `/api/**` | 300 / min | user or IP | general abuse |

The bucket lives in Redis and is updated by **one Lua script** (`RedisRateLimiter`). Redis
runs a script atomically, so two server instances can never both spend the last token. The
script also reads the time from Redis (`TIME`), so servers with slightly different clocks
still agree.

In front of all services the **gateway** (NGINX `limit_req`) adds per-IP limits: a
general one (100 requests/s with a burst of 200) and a stricter one for sending money
from the simulated phone (`POST /api/demo/send`: 30 / min). Behind the gateway,
Tomcat takes the client IP from `X-Forwarded-For`, but only when the request comes
from a private-network address, so nobody on the internet can choose their own bucket.

### Across services

payment-service **issues** the JWTs. mesh-simulator and notification-service only
**verify** them, with the same key and issuer, and check the same Redis
revocation key, so logging out works everywhere at once. mesh-simulator forwards
the user's token when it uploads to the bank, so the bank applies its own
authentication and per-user limits to every upload.

If Redis is down, requests are **allowed** and a warning is logged. This is a deliberate
choice: an outage of the limiter should not take payments down with it.

## What Redis holds

| Key | Type | Expires | Purpose |
|---|---|---|---|
| `upi:idem:{packetHash}` | string | 24 h | Duplicate gate: `SET NX EX`, shared by all instances |
| `upi:rl:{bucket}` | hash `{tokens, ts}` | 2 × period when idle | Rate-limit buckets |
| `upi:jwt:revoked:{jti}` | string | token's remaining lifetime | Logged-out tokens |
| `upi:cache:accounts::{vpa}` | JSON | 5 min | Account cache (no PIN hash) |

Redis runs with `maxmemory-policy noeviction`: if it is ever full, Redis returns errors
instead of silently deleting keys. A silently deleted duplicate-check entry would weaken the
duplicate protection. (The database's unique `packet_hash` would still catch the duplicate.)

## Caching

Each logged-in dashboard asks for its balance every 3 seconds, so `AccountService.get` is
cached (**cache-aside**). Correctness rules:

1. Settlement and PIN changes **evict** the affected accounts.
2. Eviction happens **after the database transaction commits**. If it happened before, a
   read running at the same moment could put the old balance straight back into the cache.
3. A 5-minute TTL is a safety net for anything missed.
4. Cached values are `AccountView` records, which never contain the PIN hash.

## Concurrency: same sender, same moment

Two different payments from the same sender settling together both update the sender's
balance row. `@Version` (optimistic locking) makes the second commit fail instead of
overwriting the first. The pipeline then **retries the settlement up to 4 times on fresh
data**, with a small random delay so the retries don't collide again
(`IdempotencyConcurrencyTest.concurrentPaymentsFromSameSenderAllSettle`).

## Vulnerability scanning: libraries, images, Kubernetes

**How it is found.** Every push to `main` builds the four images and scans them with
[Trivy](https://trivy.dev) (CI job "image", High and Critical issues that have a fix). The
results appear in the repository's **Security** tab. The same scan, plus secrets and
misconfigurations across the whole repository, runs locally with Docker:

```
docker run --rm -v //var/run/docker.sock:/var/run/docker.sock ghcr.io/aquasecurity/trivy image --severity CRITICAL,HIGH --ignore-unfixed upimesh/payment-service:local
docker run --rm -v "$PWD":/src ghcr.io/aquasecurity/trivy fs --scanners vuln,secret,misconfig /src
```

**Triage, 19 Dec 2026.** The Security tab showed 304 open alerts. They were about 40 distinct
issues, repeated in each image and kept from older scans, and none of them in this project's
own code. The image scan went from 112 High/Critical issues to 6 (the same 2 in each Java image):

| Where | Issue | Fix |
|---|---|---|
| Alpine base image of the 3 Java services: BusyBox, SQLite, OpenSSL (19 per image) | Packages older than Alpine's patched versions | `apk upgrade` in the runtime stage of the `Dockerfile`, so each build takes the latest fixes |
| Tomcat 10.1.55, Jackson 2.21.4, Netty 4.1.135, PostgreSQL driver 42.7.11, Log4j API 2.24.3, RabbitMQ client 5.25.0 (versions chosen by Spring Boot 3.5.16) | Known CVEs, Critical for Tomcat | Patch versions pinned in the three `pom.xml` files (same release lines: 10.1.63, 2.21.10, 4.1.142, 42.7.15, 2.25.6, 5.39.0). All 140 tests pass |
| AI service image: pip's bundled copy of setuptools 70.3.0 | CVE-2025-47273 | pip and setuptools are removed after installing: only needed to build the image |
| Kubernetes manifests | Writable root filesystem, Redis/PostgreSQL/RabbitMQ running as root with default Linux capabilities, no CPU limits, no explicit namespace or image tag | Every container now runs as a non-root user, with a read-only root filesystem (writable `emptyDir` only where needed), no privilege escalation, all capabilities dropped, the default seccomp profile, a CPU limit, and an explicit namespace and image tag. Verified on Docker Desktop Kubernetes: all pods ready, a payment settles, reconciliation clean |
| `Dockerfile` `ENV KEY_DIR` | Flagged as a secret (by Trivy and Docker's build check) | It is only a folder name; moved to `application-docker.properties` |

**What is left, and why it is accepted:**

| Finding | Why it stays |
|---|---|
| Spring Framework 6.2.19: CVE-2026-47884 (XsltView), CVE-2026-47890 (Server-Sent Events with view fragments), CVE-2026-59281 (form errors rendered as HTML) | Fixed only in Spring Framework 7 (Spring Boot 4), a major upgrade that was declined for now. None is reachable here: no `XsltView`, no Server-Sent Events (live updates use WebSocket), and `getFieldErrors()` only builds JSON error bodies, never HTML. Revisit when moving to Spring Boot 4 |
| Kubernetes KSV-0020/0021: Redis, PostgreSQL and RabbitMQ run with uid/gid below 10000 | Their official images own their data files as uid 999 or 100; they still run as non-root |
| Kubernetes KSV-0125: images from public registries | Enforcing an allow-list of registries is a cluster admission policy (Kyverno, Gatekeeper), not part of these manifests |
| Kubernetes KSV-01010: "sensitive" ConfigMap | False positive: the keys it names are `REDIS_PORT`, `RABBITMQ_PORT` and a rate limit. Passwords are in Secrets |
| `keys/server-private.pem` | The bank's private key, generated at first start on the developer's machine. Git-ignored and never committed; Kubernetes gets it as a Secret |

## Not done (on purpose, for a demo)

- Refresh tokens (users simply log in again after 60 minutes).
- HTTPS: would be terminated at the gateway or a cloud load balancer; local traffic is plain HTTP.
- Asymmetric JWT signing (RS256 + JWKS): today every service holds the shared HMAC key, so any
  of them could mint tokens. With a key pair only payment-service could. See
  [system-design.md](system-design.md#9-trade-offs-and-what-production-would-change).
