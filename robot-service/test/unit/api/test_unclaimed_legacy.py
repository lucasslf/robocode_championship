"""Unclaimed/legacy prep (docs/unclaimed-legacy.md): attribution is
always recorded, unclaimed robots have no owner account, and only an
admin can claim/unclaim or correct attribution."""
import io
from pathlib import Path
from unittest.mock import MagicMock, patch

import pytest
from flask import Flask
from werkzeug.security import generate_password_hash

from robot_service.api import robot as robot_api
from robot_service.auth_tokens import derive_private_key, issue_token
from robot_service.domain.account import User
from robot_service.domain.robot import Robot
from robot_service.infra.db import db

FIXTURES = Path(__file__).parent.parent.parent / 'fixtures' / 'jars'
SECRET = 'test-secret-key-at-least-32-characters-long'


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = 'sqlite:///' + str(tmp_path / 't.db')
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    db.init_app(app)
    app.register_blueprint(robot_api.bp)
    sender = MagicMock()
    with patch('robot_service.domain.repository.robot_message_sender',
               sender):
        with app.app_context():
            db.create_all()
            admin = User(
                username='admin', role='admin',
                password_hash=generate_password_hash('password-123'))
            player = User(
                username='player1',
                password_hash=generate_password_hash('password-123'))
            db.session.add_all([admin, player])
            db.session.commit()
            tokens = {
                user.username: issue_token(
                    {'sub': str(user.id)}, derive_private_key(SECRET),
                    3600)
                for user in (admin, player)}
            ids = {user.username: str(user.id)
                   for user in (admin, player)}
        yield app.test_client(), tokens, ids


def _headers(token):
    return {'Authorization': 'Bearer ' + token}


def _import_unclaimed(client, tokens, name='LegacyBot'):
    jar = (FIXTURES / 'FileAccessRobot.jar').read_bytes()
    resp = client.post('/robots/', data={
        'name': name, 'ai_built': 'false', 'legacy_import': 'true',
        'author_name': 'Original Author',
        'file': (io.BytesIO(jar), 'legacy.jar'),
    }, content_type='multipart/form-data',
        headers=_headers(tokens['admin']))
    assert resp.status_code == 201, resp.data
    return resp.get_json()


class TestUnclaimedLegacy:
    def test_unclaimed_import_has_author_and_no_owner(self, client):
        test_client, tokens, _ids = client
        robot = _import_unclaimed(test_client, tokens)
        assert robot['owner_id'] is None
        assert robot['owner_username'] is None
        assert robot['author_name'] == 'Original Author'
        assert robot['unclaimed'] is True

    def test_duplicate_unclaimed_name_rejected(self, client):
        test_client, tokens, _ids = client
        _import_unclaimed(test_client, tokens)
        jar = (FIXTURES / 'FileAccessRobot.jar').read_bytes()
        resp = test_client.post('/robots/', data={
            'name': 'LegacyBot', 'ai_built': 'false',
            'legacy_import': 'true', 'author_name': 'Other Author',
            'file': (io.BytesIO(jar), 'legacy2.jar'),
        }, content_type='multipart/form-data',
            headers=_headers(tokens['admin']))
        assert resp.status_code == 409

    def test_player_cannot_manage_unclaimed_robot(self, client):
        test_client, tokens, ids = client
        robot = _import_unclaimed(test_client, tokens)
        resp = test_client.patch(
            f"/robots/{robot['id']}",
            json={'owner_id': ids['player1']},
            headers=_headers(tokens['player1']))
        assert resp.status_code == 403

    def test_admin_claim_keeps_attribution(self, client):
        test_client, tokens, ids = client
        robot = _import_unclaimed(test_client, tokens)
        resp = test_client.patch(
            f"/robots/{robot['id']}",
            json={'owner_id': ids['player1']},
            headers=_headers(tokens['admin']))
        assert resp.status_code == 200, resp.data
        body = resp.get_json()
        assert body['owner_id'] == ids['player1']
        assert body['owner_username'] == 'player1'
        assert body['author_name'] == 'Original Author'
        assert body['unclaimed'] is False

    def test_owner_cannot_rewrite_attribution_or_unclaim(self, client):
        test_client, tokens, ids = client
        robot = _import_unclaimed(test_client, tokens)
        test_client.patch(
            f"/robots/{robot['id']}",
            json={'owner_id': ids['player1']},
            headers=_headers(tokens['admin']))
        for payload in ({'author_name': 'Me'}, {'owner_id': None}):
            resp = test_client.patch(
                f"/robots/{robot['id']}", json=payload,
                headers=_headers(tokens['player1']))
            assert resp.status_code == 403, payload

    def test_admin_unclaim_requires_recorded_author(self, client):
        test_client, tokens, ids = client
        app = test_client.application
        with app.app_context():
            robot = Robot(name='NoAuthor', file_name='x.jar',
                          owner_id=ids['player1'])
            db.session.add(robot)
            db.session.commit()
            robot_id = str(robot.id)
        resp = test_client.patch(
            f'/robots/{robot_id}', json={'owner_id': None},
            headers=_headers(tokens['admin']))
        assert resp.status_code == 400
        # Recording attribution first makes the unclaim legal.
        resp = test_client.patch(
            f'/robots/{robot_id}',
            json={'author_name': 'Original Author',
                  'owner_id': None},
            headers=_headers(tokens['admin']))
        assert resp.status_code == 200, resp.data
        assert resp.get_json()['unclaimed'] is True
        assert resp.get_json()['author_name'] == 'Original Author'

    def test_admin_claim_rejects_unknown_or_inactive_user(self, client):
        test_client, tokens, _ids = client
        robot = _import_unclaimed(test_client, tokens)
        resp = test_client.patch(
            f"/robots/{robot['id']}",
            json={'owner_id': '00000000-0000-0000-0000-000000000001'},
            headers=_headers(tokens['admin']))
        assert resp.status_code == 400
