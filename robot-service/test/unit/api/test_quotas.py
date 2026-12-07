"""Per-user quotas + upload rate limit (security review #4/#11),
including concurrent requests racing the same quota: exactly the
requests that fit may succeed, never more."""

import io
import threading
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


def _concurrently(client, fn, count=2):
    """Run fn(thread_client, index) in `count` threads released
    together; return the list of responses."""
    barrier = threading.Barrier(count)
    results = [None] * count
    errors = []

    def run(index):
        try:
            barrier.wait(timeout=10)
            results[index] = fn(
                client.application.test_client(), index)
        except Exception as error:  # surfaced by the assert below
            errors.append(error)

    threads = [threading.Thread(target=run, args=(i,))
               for i in range(count)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join(timeout=30)
    assert not errors, errors
    assert all(result is not None for result in results)
    return results


def _statuses(responses):
    return sorted(response.status_code for response in responses)


def test_concurrent_robot_quota(client, monkeypatch):
    monkeypatch.setenv('MAX_ROBOTS_PER_USER', '1')
    token = _player_token(client)
    responses = _concurrently(
        client,
        lambda c, i: _create(c, token, f'Bot{i}'))
    assert _statuses(responses) == [201, 403]


def test_concurrent_storage_quota(client, monkeypatch):
    # Room for exactly one jar.
    monkeypatch.setenv(
        'MAX_ROBOT_STORAGE_BYTES_PER_USER', str(len(_jar())))
    token = _player_token(client)
    responses = _concurrently(
        client,
        lambda c, i: _create(c, token, f'Bot{i}'))
    assert _statuses(responses) == [201, 403]


def test_concurrent_version_quota(client, monkeypatch):
    # Initial version + room for exactly one more.
    monkeypatch.setenv('MAX_VERSIONS_PER_ROBOT', '2')
    token = _player_token(client)
    robot_id = _create(client, token, 'One').get_json()['id']
    responses = _concurrently(
        client,
        lambda c, i: c.post(
            f'/robots/{robot_id}/versions',
            data={'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data',
            headers=_headers(token)))
    assert _statuses(responses) == [201, 403]


def test_concurrent_api_key_quota(client):
    token = _player_token(client)
    for index in range(19):
        assert client.post(
            '/auth/api-keys', json={'name': f'key{index}'},
            headers=_headers(token)).status_code == 201
    responses = _concurrently(
        client,
        lambda c, i: c.post(
            '/auth/api-keys', json={'name': f'race{i}'},
            headers=_headers(token)))
    assert _statuses(responses) == [201, 403]


def test_concurrent_invite_single_use(client):
    admin = client.post('/auth/login', json={
        'username': 'admin', 'password': ADMIN_PASSWORD})
    invite = client.post(
        '/auth/invites', json={},
        headers=_headers(admin.get_json()['token']))
    code = invite.get_json()['invite_code']
    responses = _concurrently(
        client,
        lambda c, i: c.post('/auth/register', json={
            'username': f'racer{i}',
            'password': PLAYER_PASSWORD,
            'invite_code': code}))
    assert _statuses(responses) == [201, 403]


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


def test_daily_new_robot_quota(client, monkeypatch):
    monkeypatch.setenv('MAX_NEW_ROBOTS_PER_USER_PER_DAY', '1')
    token = _player_token(client)
    robot_id = _create(client, token, 'One').get_json()['id']
    resp = _create(client, token, 'Two')
    assert resp.status_code == 429
    assert resp.get_json()['code'] == 'daily_robot_quota_reached'
    assert resp.get_json()['retry_after'] > 0
    assert int(resp.headers['Retry-After']) > 0
    # New versions of existing robots are not new robots.
    resp = client.post(
        f'/robots/{robot_id}/versions',
        data={'file': (io.BytesIO(_jar()), 'benign.jar')},
        content_type='multipart/form-data', headers=_headers(token))
    assert resp.status_code == 201


def test_daily_new_robot_quota_counts_soft_deleted(
        client, monkeypatch):
    monkeypatch.setenv('MAX_NEW_ROBOTS_PER_USER_PER_DAY', '1')
    token = _player_token(client)
    robot_id = _create(client, token, 'One').get_json()['id']
    assert client.delete(
        f'/robots/{robot_id}',
        headers=_headers(token)).status_code == 204
    resp = _create(client, token, 'Two')
    assert resp.status_code == 429
    assert resp.get_json()['code'] == 'daily_robot_quota_reached'


def test_daily_new_robot_quota_resets_next_utc_day(
        client, monkeypatch):
    from datetime import timedelta

    from robot_service.domain.robot import Robot

    monkeypatch.setenv('MAX_NEW_ROBOTS_PER_USER_PER_DAY', '1')
    token = _player_token(client)
    robot_id = _create(client, token, 'One').get_json()['id']
    with client.application.app_context():
        robot = db.session.get(Robot, robot_id)
        robot.created_at -= timedelta(days=1)
        db.session.commit()
    assert _create(client, token, 'Two').status_code == 201


def test_daily_new_robot_quota_legacy_import_exempt(
        client, monkeypatch):
    monkeypatch.setenv('MAX_NEW_ROBOTS_PER_USER_PER_DAY', '1')
    token = _player_token(client)
    player_id = _create(client, token, 'One').get_json()['owner_id']
    admin = client.post('/auth/login', json={
        'username': 'admin', 'password': ADMIN_PASSWORD})
    resp = client.post('/robots/', data={
        'ai_built': 'false', 'name': 'Legacy',
        'legacy_import': 'true', 'owner_id': player_id,
        'author_name': 'Original Author',
        'file': (io.BytesIO(_jar()), 'benign.jar')},
        content_type='multipart/form-data',
        headers=_headers(admin.get_json()['token']))
    assert resp.status_code == 201, resp.data


def test_concurrent_daily_new_robot_quota(client, monkeypatch):
    monkeypatch.setenv('MAX_NEW_ROBOTS_PER_USER_PER_DAY', '1')
    token = _player_token(client)
    responses = _concurrently(
        client,
        lambda c, i: _create(c, token, f'Bot{i}'))
    assert _statuses(responses) == [201, 429]
