"""Claim/takedown scaffolding (docs/unclaimed-legacy.md): the
published contact is a config placeholder until set, and hard purge
is admin-session-only, soft-delete-first, and name+reason gated.
"""
import io
from pathlib import Path
from unittest.mock import MagicMock, patch

import pytest
from flask import Flask
from werkzeug.security import generate_password_hash

from robot_service.api import admin as admin_api
from robot_service.api import auth as auth_api
from robot_service.api import robot as robot_api
from robot_service.auth_tokens import derive_private_key, issue_token
from robot_service.domain.account import User
from robot_service.domain.robot import Robot, RobotVersion
from robot_service.infra.db import db

FIXTURES = Path(__file__).parent.parent.parent / 'fixtures' / 'jars'
SECRET = 'claim-takedown-test-secret-0123456789'


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    monkeypatch.delenv('SUPPORT_CONTACT', raising=False)
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = 'sqlite:///' + str(
        tmp_path / 't.db')
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    db.init_app(app)
    app.register_blueprint(auth_api.bp)
    app.register_blueprint(robot_api.bp)
    app.register_blueprint(admin_api.bp)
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
        yield app.test_client(), tokens, tmp_path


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


def _purge(client, tokens, robot, who='admin', **overrides):
    body = {'confirm_robot_name': robot['name'],
            'reason': 'author takedown request'}
    body.update(overrides)
    return client.post(
        f"/admin/robots/{robot['id']}/purge", json=body,
        headers=_headers(tokens[who]))


class TestContactConfig:
    def test_unset_contact_is_unpublished_placeholder(
            self, client):
        test_client, _tokens, _tmp = client
        resp = test_client.get('/auth/contact-config')
        assert resp.status_code == 200
        assert resp.get_json() == {'support_contact': None}

    def test_configured_email_and_https_url_publish(
            self, client, monkeypatch):
        test_client, _tokens, _tmp = client
        monkeypatch.setenv('SUPPORT_CONTACT', 'ops@example.org')
        assert test_client.get(
            '/auth/contact-config').get_json() == {
                'support_contact': 'ops@example.org'}
        monkeypatch.setenv(
            'SUPPORT_CONTACT', 'https://example.org/contact')
        assert test_client.get(
            '/auth/contact-config').get_json() == {
                'support_contact': 'https://example.org/contact'}

    def test_malformed_contact_fails_closed(
            self, client, monkeypatch):
        test_client, _tokens, _tmp = client
        for value in ('not a contact', 'javascript:alert(1)',
                      'http://example.org', 'x' * 201):
            monkeypatch.setenv('SUPPORT_CONTACT', value)
            assert test_client.get(
                '/auth/contact-config').get_json() == {
                    'support_contact': None}, value


class TestHardPurge:
    def test_live_robot_cannot_be_purged(self, client):
        test_client, tokens, _tmp = client
        robot = _import_unclaimed(test_client, tokens)
        resp = _purge(test_client, tokens, robot)
        assert resp.status_code == 409
        assert test_client.get(
            f"/robots/{robot['id']}").status_code == 200

    def test_player_and_anonymous_cannot_purge(self, client):
        test_client, tokens, _tmp = client
        robot = _import_unclaimed(test_client, tokens)
        test_client.delete(
            f"/admin/robots/{robot['id']}",
            headers=_headers(tokens['admin']))
        assert _purge(
            test_client, tokens, robot,
            who='player1').status_code == 403
        assert test_client.post(
            f"/admin/robots/{robot['id']}/purge",
            json={'confirm_robot_name': robot['name'],
                  'reason': 'takedown'}).status_code == 401

    def test_wrong_name_or_missing_reason_refused(self, client):
        test_client, tokens, tmp_path = client
        robot = _import_unclaimed(test_client, tokens)
        jar_path = tmp_path / robot['file_name']
        assert jar_path.exists()
        test_client.delete(
            f"/admin/robots/{robot['id']}",
            headers=_headers(tokens['admin']))
        assert _purge(
            test_client, tokens, robot,
            confirm_robot_name='OtherBot').status_code == 400
        assert _purge(
            test_client, tokens, robot, reason='  ').status_code == 400
        assert _purge(
            test_client, tokens, robot,
            reason='x' * 201).status_code == 400
        # Nothing was removed by the refused attempts.
        assert jar_path.exists()
        robots = test_client.get(
            '/admin/robots?include_deleted=true',
            headers=_headers(tokens['admin'])).get_json()['robots']
        assert [r['id'] for r in robots] == [robot['id']]

    def test_purge_removes_row_versions_and_jar(self, client):
        test_client, tokens, tmp_path = client
        robot = _import_unclaimed(test_client, tokens)
        jar_path = tmp_path / robot['file_name']
        assert jar_path.exists()
        test_client.delete(
            f"/admin/robots/{robot['id']}",
            headers=_headers(tokens['admin']))
        resp = _purge(test_client, tokens, robot)
        assert resp.status_code == 200, resp.data
        report = resp.get_json()['purge']
        assert report['purged'] is True
        assert report['name'] == 'LegacyBot'
        assert report['author_name'] == 'Original Author'
        assert report['unclaimed'] is True
        assert report['versions_removed'] == 1
        assert report['jar_files_removed'] == 1
        assert report['jar_files_retained_shared'] == 0
        assert 'robot-service only' in report['scope']
        assert not jar_path.exists()
        assert test_client.get(
            f"/robots/{robot['id']}").status_code == 404
        # Second purge: gone, not silently successful.
        assert _purge(test_client, tokens, robot).status_code == 404
        with test_client.application.app_context():
            assert db.session.get(Robot, robot['id']) is None
            assert db.session.execute(
                db.select(db.func.count()).select_from(
                    RobotVersion)).scalar_one() == 0

    def test_shared_jar_file_is_retained(self, client):
        test_client, tokens, tmp_path = client
        robot = _import_unclaimed(test_client, tokens)
        jar_path = tmp_path / robot['file_name']
        with test_client.application.app_context():
            other = Robot(name='OtherBot',
                          file_name=robot['file_name'],
                          author_name='Other Author')
            db.session.add(other)
            db.session.commit()
        test_client.delete(
            f"/admin/robots/{robot['id']}",
            headers=_headers(tokens['admin']))
        resp = _purge(test_client, tokens, robot)
        assert resp.status_code == 200, resp.data
        report = resp.get_json()['purge']
        assert report['jar_files_removed'] == 0
        assert report['jar_files_retained_shared'] == 1
        assert jar_path.exists()
