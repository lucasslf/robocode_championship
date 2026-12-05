"""Phase 1.5 runtime declaration (docs/phase-1.5-agentic.md).

Absent fields = the Phase 1 java/jvm robot (backwards
compatible); a Phase 2 declaration is rejected while
PHASE2_ROBOTS_ENABLED is off, and only ingestible declarations
are accepted when it is on.
"""
import io
from pathlib import Path
from unittest.mock import patch

import pytest
from flask import Flask
from werkzeug.security import generate_password_hash

from robot_service.api import robot as robot_api
from robot_service.auth_tokens import derive_private_key, issue_token
from robot_service.domain.account import User
from robot_service.domain.repository import Repository
from robot_service.infra.db import db
from robot_service.service.robot import (
    RobotError, parse_runtime_declaration, phase2_robots_enabled)

FIXTURES = Path(__file__).parent.parent.parent / 'fixtures' / 'jars'
SECRET = 'test-secret-at-least-32-characters-long'


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    monkeypatch.delenv('PHASE2_ROBOTS_ENABLED', raising=False)
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = \
        'sqlite:///' + str(tmp_path / 't.db')
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    db.init_app(app)
    app.register_blueprint(robot_api.bp)
    with app.app_context():
        db.create_all()
        user = User(username='player1',
                    password_hash=generate_password_hash('password-123'))
        db.session.add(user)
        db.session.commit()
        token = issue_token(
            {'sub': str(user.id)}, derive_private_key(SECRET), 3600)
    return app.test_client(), {'Authorization': 'Bearer ' + token}


def _upload(test_client, headers, name='Benign', **fields):
    jar = (FIXTURES / 'BenignUtilRobot.jar').read_bytes()
    data = {'name': name, 'ai_built': 'false',
            'file': (io.BytesIO(jar), 'robot.jar')}
    data.update(fields)
    return test_client.post(
        '/robots/', data=data, content_type='multipart/form-data',
        headers=headers)


@patch('robot_service.service.robot.Repository', autospec=Repository)
def test_absent_declaration_defaults_to_java_jvm(
        _mocked_repo, client):
    test_client, headers = client
    resp = _upload(test_client, headers)
    assert resp.status_code == 201, resp.data
    body = resp.get_json()
    assert body['language'] == 'java'
    assert body['runtime'] == 'jvm'
    assert body['protocol_version'] is None
    assert body['active_version']['language'] == 'java'
    assert body['active_version']['runtime'] == 'jvm'
    assert body['active_version']['protocol_version'] is None


@patch('robot_service.service.robot.Repository', autospec=Repository)
def test_explicit_java_jvm_accepted_while_gate_off(
        _mocked_repo, client):
    test_client, headers = client
    resp = _upload(test_client, headers,
                   language='Java', runtime='JVM')
    assert resp.status_code == 201, resp.data
    assert resp.get_json()['language'] == 'java'


@patch('robot_service.service.robot.Repository', autospec=Repository)
@pytest.mark.parametrize('fields', [
    {'language': 'python', 'runtime': 'python',
     'protocol_version': '1.0'},
    {'language': 'python'},
    {'runtime': 'python'},
    {'protocol_version': '1.0'},
])
def test_phase2_declaration_rejected_while_gate_off(
        mocked_repo, client, fields):
    test_client, headers = client
    resp = _upload(test_client, headers, **fields)
    assert resp.status_code == 403, resp.data
    assert resp.get_json()['code'] == 'phase2_robots_disabled'
    mocked_repo.save.assert_not_called()


@patch('robot_service.service.robot.Repository', autospec=Repository)
def test_protocol_declaration_stored_when_gate_on(
        _mocked_repo, client, monkeypatch):
    monkeypatch.setenv('PHASE2_ROBOTS_ENABLED', 'true')
    test_client, headers = client
    resp = _upload(test_client, headers, language='java',
                   runtime='jvm', protocol_version='1.0')
    assert resp.status_code == 201, resp.data
    body = resp.get_json()
    assert body['protocol_version'] == '1.0'
    assert body['active_version']['protocol_version'] == '1.0'


@patch('robot_service.service.robot.Repository', autospec=Repository)
@pytest.mark.parametrize('fields,code', [
    ({'language': 'python', 'runtime': 'python',
      'protocol_version': '1.0'}, 'unsupported_robot_language'),
    ({'runtime': 'python'}, 'unsupported_robot_runtime'),
    ({'protocol_version': '2.0'}, 'unsupported_protocol_version'),
    ({'protocol_version': 'banana'}, 'invalid_robot_runtime'),
    ({'language': 'not a language!'}, 'invalid_robot_runtime'),
])
def test_uningestible_declaration_rejected_when_gate_on(
        mocked_repo, client, monkeypatch, fields, code):
    monkeypatch.setenv('PHASE2_ROBOTS_ENABLED', 'true')
    test_client, headers = client
    resp = _upload(test_client, headers, **fields)
    assert resp.status_code == 400, resp.data
    assert resp.get_json()['code'] == code
    mocked_repo.save.assert_not_called()


@patch('robot_service.service.robot.Repository', autospec=Repository)
def test_version_upload_declaration_gated(
        _mocked_repo, client):
    test_client, headers = client
    resp = _upload(test_client, headers)
    assert resp.status_code == 201, resp.data
    robot_id = resp.get_json()['id']
    jar = (FIXTURES / 'BenignUtilRobot.jar').read_bytes()
    resp = test_client.post(
        f'/robots/{robot_id}/versions',
        data={'activate': 'true', 'language': 'python',
              'file': (io.BytesIO(jar), 'robot.jar')},
        content_type='multipart/form-data', headers=headers)
    assert resp.status_code == 403, resp.data
    assert resp.get_json()['code'] == 'phase2_robots_disabled'


@pytest.mark.parametrize('value,enabled', [
    (None, False), ('', False), ('false', False), ('0', False),
    ('off', False), ('banana', False),
    ('true', True), ('1', True), ('yes', True), ('on', True),
    (' TRUE ', True),
])
def test_gate_parsing_fails_closed(monkeypatch, value, enabled):
    if value is None:
        monkeypatch.delenv('PHASE2_ROBOTS_ENABLED', raising=False)
    else:
        monkeypatch.setenv('PHASE2_ROBOTS_ENABLED', value)
    assert phase2_robots_enabled() is enabled


def test_parse_declaration_defaults_and_normalizes(monkeypatch):
    monkeypatch.delenv('PHASE2_ROBOTS_ENABLED', raising=False)
    assert parse_runtime_declaration({}) == ('java', 'jvm', None)
    assert parse_runtime_declaration(
        {'language': ' Java ', 'runtime': '',
         'protocol_version': ''}) == ('java', 'jvm', None)
    with pytest.raises(RobotError) as excinfo:
        parse_runtime_declaration({'protocol_version': '1'})
    assert excinfo.value.code == 'invalid_robot_runtime'
