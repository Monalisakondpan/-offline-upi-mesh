"""Per-user limit on AI questions (a local LLM answer costs seconds of CPU).

Fixed one-minute window in Redis: INCR upi:ai:rl:{user}:{minute}, expire after 2 minutes.
Simpler than payment-service's token bucket and fine for a coarse cost limit.
Fails open if Redis is down: the gateway's per-IP limit still applies.
"""
from __future__ import annotations

import logging
import time

log = logging.getLogger(__name__)


class RateLimiter:
    def __init__(self, redis, per_minute: int):
        self.redis = redis
        self.per_minute = per_minute

    def allow(self, user: str) -> tuple[bool, int]:
        """Returns (allowed, seconds until the window resets)."""
        if self.redis is None or self.per_minute <= 0:
            return True, 0
        now = time.time()
        window = int(now // 60)
        key = f"upi:ai:rl:{user}:{window}"
        try:
            pipe = self.redis.pipeline()
            pipe.incr(key)
            pipe.expire(key, 120)
            count = pipe.execute()[0]
        except Exception as e:
            log.warning("AI rate limit skipped, Redis unavailable: %s", e)
            return True, 0
        return count <= self.per_minute, int(60 - now % 60) + 1
