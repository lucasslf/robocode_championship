import pytest
from flask import Flask

from robot_service.api import auth as auth_api
from robot_service.infra.db import db
from robot_service.infra.rate_limit import (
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

    def test_login_account_bucket_across_ips(self, client, monkeypatch):
        monkeypatch.setenv('TRUST_PROXY_HEADERS', 'true')
        monkeypatch.setenv('LOGIN_RATE_LIMIT_PER_MINUTE', '0')
        monkeypatch.setenv('LOGIN_ACCOUNT_RATE_LIMIT_PER_MINUTE', '2')
        for ip in ('203.0.113.1', '203.0.113.2'):
            assert _login(
                client, password='wrong-password',
                headers={'X-Forwarded-For': ip}).status_code == 401
        assert _login(
            client, headers={'X-Forwarded-For': '203.0.113.3'},
        ).status_code == 429
