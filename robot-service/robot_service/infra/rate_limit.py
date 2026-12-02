"""In-process sliding-window rate limiting (app slice 9).

Deliberately simple: state lives in this process's memory, which is
correct for the v1 single-instance deployment (one gunicorn worker on
one host). If robot-service ever runs multiple workers/replicas, this
must move to a shared store (Redis/DB) or each instance will enforce
its own separate quota. Limits are configured by environment in
service/auth.py; a limit of 0 disables that bucket.
"""

import threading
import time
from collections import deque


class RateLimitExceeded(Exception):
    def __init__(self, retry_after_seconds):
        super().__init__('rate limit exceeded')
        self.retry_after_seconds = max(1, int(retry_after_seconds + 0.999))


class SlidingWindowRateLimiter:
    """At most `limit` hits per key inside any `window_seconds` span."""

    def __init__(self, limit, window_seconds, clock=time.monotonic):
        self.limit = limit
        self.window_seconds = window_seconds
        self._clock = clock
        self._hits = {}
        self._lock = threading.Lock()

    def check(self, key):
        """Record a hit for key, or raise RateLimitExceeded."""
        if self.limit <= 0:
            return
        now = self._clock()
        cutoff = now - self.window_seconds
        with self._lock:
            hits = self._hits.setdefault(key, deque())
            while hits and hits[0] <= cutoff:
                hits.popleft()
            if len(hits) >= self.limit:
                raise RateLimitExceeded(hits[0] + self.window_seconds - now)
            hits.append(now)
            # Opportunistic cleanup so one-off keys (scanners rotating
            # usernames/IPs) do not grow the dict without bound.
            if len(self._hits) > 10000:
                stale = [k for k, v in self._hits.items()
                         if not v or v[-1] <= cutoff]
                for k in stale:
                    del self._hits[k]


# One limiter per (name, limit, window) so environment changes (tests,
# redeploys) pick up fresh buckets instead of stale configuration.
_limiters = {}
_limiters_lock = threading.Lock()


def check_rate_limit(name, key, limit, window_seconds):
    """Raise RateLimitExceeded if `key` is over the named limit."""
    if limit <= 0:
        return
    cache_key = (name, limit, window_seconds)
    with _limiters_lock:
        limiter = _limiters.get(cache_key)
        if limiter is None:
            limiter = SlidingWindowRateLimiter(limit, window_seconds)
            _limiters[cache_key] = limiter
    limiter.check(key)


def reset_rate_limits():
    """Forget all buckets. For tests."""
    with _limiters_lock:
        _limiters.clear()
