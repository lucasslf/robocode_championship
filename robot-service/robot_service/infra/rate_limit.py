"""In-process sliding-window rate limiting.

Deliberately simple: state lives in this process's memory, which is
correct for the v1 single-instance deployment (one gunicorn worker on
one host). If this service ever runs multiple workers/replicas, this
must move to a shared store (Redis/DB) or each instance will enforce
its own separate quota -- that, plus per-worker startup init
(migrations/sweep/seed in app.py), is why #247's worker increase
waits on shared state; the GIL stall itself is addressed by moving
jar scanning to a process pool (infra.scanner) and adding threads.
Limits are configured by environment in the API modules; a limit of
0 disables that bucket.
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

    def _bucket(self, key, now):
        """Live hit deque for key (caller holds the lock), with
        expired hits pruned and LRU cardinality capped (#146)."""
        hits = self._hits.get(key)
        if hits is None:
            while len(self._hits) >= self._max_keys:
                self._hits.popitem(last=False)
            hits = deque()
            self._hits[key] = hits
        else:
            self._hits.move_to_end(key)
        cutoff = now - self.window_seconds
        while hits and hits[0] <= cutoff:
            hits.popleft()
        return hits

    def check(self, key):
        """Record a hit for key, or raise RateLimitExceeded."""
        if self.limit <= 0:
            return
        key = _bounded_key(key)
        now = self._clock()
        with self._lock:
            hits = self._bucket(key, now)
            if len(hits) >= self.limit:
                raise RateLimitExceeded(hits[0] + self.window_seconds - now)
            hits.append(now)

    def record(self, key):
        """Record a hit unconditionally; return hits in the window.

        For failure counting (login lockout fix): the caller decides
        what the count means instead of the limiter hard-blocking
        before the fact. Stored hits are capped a little past the
        limit so a distributed flood against one key cannot grow
        the deque without bound inside the window; the returned
        count saturates at that cap, which is past every threshold
        the caller distinguishes.
        """
        if self.limit <= 0:
            return 0
        key = _bounded_key(key)
        now = self._clock()
        cap = self.limit + 64
        with self._lock:
            hits = self._bucket(key, now)
            if len(hits) < cap:
                hits.append(now)
            return len(hits)

    def clear(self, key):
        """Forget one key's hits (e.g. after a successful login)."""
        with self._lock:
            self._hits.pop(_bounded_key(key), None)


# One limiter per (name, limit, window) so environment changes (tests,
# redeploys) pick up fresh buckets instead of stale configuration.
_limiters = {}
_limiters_lock = threading.Lock()


def _get_limiter(name, limit, window_seconds):
    cache_key = (name, limit, window_seconds)
    with _limiters_lock:
        limiter = _limiters.get(cache_key)
        if limiter is None:
            limiter = SlidingWindowRateLimiter(limit, window_seconds)
            _limiters[cache_key] = limiter
    return limiter


def check_rate_limit(name, key, limit, window_seconds):
    """Raise RateLimitExceeded if `key` is over the named limit."""
    if limit <= 0:
        return
    _get_limiter(name, limit, window_seconds).check(key)


def record_rate_limit(name, key, limit, window_seconds):
    """Record one hit; return the key's hit count in the window
    (0 when the bucket is disabled). Never raises."""
    if limit <= 0:
        return 0
    return _get_limiter(name, limit, window_seconds).record(key)


def clear_rate_limit(name, key, limit, window_seconds):
    """Forget one key's hits in the named bucket, if it exists."""
    if limit <= 0:
        return
    with _limiters_lock:
        limiter = _limiters.get((name, limit, window_seconds))
    if limiter is not None:
        limiter.clear(key)


def reset_rate_limits():
    """Forget all buckets. For tests."""
    with _limiters_lock:
        _limiters.clear()
