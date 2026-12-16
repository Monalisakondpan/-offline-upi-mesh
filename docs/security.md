# Security, rate limiting and caching

This covers authentication, authorization, the UPI PIN, rate limiting and the Redis
features. Every claim below is covered by a test in `src/test`.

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

## Not done (on purpose, for a demo)

- Refresh tokens (users simply log in again after 60 minutes).
- HTTPS: would be terminated at the gateway or a cloud load balancer; local traffic is plain HTTP.
- Asymmetric JWT signing (RS256 + JWKS): today every service holds the shared HMAC key, so any
  of them could mint tokens. With a key pair only payment-service could. See
  [system-design.md](system-design.md#9-trade-offs-and-what-production-would-change).
