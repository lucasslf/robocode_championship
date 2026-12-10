"""GitHub OAuth (#270): config-gated, invite gate preserved."""
import pytest
from flask import Flask

from robot_service.api import auth as auth_api
from robot_service.domain.account import User
from robot_service.infra.db import db
from robot_service.service import auth as auth_service

SECRET = 'test-secret-key-at-least-32-characters-long'
CALLBACK = 'https://example.test/login/github/callback'


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    monkeypatch.setenv('ADMIN_USERNAME', 'Admin')
    monkeypatch.setenv('ADMIN_PASSWORD', 'admin-password-123')
    monkeypatch.delenv('REGISTRATION_INVITE_REQUIRED', raising=False)
    for name in ('GITHUB_OAUTH_CLIENT_ID',
                 'GITHUB_OAUTH_CLIENT_SECRET',
                 'GITHUB_OAUTH_CALLBACK_URL'):
        monkeypatch.delenv(name, raising=False)
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = \
        'sqlite:///' + str(tmp_path / 'test.db')
    db.init_app(app)
    app.register_blueprint(auth_api.bp)
    with app.app_context():
        db.create_all()
        auth_service.seed_admin_from_env()
    return app.test_client()


def _enable(monkeypatch, profile):
    monkeypatch.setenv('GITHUB_OAUTH_CLIENT_ID', 'cid')
    monkeypatch.setenv('GITHUB_OAUTH_CLIENT_SECRET', 'csecret')
    monkeypatch.setenv('GITHUB_OAUTH_CALLBACK_URL', CALLBACK)
    calls = []

    def fake_http(url, form=None, access_token=None):
        calls.append((url, form, access_token))
        if form is not None:
            assert form['client_secret'] == 'csecret'
            assert form['redirect_uri'] == CALLBACK
            return {'access_token': 'gho_test'}
        assert access_token == 'gho_test'
        return profile

    monkeypatch.setattr(auth_service, '_github_http_json', fake_http)
    return calls


def _exchange(client, **extra):
    body = {'code': 'code-1', 'redirect_uri': CALLBACK}
    body.update(extra.pop('body', {}))
    return client.post('/auth/github/exchange', json=body, **extra)


def _invite(client):
    token = client.post('/auth/login', json={
        'username': 'admin',
        'password': 'admin-password-123'}).get_json()['token']
    return client.post(
        '/auth/invites', json={},
        headers={'Authorization': 'Bearer ' + token},
    ).get_json()['invite_code']


def test_disabled_by_default(client):
    assert client.get('/auth/registration-config').get_json() == {
        'invite_required': True, 'github_oauth_enabled': False}
    resp = _exchange(client)
    assert resp.status_code == 503
    assert resp.get_json()['code'] == 'github_oauth_unavailable'


def test_new_account_still_invite_gated(client, monkeypatch):
    _enable(monkeypatch, {'id': 42, 'login': 'OctoCat'})
    assert client.get('/auth/registration-config').get_json()[
        'github_oauth_enabled'] is True
    resp = _exchange(client)
    assert resp.status_code == 403
    assert resp.get_json()['code'] == 'invite_required'
    with client.application.app_context():
        assert db.session.execute(
            db.select(User).where(User.github_id == 42)
        ).scalar_one_or_none() is None
    resp = _exchange(client, body={'invite_code': _invite(client)})
    assert resp.status_code == 201, resp.data
    body = resp.get_json()
    assert body['created'] is True
    assert body['user']['username'] == 'octocat'
    assert body['user']['github_login'] == 'OctoCat'
    # Returning login needs no invite and reuses the account.
    resp = _exchange(client)
    assert resp.status_code == 200
    assert resp.get_json()['user']['id'] == body['user']['id']
    # OAuth-only account has no password login.
    resp = client.post('/auth/login', json={
        'username': 'octocat', 'password': 'not-a-real-password'})
    assert resp.status_code == 401


def test_open_registration_creates_without_invite(client, monkeypatch):
    monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
    _enable(monkeypatch, {'id': 7, 'login': 'new-dev'})
    resp = _exchange(client)
    assert resp.status_code == 201, resp.data
    assert resp.get_json()['user']['username'] == 'new-dev'


def test_username_collision_never_auto_links(client, monkeypatch):
    monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
    client.post('/auth/register', json={
        'username': 'octocat', 'password': 'player-password-1'})
    _enable(monkeypatch, {'id': 42, 'login': 'OctoCat'})
    resp = _exchange(client)
    assert resp.status_code == 201, resp.data
    assert resp.get_json()['user']['username'] == 'octocat-2'
    with client.application.app_context():
        original = auth_service.get_user_by_username('octocat')
        assert original.github_id is None


def test_link_existing_account(client, monkeypatch):
    monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
    token = client.post('/auth/register', json={
        'username': 'player1',
        'password': 'player-password-1'}).get_json()['token']
    _enable(monkeypatch, {'id': 42, 'login': 'OctoCat'})
    resp = _exchange(
        client, headers={'Authorization': 'Bearer ' + token})
    assert resp.status_code == 200, resp.data
    assert resp.get_json()['linked'] is True
    assert resp.get_json()['user']['username'] == 'player1'
    # Same GitHub id now logs into player1 without a session.
    resp = _exchange(client)
    assert resp.get_json()['user']['username'] == 'player1'
    # Another account cannot steal the link.
    other = client.post('/auth/register', json={
        'username': 'player2',
        'password': 'player-password-1'}).get_json()['token']
    resp = _exchange(
        client, headers={'Authorization': 'Bearer ' + other})
    assert resp.status_code == 409


def test_redirect_uri_must_match_config(client, monkeypatch):
    _enable(monkeypatch, {'id': 42, 'login': 'OctoCat'})
    resp = client.post('/auth/github/exchange', json={
        'code': 'x', 'redirect_uri': 'https://evil.test/cb'})
    assert resp.status_code == 400


def test_deactivated_github_account_denied(client, monkeypatch):
    monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
    _enable(monkeypatch, {'id': 42, 'login': 'OctoCat'})
    assert _exchange(client).status_code == 201
    with client.application.app_context():
        user = auth_service.get_user_by_username('octocat')
        user.is_active = False
        db.session.commit()
    assert _exchange(client).status_code == 403


def test_partial_or_insecure_config_disables(client, monkeypatch):
    monkeypatch.setenv('GITHUB_OAUTH_CLIENT_ID', 'cid')
    assert auth_service.github_oauth_enabled() is False
    monkeypatch.setenv('GITHUB_OAUTH_CLIENT_SECRET', 's')
    monkeypatch.setenv(
        'GITHUB_OAUTH_CALLBACK_URL', 'http://example.test/cb')
    assert auth_service.github_oauth_enabled() is False
    monkeypatch.setenv(
        'GITHUB_OAUTH_CALLBACK_URL', 'http://localhost:3000/cb')
    assert auth_service.github_oauth_enabled() is True


def test_github_http_json_round_trip_and_failure(monkeypatch):
    import io
    import json as json_module
    import urllib.error

    class Response(io.BytesIO):
        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    seen = {}

    def fake_urlopen(request, timeout):
        seen['auth'] = request.headers.get('Authorization')
        seen['data'] = request.data
        return Response(json_module.dumps({'ok': True}).encode())

    monkeypatch.setattr(
        auth_service.urllib.request, 'urlopen', fake_urlopen)
    assert auth_service._github_http_json(
        'https://api.github.com/user', access_token='tok') == {'ok': True}
    assert seen['auth'] == 'Bearer tok'
    assert auth_service._github_http_json(
        'https://github.com/login/oauth/access_token',
        form={'code': 'x'}) == {'ok': True}
    assert b'code=x' in seen['data']

    def broken(request, timeout):
        raise urllib.error.URLError('down')

    monkeypatch.setattr(
        auth_service.urllib.request, 'urlopen', broken)
    with pytest.raises(auth_service.AuthError):
        auth_service._github_http_json('https://api.github.com/user')


def test_bad_token_and_profile_rejected(client, monkeypatch):
    monkeypatch.setenv('GITHUB_OAUTH_CLIENT_ID', 'cid')
    monkeypatch.setenv('GITHUB_OAUTH_CLIENT_SECRET', 's')
    monkeypatch.setenv('GITHUB_OAUTH_CALLBACK_URL', CALLBACK)
    monkeypatch.setattr(
        auth_service, '_github_http_json',
        lambda url, form=None, access_token=None: {'error': 'bad'})
    assert _exchange(client).status_code == 401
    monkeypatch.setattr(
        auth_service, '_github_http_json',
        lambda url, form=None, access_token=None:
            {'access_token': 't'} if form else {'id': 'x'})
    assert _exchange(client).status_code == 502
    assert _exchange(client, body={'code': ''}).status_code == 400


def test_reserved_and_short_github_logins_suffixed(client, monkeypatch):
    monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
    _enable(monkeypatch, {'id': 9, 'login': 'admin'})
    resp = _exchange(client)
    assert resp.status_code == 201, resp.data
    assert resp.get_json()['user']['username'] == 'admin-2'
    _enable(monkeypatch, {'id': 10, 'login': 'ab'})
    resp = _exchange(client)
    assert resp.get_json()['user']['username'] == 'ab-gh'


def test_login_refreshes_github_login(client, monkeypatch):
    monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
    _enable(monkeypatch, {'id': 42, 'login': 'OctoCat'})
    assert _exchange(client).status_code == 201
    _enable(monkeypatch, {'id': 42, 'login': 'OctoCatRenamed'})
    resp = _exchange(client)
    assert resp.get_json()['user']['github_login'] == 'OctoCatRenamed'
    assert resp.get_json()['user']['username'] == 'octocat'


def test_api_key_cannot_link(client, monkeypatch):
    monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
    token = client.post('/auth/register', json={
        'username': 'player1',
        'password': 'player-password-1'}).get_json()['token']
    key = client.post(
        '/auth/api-keys', json={'name': 'k'},
        headers={'Authorization': 'Bearer ' + token},
    ).get_json()['api_key']
    _enable(monkeypatch, {'id': 42, 'login': 'OctoCat'})
    resp = client.post(
        '/auth/github/exchange',
        json={'code': 'c', 'redirect_uri': CALLBACK},
        headers={'Authorization': 'Bearer ' + key})
    assert resp.status_code == 401
