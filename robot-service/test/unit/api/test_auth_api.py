import pytest
from flask import Flask

from robot_service.api import auth as auth_api
from robot_service.api import robot as robot_api
from robot_service.auth_tokens import issue_token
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
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = 'sqlite:///' + str(tmp_path / 'test.db')
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    db.init_app(app)
    app.register_blueprint(auth_api.bp)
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
            {'sub': body['user']['id']}, SECRET, ttl_seconds=-10)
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
