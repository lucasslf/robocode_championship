import io
from pathlib import Path
from unittest.mock import patch

import pytest
from flask import Flask
from werkzeug.security import generate_password_hash

from robot_service.api import robot as robot_api
from robot_service.auth_tokens import (
    derive_private_key, issue_token)
from robot_service.domain.account import User
from robot_service.domain.repository import Repository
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
    with app.app_context():
        db.create_all()
        user = User(username='player1',
                    password_hash=generate_password_hash('password-123'))
        db.session.add(user)
        db.session.commit()
        token = issue_token({'sub': str(user.id)}, derive_private_key(SECRET), 3600)
    return app.test_client(), tmp_path, {'Authorization': 'Bearer ' + token}


def _upload_data(name, jar_bytes, filename='robot.jar'):
    return {'name': name, 'ai_built': 'false',
            'file': (io.BytesIO(jar_bytes), filename)}


class TestUploadScanAtTheRoute:

    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_malicious_upload_rejected_with_no_row_and_no_event(
        self, mocked_repo, client
    ):
        test_client, _tmp_path, headers = client
        jar = (FIXTURES / 'NetworkRobot.jar').read_bytes()

        resp = test_client.post(
            '/robots/',
            data=_upload_data('EvilNet', jar, 'evil.jar'),
            content_type='multipart/form-data',
            headers=headers,
        )

        assert resp.status_code == 400
        assert b'java/net/Socket' not in resp.data
        assert resp.get_json()['error'] == (
            "We couldn't accept this robot jar. "
            'Please contact support for help.')
        # Stable code for agents; findings stay out of the body.
        assert resp.get_json()['code'] == 'robot_jar_rejected'
        mocked_repo.save.assert_not_called()

    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_benign_upload_passes_scan_and_saves(self, mocked_repo, client):
        test_client, tmp_path, headers = client
        jar = (FIXTURES / 'BenignUtilRobot.jar').read_bytes()

        resp = test_client.post(
            '/robots/',
            data=_upload_data('Benign', jar, 'benign.jar'),
            content_type='multipart/form-data',
            headers=headers,
        )

        assert resp.status_code == 201, resp.data
        mocked_repo.save.assert_called_once()
        saved = tmp_path / resp.get_json()['file_name']
        assert saved.exists()
        assert saved.read_bytes() == jar


    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_admin_sees_scanner_details(self, mocked_repo, client):
        test_client, _tmp_path, _headers = client
        app = test_client.application
        with app.app_context():
            admin = User(username='admin1', role='admin',
                         password_hash=generate_password_hash('password-123'))
            db.session.add(admin)
            db.session.commit()
            token = issue_token({'sub': str(admin.id)}, derive_private_key(SECRET), 3600)
        jar = (FIXTURES / 'NetworkRobot.jar').read_bytes()
        resp = test_client.post(
            '/robots/',
            data=_upload_data('EvilNet', jar, 'evil.jar'),
            content_type='multipart/form-data',
            headers={'Authorization': 'Bearer ' + token},
        )
        assert resp.status_code == 400
        assert b'java/net/Socket' in resp.data
        mocked_repo.save.assert_not_called()


    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_player_cannot_use_legacy_import(self, mocked_repo, client):
        test_client, _tmp_path, headers = client
        jar = (FIXTURES / 'FileAccessRobot.jar').read_bytes()
        data = _upload_data('Legacy', jar, 'legacy.jar')
        data['legacy_import'] = 'true'
        resp = test_client.post(
            '/robots/', data=data,
            content_type='multipart/form-data', headers=headers)
        assert resp.status_code == 400
        assert b'java/io/File' not in resp.data
        mocked_repo.save.assert_not_called()

    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_admin_legacy_import_allows_file_reference(
            self, mocked_repo, client):
        test_client, _tmp_path, _headers = client
        app = test_client.application
        with app.app_context():
            admin = User(username='admin2', role='admin',
                         password_hash=generate_password_hash('password-123'))
            db.session.add(admin)
            db.session.commit()
            token = issue_token({'sub': str(admin.id)}, derive_private_key(SECRET), 3600)
        jar = (FIXTURES / 'FileAccessRobot.jar').read_bytes()
        data = _upload_data('Legacy', jar, 'legacy.jar')
        data['legacy_import'] = 'true'
        data['author_name'] = 'Original Author'
        resp = test_client.post(
            '/robots/', data=data,
            content_type='multipart/form-data',
            headers={'Authorization': 'Bearer ' + token})
        assert resp.status_code == 201, resp.data
        # No owner_id: unclaimed, never owned by the importing admin.
        body = resp.get_json()
        assert body['owner_id'] is None
        assert body['owner_username'] is None
        assert body['author_name'] == 'Original Author'
        assert body['unclaimed'] is True
        mocked_repo.save.assert_called_once()

    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_admin_legacy_import_requires_author_name(
            self, mocked_repo, client):
        test_client, _tmp_path, _headers = client
        app = test_client.application
        with app.app_context():
            admin = User(username='admin-noauthor', role='admin',
                         password_hash=generate_password_hash('password-123'))
            db.session.add(admin)
            db.session.commit()
            token = issue_token({'sub': str(admin.id)}, derive_private_key(SECRET), 3600)
        jar = (FIXTURES / 'FileAccessRobot.jar').read_bytes()
        data = _upload_data('Legacy', jar, 'legacy.jar')
        data['legacy_import'] = 'true'
        resp = test_client.post(
            '/robots/', data=data,
            content_type='multipart/form-data',
            headers={'Authorization': 'Bearer ' + token})
        assert resp.status_code == 400
        assert b'author_name' in resp.data
        mocked_repo.save.assert_not_called()

    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_player_cannot_set_author_name(self, mocked_repo, client):
        # Attribution cannot be spoofed on an ordinary upload.
        test_client, _tmp_path, headers = client
        jar = (FIXTURES / 'BenignUtilRobot.jar').read_bytes()
        data = _upload_data('Benign', jar, 'benign.jar')
        data['author_name'] = 'Someone Else'
        resp = test_client.post(
            '/robots/', data=data,
            content_type='multipart/form-data', headers=headers)
        assert resp.status_code == 400
        mocked_repo.save.assert_not_called()


    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_admin_legacy_import_can_assign_owner(
            self, mocked_repo, client):
        test_client, _tmp_path, _headers = client
        app = test_client.application
        with app.app_context():
            admin = User(username='admin3', role='admin',
                         password_hash=generate_password_hash('password-123'))
            owner = User(username='legacy-owner',
                         password_hash=generate_password_hash('password-123'))
            db.session.add_all([admin, owner])
            db.session.commit()
            token = issue_token({'sub': str(admin.id)}, derive_private_key(SECRET), 3600)
            owner_id = str(owner.id)
        jar = (FIXTURES / 'FileAccessRobot.jar').read_bytes()
        data = _upload_data('Legacy', jar, 'legacy.jar')
        data['legacy_import'] = 'true'
        data['owner_id'] = owner_id
        data['author_name'] = 'Original Author'
        resp = test_client.post(
            '/robots/', data=data,
            content_type='multipart/form-data',
            headers={'Authorization': 'Bearer ' + token})
        assert resp.status_code == 201, resp.data
        assert resp.get_json()['owner_id'] == owner_id
        assert resp.get_json()['author_name'] == 'Original Author'
        assert resp.get_json()['unclaimed'] is False
        mocked_repo.save.assert_called_once()

    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_player_cannot_assign_owner(self, mocked_repo, client):
        test_client, _tmp_path, headers = client
        jar = (FIXTURES / 'BenignUtilRobot.jar').read_bytes()
        data = _upload_data('Benign', jar, 'benign.jar')
        data['owner_id'] = '00000000-0000-0000-0000-000000000001'
        resp = test_client.post(
            '/robots/', data=data,
            content_type='multipart/form-data', headers=headers)
        assert resp.status_code == 400
        mocked_repo.save.assert_not_called()
