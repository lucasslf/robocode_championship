import hashlib
import io
from pathlib import Path
from unittest.mock import MagicMock, patch

import pytest
from flask import Flask

from robot_service.api import auth as auth_api
from robot_service.api import robot as robot_api
from robot_service.domain.robot import Robot
from robot_service.infra.db import db
from robot_service.service import auth as auth_service

FIXTURES = Path(__file__).parent.parent.parent / 'fixtures' / 'jars'
SECRET = 'test-secret-key-at-least-32-characters-long'
ADMIN_PASSWORD = 'admin-password-123'
PLAYER_PASSWORD = 'player-password-123'


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    monkeypatch.setenv('ADMIN_USERNAME', 'admin')
    monkeypatch.setenv('ADMIN_PASSWORD', ADMIN_PASSWORD)
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = 'sqlite:///' + str(tmp_path / 't.db')
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    db.init_app(app)
    app.register_blueprint(auth_api.bp)
    app.register_blueprint(robot_api.bp)
    with app.app_context():
        db.create_all()
        auth_service.seed_admin_from_env()
    sender = MagicMock()
    with patch('robot_service.domain.repository.robot_message_sender', sender):
        yield app.test_client(), sender


def _headers(token):
    return {'Authorization': 'Bearer ' + token}


def _admin_token(client):
    resp = client.post('/auth/login', json={
        'username': 'admin', 'password': ADMIN_PASSWORD})
    assert resp.status_code == 200, resp.data
    return resp.get_json()['token']


def _player_token(client, username='player1'):
    invite = client.post('/auth/invites', json={},
                         headers=_headers(_admin_token(client)))
    resp = client.post('/auth/register', json={
        'username': username, 'password': PLAYER_PASSWORD,
        'invite_code': invite.get_json()['invite_code']})
    assert resp.status_code == 201, resp.data
    return resp.get_json()['token']


def _jar(name='BenignUtilRobot.jar'):
    return (FIXTURES / name).read_bytes()


def _create(client, token, ai_built='false', name=None, jar=None,
            filename='benign.jar'):
    data = {'ai_built': ai_built,
            'file': (io.BytesIO(jar or _jar()), filename)}
    if name:
        data['name'] = name
    return client.post('/robots/', data=data,
                       content_type='multipart/form-data',
                       headers=_headers(token))


class TestCreateRobot:

    def test_requires_auth(self, client):
        test_client, _ = client
        resp = test_client.post('/robots/', data={
            'ai_built': 'false',
            'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data')
        assert resp.status_code == 401

    def test_jar_required(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        resp = test_client.post('/robots/', data={'ai_built': 'false'},
                                content_type='multipart/form-data',
                                headers=_headers(token))
        assert resp.status_code == 400

    def test_ai_declaration_required(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        resp = test_client.post('/robots/', data={
            'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data', headers=_headers(token))
        assert resp.status_code == 400
        assert b'ai_built' in resp.data

    def test_name_inferred_and_defaults(self, client):
        test_client, sender = client
        token = _player_token(test_client)
        resp = _create(test_client, token, ai_built='true')
        assert resp.status_code == 201, resp.data
        body = resp.get_json()
        assert body['name'] == 'BenignUtilRobot'
        assert body['ai_built'] is True
        assert body['ladder_participation'] is True
        assert body['private_ladder_allowed'] is True
        assert body['owner_id']
        assert body['active_version']['version_label'] == '1.0'
        assert body['active_version']['classname'] == 'fixtures.BenignUtilRobot'
        # Slice 3: jar hash recorded at upload, exposed + on event.
        expected_hash = hashlib.sha256(_jar()).hexdigest()
        assert body['active_version']['jar_sha256'] == expected_hash
        sender.send.assert_called_once()
        event = sender.send.call_args[0][0]
        assert event.event == 'RobotCreated'
        assert event.robot_name == 'BenignUtilRobot'
        assert event.owner_id == body['owner_id']
        assert event.ai_built is True
        assert event.jar_sha256 == expected_hash

    def test_name_unique_per_owner_not_globally(self, client):
        test_client, _ = client
        first = _player_token(test_client, 'player1')
        second = _player_token(test_client, 'player2')
        assert _create(test_client, first).status_code == 201
        assert _create(test_client, first).status_code == 409
        assert _create(test_client, second).status_code == 201

    def test_guest_can_list_and_read(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        created = _create(test_client, token).get_json()
        assert test_client.get('/robots/').status_code == 200
        resp = test_client.get('/robots/' + created['id'])
        assert resp.status_code == 200
        assert resp.get_json()['name'] == 'BenignUtilRobot'


class TestUpdateAndDelete:

    def test_owner_rename_and_settings(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        robot = _create(test_client, token).get_json()
        resp = test_client.patch('/robots/' + robot['id'], json={
            'name': 'Renamed', 'ladder_participation': False,
            'private_ladder_allowed': False}, headers=_headers(token))
        assert resp.status_code == 200, resp.data
        body = resp.get_json()
        assert body['name'] == 'Renamed'
        assert body['ladder_participation'] is False
        assert body['private_ladder_allowed'] is False

    def test_non_owner_cannot_mutate_admin_can(self, client):
        test_client, _ = client
        owner = _player_token(test_client, 'player1')
        other = _player_token(test_client, 'player2')
        robot = _create(test_client, owner).get_json()
        resp = test_client.patch('/robots/' + robot['id'],
                                 json={'name': 'Hijack'},
                                 headers=_headers(other))
        assert resp.status_code == 403
        resp = test_client.delete('/robots/' + robot['id'],
                                  headers=_headers(other))
        assert resp.status_code == 403
        resp = test_client.patch('/robots/' + robot['id'],
                                 json={'name': 'AdminRename'},
                                 headers=_headers(_admin_token(test_client)))
        assert resp.status_code == 200

    def test_ai_flag_admin_only_correction(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        robot = _create(test_client, token).get_json()
        resp = test_client.patch('/robots/' + robot['id'],
                                 json={'ai_built': True},
                                 headers=_headers(token))
        assert resp.status_code == 403
        resp = test_client.patch(
            '/robots/' + robot['id'], json={'ai_built': True},
            headers=_headers(_admin_token(test_client)))
        assert resp.status_code == 200
        assert resp.get_json()['ai_built'] is True

    def test_soft_delete_hides_robot(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        robot = _create(test_client, token).get_json()
        resp = test_client.delete('/robots/' + robot['id'],
                                  headers=_headers(token))
        assert resp.status_code == 204
        assert test_client.get('/robots/' + robot['id']).status_code == 404
        assert test_client.get('/robots/').get_json() == []
        with test_client.application.app_context():
            stored = db.session.get(Robot, robot['id'])
            assert stored is not None and stored.deleted_at is not None


class TestVersions:

    def test_new_version_activates_and_reannounces(self, client):
        test_client, sender = client
        token = _player_token(test_client)
        robot = _create(test_client, token).get_json()
        resp = test_client.post(
            '/robots/' + robot['id'] + '/versions',
            data={'file': (io.BytesIO(_jar('smoke.SmokeBotA_1.0.jar')),
                           'smoke.SmokeBotA_1.0.jar')},
            content_type='multipart/form-data', headers=_headers(token))
        assert resp.status_code == 201, resp.data
        version = resp.get_json()
        assert version['is_active'] is True
        assert version['classname'] == 'smoke.SmokeBotA'
        assert version['jar_sha256'] == hashlib.sha256(
            _jar('smoke.SmokeBotA_1.0.jar')).hexdigest()
        versions = test_client.get(
            '/robots/' + robot['id'] + '/versions').get_json()
        assert len(versions) == 2
        assert sum(1 for v in versions if v['is_active']) == 1
        updated = test_client.get('/robots/' + robot['id']).get_json()
        assert updated['active_version_id'] == version['id']
        assert updated['file_name'] == version['file_name']
        assert sender.send.call_count == 2

    def test_inactive_upload_then_activate(self, client):
        test_client, sender = client
        token = _player_token(test_client)
        robot = _create(test_client, token).get_json()
        resp = test_client.post(
            '/robots/' + robot['id'] + '/versions',
            data={'activate': 'false',
                  'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data', headers=_headers(token))
        assert resp.status_code == 201
        version = resp.get_json()
        assert version['is_active'] is False
        assert sender.send.call_count == 1
        resp = test_client.post(
            '/robots/' + robot['id'] + '/versions/' + version['id']
            + '/activate', headers=_headers(token))
        assert resp.status_code == 200
        assert resp.get_json()['is_active'] is True
        assert sender.send.call_count == 2

    def test_non_owner_cannot_add_version(self, client):
        test_client, _ = client
        owner = _player_token(test_client, 'player1')
        other = _player_token(test_client, 'player2')
        robot = _create(test_client, owner).get_json()
        resp = test_client.post(
            '/robots/' + robot['id'] + '/versions',
            data={'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data', headers=_headers(other))
        assert resp.status_code == 403


class TestJarHashBackfill:

    def test_backfill_rehashes_pre_slice3_versions(self, client):
        from robot_service.domain.robot import RobotVersion
        from robot_service.service.robot import backfill_missing_jar_hashes
        test_client, _ = client
        robot = _create(test_client, _player_token(test_client)).get_json()
        with test_client.application.app_context():
            version = db.session.get(
                RobotVersion, robot['active_version_id'])
            version.jar_sha256 = None  # uploaded before slice 3
            db.session.commit()
            assert backfill_missing_jar_hashes() == 1
            assert version.jar_sha256 == hashlib.sha256(
                _jar()).hexdigest()
            assert backfill_missing_jar_hashes() == 0
