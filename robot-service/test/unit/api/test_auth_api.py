import pytest
from flask import Flask

from robot_service.api import admin as admin_api
from robot_service.api import auth as auth_api
from robot_service.api import robot as robot_api
from robot_service.auth_tokens import (
    derive_private_key, issue_token)
from robot_service.domain.account import ApiKey, InviteCode, User
from robot_service.infra.db import db
from robot_service.service import auth as auth_service

SECRET = 'test-secret-that-is-at-least-32-chars'
ADMIN_PASSWORD = 'admin-password-1'
PLAYER_PASSWORD = 'player-password-1'


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    monkeypatch.setenv('ADMIN_USERNAME', 'Admin')
    monkeypatch.setenv('ADMIN_PASSWORD', ADMIN_PASSWORD)
    # Default mode is invite-required regardless of the ambient env;
    # flag tests opt in with monkeypatch.setenv.
    monkeypatch.delenv('REGISTRATION_INVITE_REQUIRED', raising=False)
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = 'sqlite:///' + str(tmp_path / 'test.db')
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    db.init_app(app)
    app.register_blueprint(auth_api.bp)
    app.register_blueprint(admin_api.bp)
    app.register_blueprint(robot_api.bp)
    with app.app_context():
        db.create_all()
        auth_service.seed_admin_from_env()
    return app.test_client()


def _login(client, username, password):
    return client.post('/auth/login',
                       json={'username': username, 'password': password})


def _admin_token(client):
    resp = _login(client, 'admin', ADMIN_PASSWORD)
    assert resp.status_code == 200, resp.data
    return resp.get_json()['token']


def _invite_code(client):
    resp = client.post(
        '/auth/invites', json={},
        headers={'Authorization': 'Bearer ' + _admin_token(client)})
    assert resp.status_code == 201, resp.data
    return resp.get_json()['invite_code']


def _register_player(client, username='player1'):
    resp = client.post('/auth/register', json={
        'username': username,
        'password': PLAYER_PASSWORD,
        'invite_code': _invite_code(client),
    })
    assert resp.status_code == 201, resp.data
    return resp.get_json()


class TestSeedAdmin:

    def test_admin_seeded_from_env_and_can_login(self, client):
        resp = _login(client, 'ADMIN', ADMIN_PASSWORD)  # case-insensitive
        assert resp.status_code == 200
        assert resp.get_json()['user']['role'] == 'admin'
        assert resp.get_json()['user']['username'] == 'admin'

    def test_seed_is_idempotent(self, client):
        with client.application.app_context():
            auth_service.seed_admin_from_env()
            users = db.session.execute(db.select(User)).scalars().all()
        assert len(users) == 1


class TestRegistration:

    def test_register_with_invite(self, client):
        body = _register_player(client)
        assert body['user']['username'] == 'player1'
        assert body['user']['role'] == 'player'
        resp = client.get(
            '/auth/me',
            headers={'Authorization': 'Bearer ' + body['token']})
        assert resp.status_code == 200
        assert resp.get_json()['auth_method'] == 'jwt'

    def test_register_without_invite_rejected(self, client):
        resp = client.post('/auth/register', json={
            'username': 'player1', 'password': PLAYER_PASSWORD})
        assert resp.status_code == 403

    def test_register_with_bad_invite_rejected(self, client):
        resp = client.post('/auth/register', json={
            'username': 'player1',
            'password': PLAYER_PASSWORD,
            'invite_code': 'inv_nope',
        })
        assert resp.status_code == 403

    def test_invite_is_single_use(self, client):
        code = _invite_code(client)
        first = client.post('/auth/register', json={
            'username': 'player1',
            'password': PLAYER_PASSWORD,
            'invite_code': code,
        })
        assert first.status_code == 201
        second = client.post('/auth/register', json={
            'username': 'player2',
            'password': PLAYER_PASSWORD,
            'invite_code': code,
        })
        assert second.status_code == 403

    def test_duplicate_username_conflicts(self, client):
        _register_player(client)
        resp = client.post('/auth/register', json={
            'username': 'Player1',
            'password': PLAYER_PASSWORD,
            'invite_code': _invite_code(client),
        })
        assert resp.status_code == 409

    def test_weak_password_and_bad_username_rejected(self, client):
        resp = client.post('/auth/register', json={
            'username': 'player1',
            'password': 'short',
            'invite_code': _invite_code(client),
        })
        assert resp.status_code == 400
        resp = client.post('/auth/register', json={
            'username': 'no spaces!',
            'password': PLAYER_PASSWORD,
            'invite_code': _invite_code(client),
        })
        assert resp.status_code == 400

    def test_password_and_invite_stored_hashed(self, client):
        code = _invite_code(client)
        client.post('/auth/register', json={
            'username': 'player1',
            'password': PLAYER_PASSWORD,
            'invite_code': code,
        })
        with client.application.app_context():
            user = auth_service.get_user_by_username('player1')
            invite = db.session.execute(
                db.select(InviteCode)).scalars().first()
        assert PLAYER_PASSWORD not in user.password_hash
        assert invite.code_hash != code
        assert code not in invite.code_hash


class TestRegistrationInviteFlag:
    """REGISTRATION_INVITE_REQUIRED: invite-only while testing
    (default true), open registration at public launch (false)."""

    def test_config_defaults_to_invite_required(self, client):
        resp = client.get('/auth/registration-config')
        assert resp.status_code == 200
        assert resp.get_json() == {
            'invite_required': True, 'github_oauth_enabled': False}

    def test_explicit_true_keeps_invite_gate(self, client, monkeypatch):
        monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'true')
        assert client.get(
            '/auth/registration-config').get_json() == {
                'invite_required': True,
                'github_oauth_enabled': False}
        resp = client.post('/auth/register', json={
            'username': 'player1', 'password': PLAYER_PASSWORD})
        assert resp.status_code == 403

    def test_invalid_value_fails_closed(self, client, monkeypatch):
        monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'maybe')
        assert client.get(
            '/auth/registration-config').get_json() == {
                'invite_required': True,
                'github_oauth_enabled': False}
        resp = client.post('/auth/register', json={
            'username': 'player1', 'password': PLAYER_PASSWORD})
        assert resp.status_code == 403

    def test_open_registration_without_invite(self, client, monkeypatch):
        monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
        assert client.get(
            '/auth/registration-config').get_json() == {
                'invite_required': False,
                'github_oauth_enabled': False}
        resp = client.post('/auth/register', json={
            'username': 'player1', 'password': PLAYER_PASSWORD})
        assert resp.status_code == 201, resp.data
        body = resp.get_json()
        assert body['user']['username'] == 'player1'
        assert body['user']['role'] == 'player'
        resp = client.get(
            '/auth/me',
            headers={'Authorization': 'Bearer ' + body['token']})
        assert resp.status_code == 200
        assert _login(client, 'player1', PLAYER_PASSWORD).status_code == 200

    def test_open_registration_ignores_and_preserves_invite(
            self, client, monkeypatch):
        code = _invite_code(client)
        monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
        # A bogus code does not block open registration...
        resp = client.post('/auth/register', json={
            'username': 'player1', 'password': PLAYER_PASSWORD,
            'invite_code': 'inv_nope'})
        assert resp.status_code == 201, resp.data
        # ...and a real code supplied while open is not consumed, so
        # it still works if the gate is turned back on.
        resp = client.post('/auth/register', json={
            'username': 'player2', 'password': PLAYER_PASSWORD,
            'invite_code': code})
        assert resp.status_code == 201, resp.data
        monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'true')
        resp = client.post('/auth/register', json={
            'username': 'player3', 'password': PLAYER_PASSWORD,
            'invite_code': code})
        assert resp.status_code == 201, resp.data

    def test_open_registration_still_validates(self, client, monkeypatch):
        monkeypatch.setenv('REGISTRATION_INVITE_REQUIRED', 'false')
        resp = client.post('/auth/register', json={
            'username': 'player1', 'password': 'short'})
        assert resp.status_code == 400
        resp = client.post('/auth/register', json={
            'username': 'player1', 'password': PLAYER_PASSWORD})
        assert resp.status_code == 201
        resp = client.post('/auth/register', json={
            'username': 'Player1', 'password': PLAYER_PASSWORD})
        assert resp.status_code == 409


class TestLoginAndTokens:

    def test_login_wrong_password_and_unknown_user(self, client):
        _register_player(client)
        assert _login(client, 'player1', 'wrong-password').status_code == 401
        assert _login(client, 'nobody', PLAYER_PASSWORD).status_code == 401

    def test_me_requires_auth(self, client):
        assert client.get('/auth/me').status_code == 401
        resp = client.get(
            '/auth/me', headers={'Authorization': 'Bearer garbage'})
        assert resp.status_code == 401

    def test_tampered_and_expired_tokens_rejected(self, client):
        body = _register_player(client)
        tampered = body['token'][:-2] + 'xx'
        resp = client.get(
            '/auth/me', headers={'Authorization': 'Bearer ' + tampered})
        assert resp.status_code == 401
        expired = issue_token(
            {'sub': body['user']['id']}, derive_private_key(SECRET), ttl_seconds=-10)
        resp = client.get(
            '/auth/me', headers={'Authorization': 'Bearer ' + expired})
        assert resp.status_code == 401

    def test_player_cannot_create_invites(self, client):
        body = _register_player(client)
        resp = client.post(
            '/auth/invites', json={},
            headers={'Authorization': 'Bearer ' + body['token']})
        assert resp.status_code == 403


class TestApiKeys:

    def _create_key(self, client, token, name='ci'):
        resp = client.post(
            '/auth/api-keys', json={'name': name},
            headers={'Authorization': 'Bearer ' + token})
        assert resp.status_code == 201, resp.data
        return resp.get_json()

    def test_key_lifecycle(self, client):
        body = _register_player(client)
        created = self._create_key(client, body['token'])
        plaintext = created['api_key']
        assert plaintext.startswith('rck_')

        resp = client.get('/auth/me', headers={'X-Api-Key': plaintext})
        assert resp.status_code == 200
        assert resp.get_json()['auth_method'] == 'api_key'
        assert resp.get_json()['user']['username'] == 'player1'

        resp = client.get(
            '/auth/api-keys',
            headers={'Authorization': 'Bearer ' + body['token']})
        listed = resp.get_json()['api_keys']
        assert len(listed) == 1
        assert plaintext not in str(listed)
        assert 'key_hash' not in listed[0]

        with client.application.app_context():
            stored = db.session.execute(db.select(ApiKey)).scalars().first()
            assert stored.key_hash != plaintext
            assert stored.last_used_at is not None

        resp = client.delete(
            '/auth/api-keys/' + created['id'],
            headers={'Authorization': 'Bearer ' + body['token']})
        assert resp.status_code == 204
        resp = client.get('/auth/me', headers={'X-Api-Key': plaintext})
        assert resp.status_code == 401

    def test_api_key_cannot_manage_credentials(self, client):
        body = _register_player(client)
        plaintext = self._create_key(client, body['token'])['api_key']
        resp = client.post(
            '/auth/api-keys', json={'name': 'second'},
            headers={'X-Api-Key': plaintext})
        assert resp.status_code == 401
        resp = client.post(
            '/auth/invites', json={}, headers={'X-Api-Key': plaintext})
        assert resp.status_code == 401

    def test_cannot_revoke_another_users_key(self, client):
        owner = _register_player(client, 'owner1')
        other = _register_player(client, 'other1')
        created = self._create_key(client, owner['token'])
        resp = client.delete(
            '/auth/api-keys/' + created['id'],
            headers={'Authorization': 'Bearer ' + other['token']})
        assert resp.status_code == 404


class TestExistingEndpointsUntouched:

    def test_robot_list_still_open_until_slice_2(self, client):
        resp = client.get('/robots/')
        assert resp.status_code == 200
        assert resp.get_json() == []


class TestCredentialLifecycle:
    """Issue #94: password change/reset, scoped+expirable keys,
    invite default expiry."""

    def test_password_change_revokes_existing_tokens(self, client):
        body = _register_player(client)
        old_token = body['token']
        resp = client.post(
            '/auth/password',
            json={'current_password': PLAYER_PASSWORD,
                  'new_password': 'new-player-password-1'},
            headers={'Authorization': 'Bearer ' + old_token})
        assert resp.status_code == 200, resp.data
        new_token = resp.get_json()['token']
        assert client.get(
            '/auth/me',
            headers={'Authorization': 'Bearer ' + old_token},
        ).status_code == 401
        assert client.get(
            '/auth/me',
            headers={'Authorization': 'Bearer ' + new_token},
        ).status_code == 200
        assert _login(client, 'player1', PLAYER_PASSWORD) \
            .status_code == 401
        assert _login(client, 'player1', 'new-player-password-1') \
            .status_code == 200

    def test_password_change_wrong_current_rejected(self, client):
        body = _register_player(client)
        resp = client.post(
            '/auth/password',
            json={'current_password': 'wrong-password-1',
                  'new_password': 'new-player-password-1'},
            headers={'Authorization': 'Bearer ' + body['token']})
        assert resp.status_code == 401

    def test_admin_issued_password_reset_single_use(self, client):
        body = _register_player(client)
        # Player cannot mint a reset token for themselves.
        resp = client.post(
            '/admin/users/%s/password-reset' % body['user']['id'],
            headers={'Authorization': 'Bearer ' + body['token']})
        assert resp.status_code == 403
        resp = client.post(
            '/admin/users/%s/password-reset' % body['user']['id'],
            headers={'Authorization': 'Bearer ' + _admin_token(client)})
        assert resp.status_code == 201, resp.data
        reset_token = resp.get_json()['reset_token']
        assert resp.get_json()['expires_at'] is not None
        resp = client.post('/auth/password-reset', json={
            'token': reset_token,
            'new_password': 'reset-player-password-1'})
        assert resp.status_code == 200, resp.data
        # Old JWT revoked, old password dead, token single-use.
        assert client.get(
            '/auth/me',
            headers={'Authorization': 'Bearer ' + body['token']},
        ).status_code == 401
        assert _login(client, 'player1', PLAYER_PASSWORD) \
            .status_code == 401
        assert _login(client, 'player1', 'reset-player-password-1') \
            .status_code == 200
        resp = client.post('/auth/password-reset', json={
            'token': reset_token,
            'new_password': 'another-password-123'})
        assert resp.status_code == 403

    def test_password_change_revokes_api_keys(self, client):
        # #162: credential rotation kills a stolen key too.
        body = _register_player(client)
        headers = {'Authorization': 'Bearer ' + body['token']}
        created = client.post(
            '/auth/api-keys', json={'name': 'ci'}, headers=headers)
        assert created.status_code == 201
        key = created.get_json()['api_key']
        assert client.get(
            '/auth/me', headers={'X-Api-Key': key}).status_code == 200
        resp = client.post(
            '/auth/password',
            json={'current_password': PLAYER_PASSWORD,
                  'new_password': 'new-player-password-1'},
            headers=headers)
        assert resp.status_code == 200, resp.data
        assert client.get(
            '/auth/me', headers={'X-Api-Key': key}).status_code == 401

    def test_change_password_rate_limited(self, client, monkeypatch):
        monkeypatch.setenv('CHANGE_PASSWORD_RATE_LIMIT_PER_HOUR', '2')
        body = _register_player(client)
        headers = {'Authorization': 'Bearer ' + body['token']}
        for _ in range(2):
            resp = client.post(
                '/auth/password',
                json={'current_password': 'wrong-password-1',
                      'new_password': 'new-player-password-1'},
                headers=headers)
            assert resp.status_code == 401
        resp = client.post(
            '/auth/password',
            json={'current_password': PLAYER_PASSWORD,
                  'new_password': 'new-player-password-1'},
            headers=headers)
        assert resp.status_code == 429

    def test_invite_expiry_bounded(self, client):
        headers = {'Authorization': 'Bearer ' + _admin_token(client)}
        for bad in (0, -1, 366, 10 ** 9, '7'):
            resp = client.post(
                '/auth/invites', json={'expires_in_days': bad},
                headers=headers)
            assert resp.status_code == 400, (bad, resp.data)

    def test_invalid_api_key_does_not_mask_jwt(self, client):
        body = _register_player(client)
        resp = client.get('/auth/me', headers={
            'X-Api-Key': 'rck_stale',
            'Authorization': 'Bearer ' + body['token']})
        assert resp.status_code == 200
        assert resp.get_json()['auth_method'] == 'jwt'

    def test_invite_expires_by_default(self, client):
        resp = client.post(
            '/auth/invites', json={},
            headers={'Authorization': 'Bearer ' + _admin_token(client)})
        assert resp.status_code == 201
        assert resp.get_json()['expires_at'] is not None

    def test_api_key_scopes_and_expiry(self, client):
        body = _register_player(client)
        headers = {'Authorization': 'Bearer ' + body['token']}
        created = client.post(
            '/auth/api-keys',
            json={'name': 'readonly', 'scopes': ['robots:read'],
                  'expires_in_days': 30},
            headers=headers)
        assert created.status_code == 201, created.data
        key = created.get_json()
        assert key['scopes'] == ['robots:read']
        assert key['expires_at'] is not None
        # Read-scope key cannot write robots.
        resp = client.post(
            '/robots/', data={},
            headers={'X-Api-Key': key['api_key']},
            content_type='multipart/form-data')
        assert resp.status_code == 403
        # Invalid scope / permanent key rejected.
        assert client.post(
            '/auth/api-keys',
            json={'name': 'bad', 'scopes': ['admin']},
            headers=headers).status_code == 400
        assert client.post(
            '/auth/api-keys',
            json={'name': 'bad', 'expires_in_days': 0},
            headers=headers).status_code == 400
        # Expired key stops authenticating.
        with client.application.app_context():
            from datetime import datetime, timedelta, timezone
            stored = db.session.execute(db.select(ApiKey)).scalars().one()
            stored.expires_at = datetime.now(timezone.utc).replace(tzinfo=None) - timedelta(days=1)
            db.session.commit()
        assert client.get(
            '/auth/me', headers={'X-Api-Key': key['api_key']},
        ).status_code == 401

    def test_battles_scopes_opt_in_and_reported_on_me(self, client):
        # Agentic CLI: battles:* scopes exist but are never default;
        # /auth/me reports scopes so championship-service can
        # enforce them when validating a forwarded key.
        body = _register_player(client)
        headers = {'Authorization': 'Bearer ' + body['token']}
        created = client.post(
            '/auth/api-keys',
            json={'name': 'agent',
                  'scopes': ['robots:read', 'robots:write',
                             'battles:read', 'battles:write']},
            headers=headers)
        assert created.status_code == 201, created.data
        assert created.get_json()['scopes'] == [
            'battles:read', 'battles:write',
            'robots:read', 'robots:write']
        resp = client.get(
            '/auth/me',
            headers={'X-Api-Key': created.get_json()['api_key']})
        assert resp.status_code == 200
        assert resp.get_json()['scopes'] == [
            'battles:read', 'battles:write',
            'robots:read', 'robots:write']
        # JWT /auth/me carries no api-key scopes.
        resp = client.get('/auth/me', headers=headers)
        assert 'scopes' not in resp.get_json()

    def test_api_key_defaults_scoped_and_expiring(self, client):
        body = _register_player(client)
        created = client.post(
            '/auth/api-keys', json={'name': 'ci'},
            headers={'Authorization': 'Bearer ' + body['token']})
        assert created.status_code == 201
        assert created.get_json()['scopes'] == [
            'robots:read', 'robots:write']
        assert created.get_json()['expires_at'] is not None


class TestReservedUsernames:

    def test_reserved_and_legacy_test_names_rejected(self, client):
        invite = _invite_code(client)
        for username in ('support', 'Legacy-Test-Foo'):
            resp = client.post('/auth/register', json={
                'username': username,
                'password': PLAYER_PASSWORD,
                'invite_code': invite,
            })
            assert resp.status_code == 409, resp.data
            assert b'reserved' in resp.data
        # The invite was not consumed by the rejected attempts.
        resp = client.post('/auth/register', json={
            'username': 'player1',
            'password': PLAYER_PASSWORD,
            'invite_code': invite,
        })
        assert resp.status_code == 201, resp.data
