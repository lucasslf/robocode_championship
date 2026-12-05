"""Per-user quotas + upload rate limit (security review #4/#11)."""

import io
from pathlib import Path
from unittest.mock import MagicMock, patch

import pytest
from flask import Flask

from robot_service.api import auth as auth_api
from robot_service.api import robot as robot_api
from robot_service.infra.db import db
from robot_service.service import auth as auth_service

FIXTURES = Path(__file__).parent.parent.parent / 'fixtures' / 'jars'
SECRET = 'test-secret-that-is-at-least-32-chars-long!!'
ADMIN_PASSWORD = 'admin-password-123'
PLAYER_PASSWORD = 'player-password-123'


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    monkeypatch.setenv('ADMIN_USERNAME', 'admin')
    monkeypatch.setenv('ADMIN_PASSWORD', ADMIN_PASSWORD)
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
        yield app.test_client()


def _headers(token):
    return {'Authorization': 'Bearer ' + token}


def _player_token(client):
    admin = client.post('/auth/login', json={
        'username': 'admin', 'password': ADMIN_PASSWORD})
    invite = client.post(
        '/auth/invites', json={},
        headers=_headers(admin.get_json()['token']))
    resp = client.post('/auth/register', json={
        'username': 'player1', 'password': PLAYER_PASSWORD,
        'invite_code': invite.get_json()['invite_code']})
    assert resp.status_code == 201, resp.data
    return resp.get_json()['token']


def _jar():
    return (FIXTURES / 'BenignUtilRobot.jar').read_bytes()


def _create(client, token, name):
    return client.post('/robots/', data={
        'ai_built': 'false', 'name': name,
        'file': (io.BytesIO(_jar()), 'benign.jar')},
        content_type='multipart/form-data', headers=_headers(token))


def test_robot_quota(client, monkeypatch):
    monkeypatch.setenv('MAX_ROBOTS_PER_USER', '1')
    token = _player_token(client)
    assert _create(client, token, 'One').status_code == 201
    resp = _create(client, token, 'Two')
    assert resp.status_code == 403
    assert b'quota' in resp.data


def test_version_quota(client, monkeypatch):
    monkeypatch.setenv('MAX_VERSIONS_PER_ROBOT', '1')
    token = _player_token(client)
    robot_id = _create(client, token, 'One').get_json()['id']
    resp = client.post(
        f'/robots/{robot_id}/versions',
        data={'file': (io.BytesIO(_jar()), 'benign.jar')},
        content_type='multipart/form-data', headers=_headers(token))
    assert resp.status_code == 403
    assert b'quota' in resp.data


def test_storage_quota(client, monkeypatch):
    monkeypatch.setenv('MAX_ROBOT_STORAGE_BYTES_PER_USER', '10')
    token = _player_token(client)
    resp = _create(client, token, 'One')
    assert resp.status_code == 403
    assert b'storage quota' in resp.data


def test_upload_rate_limit(client, monkeypatch):
    monkeypatch.setenv('ROBOT_UPLOAD_RATE_LIMIT_PER_HOUR', '1')
    token = _player_token(client)
    assert _create(client, token, 'One').status_code == 201
    resp = _create(client, token, 'Two')
    assert resp.status_code == 429
    # Agent-actionable: stable code + retry_after (body + header).
    assert resp.get_json()['code'] == 'rate_limited'
    assert resp.get_json()['retry_after'] > 0
    assert int(resp.headers['Retry-After']) > 0
