"""In-process sliding-window rate limiting (app slice 9).

Deliberately simple: state lives in this process's memory, which is
correct for the v1 single-instance deployment (one gunicorn worker on
one host). If robot-service ever runs multiple workers/replicas, this
must move to a shared store (Redis/DB) or each instance will enforce
its own separate quota. Limits are configured by environment in
service/auth.py; a limit of 0 disables that bucket.
"""

import hashlib
import threading
import time
from collections import OrderedDict, deque

# Hard bounds on limiter memory (#146). Keys can be attacker-chosen
# (login usernames, client IPs), so neither the number of keys nor
# the size of one key may grow without limit inside a window: a
# flood of fresh keys must not OOM the single worker. Overlong keys
# are hashed to a fixed size; once MAX_KEYS distinct keys are held,
# the least-recently-used key is evicted to make room. Eviction can
# reset an idle bucket early under flood, which is the deliberate
# trade: bounded memory and legitimate requests still admitted,
# rather than fail-closed lockout of everyone new.
MAX_KEYS = 10_000
MAX_KEY_LENGTH = 128


class RateLimitExceeded(Exception):
    def __init__(self, retry_after_seconds):
        super().__init__('rate limit exceeded')
        self.retry_after_seconds = max(1, int(retry_after_seconds + 0.999))


def _bounded_key(key):
    """Key as stored: overlong keys hashed to a fixed size (#146),
    so one key cannot carry an unbounded attacker-chosen string
    into limiter memory. The prefix keeps a hashed key distinct
    from any literal key of the same spelling."""
    if len(key) <= MAX_KEY_LENGTH:
        return key
    digest = hashlib.sha256(
        key.encode('utf-8', 'surrogatepass')).hexdigest()
    return 'sha256:' + digest


class SlidingWindowRateLimiter:
    """At most `limit` hits per key inside any `window_seconds` span.

    Holds at most `max_keys` keys (least-recently-used evicted), so
    memory is bounded however many distinct keys arrive (#146).
    """

    def __init__(self, limit, window_seconds, clock=time.monotonic,
                 max_keys=MAX_KEYS):
        self.limit = limit
        self.window_seconds = window_seconds
        self._clock = clock
        self._max_keys = max(1, max_keys)
        self._hits = OrderedDict()
        self._lock = threading.Lock()

    def check(self, key):
        """Record a hit for key, or raise RateLimitExceeded."""
        if self.limit <= 0:
            return
        key = _bounded_key(key)
        now = self._clock()
        cutoff = now - self.window_seconds
        with self._lock:
            hits = self._hits.get(key)
            if hits is None:
                while len(self._hits) >= self._max_keys:
                    self._hits.popitem(last=False)
                hits = deque()
                self._hits[key] = hits
            else:
                self._hits.move_to_end(key)
            while hits and hits[0] <= cutoff:
                hits.popleft()
            if len(hits) >= self.limit:
                raise RateLimitExceeded(hits[0] + self.window_seconds - now)
            hits.append(now)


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
