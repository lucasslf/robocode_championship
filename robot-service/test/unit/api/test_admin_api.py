import pytest
from flask import Flask

from robot_service.api import admin as admin_api
from robot_service.api import auth as auth_api
from robot_service.api import robot as robot_api
from robot_service.domain.account import ApiKey, User
from robot_service.domain.robot import Robot
from robot_service.infra.db import db
from robot_service.service import auth as auth_service

SECRET = 'test-secret-that-is-at-least-32-chars'
ADMIN_PASSWORD = 'admin-password-1'
PLAYER_PASSWORD = 'player-password-1'


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    monkeypatch.setenv('ADMIN_USERNAME', 'admin')
    monkeypatch.setenv('ADMIN_PASSWORD', ADMIN_PASSWORD)
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = 'sqlite:///' + str(tmp_path / 'test.db')
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    db.init_app(app)
    app.register_blueprint(auth_api.bp)
    app.register_blueprint(robot_api.bp)
    app.register_blueprint(admin_api.bp)
    with app.app_context():
        db.create_all()
        auth_service.seed_admin_from_env()
    return app.test_client()


def _login(client, username, password):
    return client.post('/auth/login',
                       json={'username': username, 'password': password})


def _admin_headers(client):
    token = _login(client, 'admin', ADMIN_PASSWORD).get_json()['token']
    return {'Authorization': 'Bearer ' + token}


def _invite_code(client):
    resp = client.post('/auth/invites', json={},
                       headers=_admin_headers(client))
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


def _add_robot(client, owner_id, name='Bot'):
    with client.application.app_context():
        robot = Robot(name=name, file_name=f'{name}.jar', owner_id=owner_id)
        db.session.add(robot)
        db.session.commit()
        return str(robot.id)


class TestAdminAuthorization:

    def test_admin_endpoints_require_admin(self, client):
        player = _register_player(client)
        player_headers = {'Authorization': 'Bearer ' + player['token']}
        for method, path in [
            ('get', '/admin/users'),
            ('get', '/admin/robots'),
            ('get', '/admin/invites'),
            ('delete', f"/admin/users/{player['user']['id']}"),
            ('delete', '/admin/robots/00000000-0000-0000-0000-000000000000'),
        ]:
            assert getattr(client, method)(path).status_code == 401
            assert getattr(client, method)(
                path, headers=player_headers).status_code == 403

    def test_admin_api_key_cannot_use_admin_endpoints(self, client):
        headers = _admin_headers(client)
        created = client.post('/auth/api-keys', json={'name': 'ci'},
                              headers=headers)
        assert created.status_code == 201
        resp = client.get(
            '/admin/users',
            headers={'X-Api-Key': created.get_json()['api_key']})
        assert resp.status_code == 401


class TestUserJanitor:

    def test_list_users(self, client):
        player = _register_player(client)
        _add_robot(client, player['user']['id'])
        resp = client.get('/admin/users', headers=_admin_headers(client))
        assert resp.status_code == 200
        users = {u['username']: u for u in resp.get_json()['users']}
        assert users['admin']['role'] == 'admin'
        assert users['admin']['is_active'] is True
        assert users['player1']['robot_count'] == 1
        assert 'password_hash' not in users['player1']

    def test_deactivate_revokes_keys_and_soft_deletes_robots(self, client):
        player = _register_player(client)
        player_headers = {'Authorization': 'Bearer ' + player['token']}
        key = client.post('/auth/api-keys', json={'name': 'ci'},
                          headers=player_headers).get_json()
        robot_id = _add_robot(client, player['user']['id'])

        resp = client.delete(f"/admin/users/{player['user']['id']}",
                             headers=_admin_headers(client))
        assert resp.status_code == 200, resp.data
        body = resp.get_json()['user']
        assert body['is_active'] is False
        assert body['revoked_api_keys'] == 1
        assert body['deleted_robots'] == 1

        # Login, existing JWT, and API key all stop working.
        assert _login(client, 'player1', PLAYER_PASSWORD).status_code == 401
        assert client.get('/auth/me',
                          headers=player_headers).status_code == 401
        assert client.get(
            '/auth/me',
            headers={'X-Api-Key': key['api_key']}).status_code == 401

        # Robot hidden from public reads, visible to admin as deleted.
        assert client.get(f'/robots/{robot_id}').status_code == 404
        robots = client.get(
            '/admin/robots?include_deleted=true',
            headers=_admin_headers(client)).get_json()['robots']
        assert robots[0]['deleted_at'] is not None
        assert robots[0]['ladder_participation'] is False
        assert client.get('/admin/robots',
                          headers=_admin_headers(client)
                          ).get_json()['robots'] == []

        # Account row/history retained.
        with client.application.app_context():
            stored = db.session.get(User, player['user']['id'])
            assert stored is not None and stored.is_active is False
            assert db.session.execute(
                db.select(ApiKey)).scalar_one().revoked_at is not None

    def test_reactivate_restores_login_only(self, client):
        player = _register_player(client)
        robot_id = _add_robot(client, player['user']['id'])
        headers = _admin_headers(client)
        client.delete(f"/admin/users/{player['user']['id']}",
                      headers=headers)
        resp = client.post(
            f"/admin/users/{player['user']['id']}/reactivate",
            headers=headers)
        assert resp.status_code == 200
        assert resp.get_json()['user']['is_active'] is True
        assert _login(client, 'player1', PLAYER_PASSWORD).status_code == 200
        # Deleted robot is not resurrected.
        assert client.get(f'/robots/{robot_id}').status_code == 404

    def test_cannot_deactivate_self_or_unknown_user(self, client):
        headers = _admin_headers(client)
        users = client.get('/admin/users', headers=headers).get_json()['users']
        admin_id = next(u['id'] for u in users if u['role'] == 'admin')
        assert client.delete(f'/admin/users/{admin_id}',
                             headers=headers).status_code == 400
        assert client.delete(
            '/admin/users/00000000-0000-0000-0000-000000000000',
            headers=headers).status_code == 404


class TestRobotAndInviteJanitor:

    def test_admin_deletes_other_users_robot(self, client):
        player = _register_player(client)
        robot_id = _add_robot(client, player['user']['id'])
        resp = client.delete(f'/admin/robots/{robot_id}',
                             headers=_admin_headers(client))
        assert resp.status_code == 200
        assert resp.get_json()['robot']['deleted_at'] is not None
        # Idempotent.
        assert client.delete(f'/admin/robots/{robot_id}',
                             headers=_admin_headers(client)
                             ).status_code == 200
        assert client.delete(
            '/admin/robots/00000000-0000-0000-0000-000000000000',
            headers=_admin_headers(client)).status_code == 404

    def test_invite_list_and_revoke_unused_only(self, client):
        used_code = _invite_code(client)
        client.post('/auth/register', json={
            'username': 'player1', 'password': PLAYER_PASSWORD,
            'invite_code': used_code,
        })
        _invite_code(client)  # pending
        headers = _admin_headers(client)
        invites = client.get('/admin/invites',
                             headers=headers).get_json()['invites']
        by_status = {invite['status']: invite for invite in invites}
        assert by_status['used']['used_by'] == 'player1'
        assert by_status['pending']['created_by'] == 'admin'
        assert used_code not in str(invites)

        pending_id = by_status['pending']['id']
        assert client.delete(f'/admin/invites/{pending_id}',
                             headers=headers).status_code == 204
        assert client.delete(f"/admin/invites/{by_status['used']['id']}",
                             headers=headers).status_code == 409
        remaining = client.get('/admin/invites',
                               headers=headers).get_json()['invites']
        assert [i['status'] for i in remaining] == ['used']
