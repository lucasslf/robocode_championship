import pytest
from flask import Flask

from robot_service.api import auth as auth_api
from robot_service.infra import rate_limit as rate_limit_module
from robot_service.infra.db import db
from robot_service.infra.rate_limit import (
    MAX_KEYS,
    MAX_KEY_LENGTH,
    RateLimitExceeded,
    SlidingWindowRateLimiter,
)
from robot_service.service import auth as auth_service

SECRET = 'test-secret-key-at-least-32-characters-long'
ADMIN_PASSWORD = 'admin-password-123'


class TestSlidingWindowRateLimiter:

    def test_limit_and_window_expiry(self):
        now = [1000.0]
        limiter = SlidingWindowRateLimiter(
            2, 60, clock=lambda: now[0])
        limiter.check('a')
        limiter.check('a')
        with pytest.raises(RateLimitExceeded) as excinfo:
            limiter.check('a')
        assert 1 <= excinfo.value.retry_after_seconds <= 60
        limiter.check('b')  # other keys unaffected
        now[0] += 61
        limiter.check('a')  # window slid past the old hits

    def test_zero_limit_disables(self):
        limiter = SlidingWindowRateLimiter(0, 60)
        for _ in range(100):
            limiter.check('a')
        assert limiter.record('a') == 0

    def test_record_counts_and_clear_forgets(self):
        now = [1000.0]
        limiter = SlidingWindowRateLimiter(
            2, 60, clock=lambda: now[0])
        assert limiter.record('a') == 1
        assert limiter.record('a') == 2
        assert limiter.record('a') == 3  # past limit: counted, no raise
        assert limiter.record('b') == 1
        limiter.clear('a')
        assert limiter.record('a') == 1
        now[0] += 61
        assert limiter.record('a') == 1  # window slid

    def test_record_stored_hits_are_capped(self):
        # A distributed flood against one key must not grow the
        # deque without bound inside the window.
        limiter = SlidingWindowRateLimiter(2, 60)
        count = 0
        for _ in range(10_000):
            count = limiter.record('a')
        assert count == 2 + 64
        assert len(limiter._hits['a']) == 2 + 64

    def test_key_cardinality_is_capped_with_lru_eviction(self):
        # #146: fresh keys are unbounded inside a window unless the
        # limiter caps them; the least-recently-used key is evicted.
        limiter = SlidingWindowRateLimiter(10, 60, max_keys=2)
        limiter.check('a')
        limiter.check('b')
        limiter.check('a')  # a is now most-recently-used
        limiter.check('c')  # evicts b, not a
        assert set(limiter._hits) == {'a', 'c'}

    def test_rotating_key_flood_stays_bounded(self):
        limiter = SlidingWindowRateLimiter(100, 60)
        for i in range(MAX_KEYS * 2):
            limiter.check(f'key-{i}')
        assert len(limiter._hits) == MAX_KEYS

    def test_overlong_keys_are_hashed_to_bounded_size(self):
        # #146: one key must not carry an unbounded string into
        # limiter memory, but must still bucket consistently.
        limiter = SlidingWindowRateLimiter(1, 60)
        long_key = 'x' * 100_000
        limiter.check(long_key)
        assert all(len(key) <= MAX_KEY_LENGTH
                   for key in limiter._hits)
        with pytest.raises(RateLimitExceeded):
            limiter.check(long_key)  # same key, same bucket
        limiter.check(long_key + 'y')  # different key, own bucket


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    monkeypatch.setenv('ADMIN_USERNAME', 'admin')
    monkeypatch.setenv('ADMIN_PASSWORD', ADMIN_PASSWORD)
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = \
        'sqlite:///' + str(tmp_path / 'test.db')
    db.init_app(app)
    app.register_blueprint(auth_api.bp)
    with app.app_context():
        db.create_all()
        auth_service.seed_admin_from_env()
    return app.test_client()


def _login(client, username='admin', password=ADMIN_PASSWORD, **kwargs):
    return client.post(
        '/auth/login',
        json={'username': username, 'password': password}, **kwargs)


class TestAuthRateLimits:

    def test_login_rate_limited_per_ip_and_username(
            self, client, monkeypatch):
        monkeypatch.setenv('LOGIN_RATE_LIMIT_PER_MINUTE', '3')
        for _ in range(3):
            assert _login(client, password='wrong-password') \
                .status_code == 401
        resp = _login(client)
        assert resp.status_code == 429
        assert int(resp.headers['Retry-After']) >= 1
        # A different username from the same IP has its own bucket.
        assert _login(client, username='someone-else') \
            .status_code == 401

    def test_login_limit_zero_disables(self, client, monkeypatch):
        monkeypatch.setenv('LOGIN_RATE_LIMIT_PER_MINUTE', '0')
        for _ in range(25):
            assert _login(client).status_code == 200

    def test_register_rate_limited_per_ip(self, client, monkeypatch):
        monkeypatch.setenv('REGISTER_RATE_LIMIT_PER_HOUR', '2')
        for _ in range(2):
            resp = client.post('/auth/register', json={
                'username': 'player1',
                'password': 'player-password-123',
                'invite_code': 'inv_nope',
            })
            assert resp.status_code == 403
        resp = client.post('/auth/register', json={
            'username': 'player1',
            'password': 'player-password-123',
            'invite_code': 'inv_nope',
        })
        assert resp.status_code == 429
        assert int(resp.headers['Retry-After']) >= 1

    def test_api_key_rate_limited(self, client, monkeypatch):
        monkeypatch.setenv('API_KEY_RATE_LIMIT_PER_MINUTE', '2')
        token = _login(client).get_json()['token']
        created = client.post(
            '/auth/api-keys', json={'name': 'ci'},
            headers={'Authorization': 'Bearer ' + token})
        assert created.status_code == 201, created.data
        key = created.get_json()['api_key']
        for _ in range(2):
            resp = client.get('/auth/me', headers={'X-Api-Key': key})
            assert resp.status_code == 200
        resp = client.get('/auth/me', headers={'X-Api-Key': key})
        assert resp.status_code == 429
        assert int(resp.headers['Retry-After']) >= 1
        # JWT auth is not subject to the API-key quota.
        resp = client.get(
            '/auth/me', headers={'Authorization': 'Bearer ' + token})
        assert resp.status_code == 200

    def test_forwarded_for_only_trusted_when_enabled(
            self, client, monkeypatch):
        monkeypatch.setenv('LOGIN_RATE_LIMIT_PER_MINUTE', '1')
        assert _login(
            client, password='wrong-password',
            headers={'X-Forwarded-For': '203.0.113.1'}).status_code == 401
        # Untrusted: spoofing a new forwarded IP does not reset quota.
        assert _login(
            client, headers={'X-Forwarded-For': '203.0.113.2'}) \
            .status_code == 429
        monkeypatch.setenv('TRUST_PROXY_HEADERS', 'true')
        assert _login(
            client, headers={'X-Forwarded-For': '203.0.113.2'}) \
            .status_code == 200

    def test_forwarded_for_spoofed_prefix_ignored(
            self, client, monkeypatch):
        # #94: Caddy appends the real client as the last hop; a
        # spoofed prefix must not choose a fresh bucket.
        monkeypatch.setenv('TRUST_PROXY_HEADERS', 'true')
        monkeypatch.setenv('LOGIN_RATE_LIMIT_PER_MINUTE', '1')
        assert _login(
            client, password='wrong-password',
            headers={'X-Forwarded-For': '198.51.100.9, 203.0.113.7'},
        ).status_code == 401
        assert _login(
            client,
            headers={'X-Forwarded-For': '198.51.100.10, 203.0.113.7'},
        ).status_code == 429

    def test_login_account_bucket_counts_failures_only(
            self, client, monkeypatch):
        # GHSA-579m-cx82-74gj: the per-account bucket used to count
        # every attempt and reject before the password check, so
        # junk logins from many IPs locked the owner out. Now only
        # failures count, failed attempts past the limit get a
        # progressive 429, and the correct password always works.
        monkeypatch.setenv('TRUST_PROXY_HEADERS', 'true')
        monkeypatch.setenv('LOGIN_RATE_LIMIT_PER_MINUTE', '0')
        monkeypatch.setenv('LOGIN_IP_RATE_LIMIT_PER_MINUTE', '0')
        monkeypatch.setenv('LOGIN_ACCOUNT_RATE_LIMIT_PER_MINUTE', '2')
        statuses = [
            _login(client, password='wrong-password',
                   headers={'X-Forwarded-For': f'203.0.113.{i}'})
            for i in range(1, 6)
        ]
        assert [r.status_code for r in statuses] == \
            [401, 401, 429, 429, 429]
        # Progressive Retry-After on the failed attempts: 1, 2, 4.
        assert [int(r.headers['Retry-After']) for r in statuses[2:]] \
            == [1, 2, 4]
        # The owner, from their own address, is not locked out.
        assert _login(
            client, headers={'X-Forwarded-For': '198.51.100.1'},
        ).status_code == 200
        # Success cleared the bucket: a fresh failure is a plain 401.
        assert _login(
            client, password='wrong-password',
            headers={'X-Forwarded-For': '203.0.113.9'},
        ).status_code == 401

    def test_login_correct_passwords_never_count_toward_account(
            self, client, monkeypatch):
        monkeypatch.setenv('TRUST_PROXY_HEADERS', 'true')
        monkeypatch.setenv('LOGIN_RATE_LIMIT_PER_MINUTE', '0')
        monkeypatch.setenv('LOGIN_IP_RATE_LIMIT_PER_MINUTE', '0')
        monkeypatch.setenv('LOGIN_ACCOUNT_RATE_LIMIT_PER_MINUTE', '2')
        for i in range(1, 6):
            assert _login(
                client,
                headers={'X-Forwarded-For': f'203.0.113.{i}'},
            ).status_code == 200

    def test_login_long_username_flood_bounded_and_harmless(self, client):
        # #146: rotating ~100 KB usernames used to grow the limiter
        # dict by ~120 MB/minute. Malformed usernames now get a
        # generic 401 before any bucket is recorded, so memory stays
        # bounded and a normal login from the same IP still works.
        for i in range(20):
            resp = _login(
                client, username='x' * 100_000 + str(i),
                password='wrong-password')
            assert resp.status_code == 401
        for limiter in rate_limit_module._limiters.values():
            assert len(limiter._hits) <= MAX_KEYS
            assert all(len(key) <= MAX_KEY_LENGTH
                       for key in limiter._hits)
        assert _login(client).status_code == 200

    def test_login_malformed_usernames_rejected_before_buckets(
            self, client):
        for username in ('', 'ab', 'a' * 33, 'bad name!', 'user@host'):
            assert _login(
                client, username=username,
                password='wrong-password').status_code == 401
        assert _login(client).status_code == 200

    def test_login_ip_bucket_first_stops_username_key_growth(
            self, client, monkeypatch):
        # #146: with the IP bucket checked first, once it rejects a
        # spraying flood no longer inserts fresh username keys into
        # the per-account buckets.
        monkeypatch.setenv('LOGIN_IP_RATE_LIMIT_PER_MINUTE', '5')
        statuses = [
            _login(client, username=f'user{i:04d}',
                   password='wrong-password').status_code
            for i in range(30)
        ]
        assert statuses[:5] == [401] * 5
        assert statuses[5:] == [429] * 25
        for (name, _limit, _window), limiter in \
                rate_limit_module._limiters.items():
            if name in ('login', 'login-account'):
                assert len(limiter._hits) <= 5
