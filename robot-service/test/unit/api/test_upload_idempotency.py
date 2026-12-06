"""Upload Idempotency-Key (docs/agentic-cli.md agent prep slice).

Optional header on POST /robots/ and POST /robots/<id>/versions:
a retry with the same key and payload replays the original
robot/version (200, idempotent_replay) without a second row,
event, scan, or rate-limit hit; the same key with a different
payload is 409 idempotency_conflict. No key keeps the old
behavior (web UI).
"""
import io
from pathlib import Path
from unittest.mock import MagicMock, patch

import pytest
from flask import Flask

from robot_service.api import auth as auth_api
from robot_service.api import robot as robot_api
from robot_service.infra.db import db
from robot_service.infra.rate_limit import reset_rate_limits
from robot_service.service import auth as auth_service

FIXTURES = Path(__file__).parent.parent.parent / 'fixtures' / 'jars'
SECRET = 'test-secret-key-at-least-32-chars-long!!'
ADMIN_PASSWORD = 'admin-password-123'
PLAYER_PASSWORD = 'player-password-123'


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    monkeypatch.setenv('ADMIN_USERNAME', 'admin')
    monkeypatch.setenv('ADMIN_PASSWORD', ADMIN_PASSWORD)
    monkeypatch.delenv('ROBOT_UPLOAD_RATE_LIMIT_PER_HOUR',
                       raising=False)
    reset_rate_limits()
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = \
        'sqlite:///' + str(tmp_path / 't.db')
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    db.init_app(app)
    app.register_blueprint(auth_api.bp)
    app.register_blueprint(robot_api.bp)
    with app.app_context():
        db.create_all()
        auth_service.seed_admin_from_env()
    sender = MagicMock()
    with patch('robot_service.domain.repository.robot_message_sender',
               sender):
        yield app.test_client(), sender
    reset_rate_limits()


def _headers(token, key=None):
    headers = {'Authorization': 'Bearer ' + token}
    if key is not None:
        headers['Idempotency-Key'] = key
    return headers


def _player_token(client, username='player1'):
    admin = client.post('/auth/login', json={
        'username': 'admin', 'password': ADMIN_PASSWORD})
    invite = client.post(
        '/auth/invites', json={},
        headers=_headers(admin.get_json()['token']))
    resp = client.post('/auth/register', json={
        'username': username, 'password': PLAYER_PASSWORD,
        'invite_code': invite.get_json()['invite_code']})
    assert resp.status_code == 201, resp.data
    return resp.get_json()['token']


def _jar():
    return (FIXTURES / 'BenignUtilRobot.jar').read_bytes()


def _create(client, token, key=None, ai_built='true', name=None):
    data = {'ai_built': ai_built,
            'file': (io.BytesIO(_jar()), 'benign.jar')}
    if name:
        data['name'] = name
    return client.post('/robots/', data=data,
                       content_type='multipart/form-data',
                       headers=_headers(token, key))


def _version(client, token, robot_id, key=None, activate='true'):
    return client.post(
        f'/robots/{robot_id}/versions',
        data={'activate': activate,
              'file': (io.BytesIO(_jar()), 'benign.jar')},
        content_type='multipart/form-data',
        headers=_headers(token, key))


class TestCreateRobotIdempotency:

    def test_retry_replays_original_robot(self, client):
        test_client, sender = client
        token = _player_token(test_client)
        first = _create(test_client, token, key='upload-key-01')
        assert first.status_code == 201, first.data
        body = first.get_json()
        assert body['idempotent_replay'] is False
        assert body['idempotency_key'] == 'upload-key-01'

        retry = _create(test_client, token, key='upload-key-01')
        assert retry.status_code == 200, retry.data
        replay = retry.get_json()
        assert replay['id'] == body['id']
        assert replay['idempotent_replay'] is True
        # One robot, one RobotCreated event: the retry created
        # nothing and announced nothing.
        assert len(test_client.get('/robots/').get_json()) == 1
        sender.send.assert_called_once()

    def test_same_key_different_payload_conflicts(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        assert _create(test_client, token,
                       key='upload-key-02').status_code == 201
        conflict = _create(test_client, token, key='upload-key-02',
                           ai_built='false')
        assert conflict.status_code == 409, conflict.data
        assert conflict.get_json()['code'] == 'idempotency_conflict'
        renamed = _create(test_client, token, key='upload-key-02',
                          name='OtherName')
        assert renamed.status_code == 409

    def test_invalid_key_rejected(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        resp = _create(test_client, token, key='short')
        assert resp.status_code == 400, resp.data
        assert resp.get_json()['code'] == 'idempotency_key_invalid'
        assert test_client.get('/robots/').get_json() == []

    def test_key_is_scoped_to_uploader(self, client):
        test_client, _ = client
        first = _player_token(test_client, 'player1')
        second = _player_token(test_client, 'player2')
        assert _create(test_client, first,
                       key='shared-key-01').status_code == 201
        # Another account reusing the same key string is its own
        # request, not a replay of (or conflict with) player1's.
        resp = _create(test_client, second, key='shared-key-01')
        assert resp.status_code == 201, resp.data
        assert resp.get_json()['idempotent_replay'] is False

    def test_no_key_keeps_old_behavior(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        first = _create(test_client, token)
        assert first.status_code == 201, first.data
        assert 'idempotent_replay' not in first.get_json()
        # Duplicate name still conflicts without a key.
        assert _create(test_client, token).status_code == 409

    def test_replay_does_not_spend_rate_limit(self, client,
                                               monkeypatch):
        test_client, _ = client
        token = _player_token(test_client)
        monkeypatch.setenv('ROBOT_UPLOAD_RATE_LIMIT_PER_HOUR', '1')
        assert _create(test_client, token,
                       key='upload-key-03').status_code == 201
        # The one hourly slot is spent, but a retry replays.
        retry = _create(test_client, token, key='upload-key-03')
        assert retry.status_code == 200, retry.data
        # A genuinely new upload is still rate limited.
        fresh = _create(test_client, token, key='upload-key-04',
                        name='SecondBot')
        assert fresh.status_code == 429, fresh.data


class TestCreateVersionIdempotency:

    def test_retry_replays_original_version(self, client):
        test_client, sender = client
        token = _player_token(test_client)
        robot_id = _create(test_client, token).get_json()['id']
        first = _version(test_client, token, robot_id,
                         key='version-key-01')
        assert first.status_code == 201, first.data
        assert first.get_json()['idempotent_replay'] is False

        retry = _version(test_client, token, robot_id,
                         key='version-key-01')
        assert retry.status_code == 200, retry.data
        assert retry.get_json()['id'] == first.get_json()['id']
        assert retry.get_json()['idempotent_replay'] is True
        versions = test_client.get(
            f'/robots/{robot_id}/versions').get_json()
        assert len(versions) == 2  # initial + one uploaded
        # RobotCreated: create + activate-on-upload, not the retry.
        assert sender.send.call_count == 2

    def test_same_key_different_payload_conflicts(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        robot_id = _create(test_client, token).get_json()['id']
        assert _version(test_client, token, robot_id,
                        key='version-key-02').status_code == 201
        conflict = _version(test_client, token, robot_id,
                            key='version-key-02', activate='false')
        assert conflict.status_code == 409, conflict.data
        assert conflict.get_json()['code'] == 'idempotency_conflict'

    def test_create_and_version_keys_do_not_collide(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        created = _create(test_client, token, key='same-key-001')
        assert created.status_code == 201, created.data
        # Same key string, different endpoint/payload: the
        # fingerprint differs, so this is a conflict, never a
        # replay of the robot creation as a version.
        resp = _version(test_client, token,
                        created.get_json()['id'], key='same-key-001')
        assert resp.status_code == 409, resp.data


class TestUploadRateLimitShape:
    def test_rate_limited_carries_code_and_retry_after(
            self, client, monkeypatch):
        # Agents parse the stable code + retry_after, not prose:
        # an upload 429 must carry both (body and header).
        monkeypatch.setenv('ROBOT_UPLOAD_RATE_LIMIT_PER_HOUR', '1')
        test_client, _ = client
        token = _player_token(test_client)
        assert _create(test_client, token,
                       key='rate-key-001').status_code == 201
        resp = _create(test_client, token, key='rate-key-002',
                       name='Second')
        assert resp.status_code == 429, resp.data
        body = resp.get_json()
        assert body['code'] == 'rate_limited'
        assert body['retry_after'] > 0
        assert resp.headers['Retry-After'] == str(body['retry_after'])
