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

    def test_author_markdown_owner_only_and_limits(self, client):
        test_client, _ = client
        owner = _player_token(test_client, 'player1')
        other = _player_token(test_client, 'player2')
        robot = _create(test_client, owner).get_json()
        assert robot['author_markdown'] is None
        resp = test_client.patch(
            '/robots/' + robot['id'],
            json={'author_markdown': '# Hi\r\n\nAbout **me**.'},
            headers=_headers(owner))
        assert resp.status_code == 200, resp.data
        assert resp.get_json()['author_markdown'] == '# Hi\n\nAbout **me**.'
        # Public read.
        assert test_client.get('/robots/' + robot['id']).get_json()[
            'author_markdown'].startswith('# Hi')
        # Non-owner and guest cannot edit.
        assert test_client.patch(
            '/robots/' + robot['id'], json={'author_markdown': 'x'},
            headers=_headers(other)).status_code == 403
        assert test_client.patch(
            '/robots/' + robot['id'],
            json={'author_markdown': 'x'}).status_code == 401
        # Type + length validation; blank clears.
        assert test_client.patch(
            '/robots/' + robot['id'], json={'author_markdown': 42},
            headers=_headers(owner)).status_code == 400
        assert test_client.patch(
            '/robots/' + robot['id'],
            json={'author_markdown': 'x' * 20001},
            headers=_headers(owner)).status_code == 400
        resp = test_client.patch(
            '/robots/' + robot['id'], json={'author_markdown': '  '},
            headers=_headers(owner))
        assert resp.get_json()['author_markdown'] is None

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


def _api_key_headers(client, token):
    resp = client.post(
        '/auth/api-keys',
        json={'name': 'ci', 'scopes': ['robots:write']},
        headers=_headers(token))
    assert resp.status_code == 201, resp.data
    return {'X-Api-Key': resp.get_json()['api_key']}


def _upload(client, headers, jar_name='BenignUtilRobot.jar', **fields):
    # API-key creation is AI-built only; session callers may
    # override ai_built='false' for a human-built robot.
    data = {'ai_built': 'true',
            'file': (io.BytesIO(_jar(jar_name)), jar_name)}
    data.update(fields)
    return client.post('/robots/', data=data,
                       content_type='multipart/form-data',
                       headers=headers)


class TestAdminApiKeySessionGate:
    """#147: a leaked admin robots:write key keeps only ordinary
    owner powers; admin robot operations need a session (JWT)."""

    def test_admin_key_cannot_legacy_import_or_assign_owner(
            self, client):
        test_client, sender = client
        player = _player_token(test_client)
        player_id = test_client.get(
            '/auth/me', headers=_headers(player)).get_json()['user']['id']
        admin = _admin_token(test_client)
        key = _api_key_headers(test_client, admin)

        # Legacy waiver for the admin's own robot: denied.
        resp = _upload(test_client, key, 'FileAccessRobot.jar',
                       legacy_import='true')
        assert resp.status_code == 403, resp.data
        # Legacy import assigning another owner: denied.
        resp = _upload(test_client, key, 'FileAccessRobot.jar',
                       legacy_import='true', owner_id=player_id)
        assert resp.status_code == 403, resp.data
        # Owner assignment without the waiver flag: still denied.
        resp = _upload(test_client, key, owner_id=player_id)
        assert resp.status_code == 403, resp.data
        # Scanner rejection details are admin-session-only too.
        resp = _upload(test_client, key, 'NetworkRobot.jar')
        assert resp.status_code == 400, resp.data
        assert b'java/net/Socket' not in resp.data
        assert test_client.get('/robots/').get_json() == []
        sender.send.assert_not_called()

        # Non-admin key behavior is unchanged (generic 400).
        player_key = _api_key_headers(test_client, player)
        resp = _upload(test_client, player_key, 'FileAccessRobot.jar',
                       legacy_import='true')
        assert resp.status_code == 400, resp.data

        # The admin session can still legacy-import for an owner
        # (author_name is required: attribution always clear).
        resp = _upload(test_client, _headers(admin),
                       'FileAccessRobot.jar', ai_built='false',
                       legacy_import='true', owner_id=player_id,
                       author_name='Original Author')
        assert resp.status_code == 201, resp.data
        assert resp.get_json()['owner_id'] == player_id
        assert resp.get_json()['author_name'] == 'Original Author'
        assert resp.get_json()['ai_built'] is False

    def test_admin_key_cannot_mutate_another_users_robot(self, client):
        test_client, _ = client
        robot = _create(test_client, _player_token(test_client)).get_json()
        admin = _admin_token(test_client)
        key = _api_key_headers(test_client, admin)
        path = '/robots/' + robot['id']

        assert test_client.patch(
            path, json={'name': 'Hijack'}, headers=key).status_code == 403
        assert test_client.patch(
            path, json={'ai_built': True}, headers=key).status_code == 403
        assert test_client.post(
            path + '/versions',
            data={'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data',
            headers=key).status_code == 403
        # The legacy waiver does not sneak in via a version upload.
        assert test_client.post(
            path + '/versions',
            data={'legacy_import': 'true',
                  'file': (io.BytesIO(_jar('FileAccessRobot.jar')),
                           'legacy.jar')},
            content_type='multipart/form-data',
            headers=key).status_code == 403
        assert test_client.post(
            path + '/versions/' + robot['active_version_id']
            + '/activate', headers=key).status_code == 403
        assert test_client.delete(path, headers=key).status_code == 403

        body = test_client.get(path).get_json()
        assert body['name'] == robot['name']
        assert body['ai_built'] is False
        assert len(test_client.get(path + '/versions').get_json()) == 1

        # The admin session retains these powers.
        resp = test_client.patch(
            path, json={'name': 'AdminRename', 'ai_built': True},
            headers=_headers(admin))
        assert resp.status_code == 200, resp.data
        assert resp.get_json()['ai_built'] is True

    def test_admin_key_keeps_own_robot_powers_but_not_ai_correction(
            self, client):
        test_client, _ = client
        admin = _admin_token(test_client)
        key = _api_key_headers(test_client, admin)
        # Human-built, so created with the session login (an API
        # key could only create it AI-built).
        resp = _upload(test_client, _headers(admin),
                       ai_built='false')
        assert resp.status_code == 201, resp.data
        path = '/robots/' + resp.get_json()['id']

        resp = test_client.patch(
            path, json={'name': 'Renamed'}, headers=key)
        assert resp.status_code == 200, resp.data
        # ai_built correction is an admin power even on the admin's
        # own robot: session only.
        resp = test_client.patch(
            path, json={'ai_built': True}, headers=key)
        assert resp.status_code == 403, resp.data
        assert test_client.get(path).get_json()['ai_built'] is False
        resp = test_client.patch(
            path, json={'ai_built': True}, headers=_headers(admin))
        assert resp.status_code == 200, resp.data
        assert resp.get_json()['ai_built'] is True
        assert test_client.delete(path, headers=key).status_code == 204

    def test_non_admin_key_own_robot_behavior_unchanged(self, client):
        test_client, _ = client
        player = _player_token(test_client)
        key = _api_key_headers(test_client, player)
        resp = _upload(test_client, key)
        assert resp.status_code == 201, resp.data
        assert resp.get_json()['ai_built'] is True
        path = '/robots/' + resp.get_json()['id']
        resp = test_client.patch(
            path, json={'name': 'Renamed'}, headers=key)
        assert resp.status_code == 200, resp.data
        resp = test_client.patch(
            path, json={'ai_built': True}, headers=key)
        assert resp.status_code == 403, resp.data
        assert test_client.delete(path, headers=key).status_code == 204


class TestApiKeyAiBuiltOnly:
    """Owner rule: CLI/API-key robot creation is AI-made only
    (ai_built=true enforced server-side); human-built robots
    are web/session only, including new-version uploads."""

    def test_api_key_human_declaration_rejected(self, client):
        test_client, sender = client
        player = _player_token(test_client)
        key = _api_key_headers(test_client, player)
        resp = _upload(test_client, key, ai_built='false')
        assert resp.status_code == 403, resp.data
        assert resp.get_json()['code'] == \
            'human_built_requires_session'
        assert test_client.get('/robots/').get_json() == []
        sender.send.assert_not_called()

        # No admin bypass: an admin key is still an API key.
        admin_key = _api_key_headers(
            test_client, _admin_token(test_client))
        resp = _upload(test_client, admin_key, ai_built='false')
        assert resp.status_code == 403, resp.data
        assert resp.get_json()['code'] == \
            'human_built_requires_session'
        assert test_client.get('/robots/').get_json() == []

    def test_api_key_ai_declaration_accepted(self, client):
        test_client, _ = client
        key = _api_key_headers(
            test_client, _player_token(test_client))
        resp = _upload(test_client, key, ai_built='true')
        assert resp.status_code == 201, resp.data
        assert resp.get_json()['ai_built'] is True

    def test_api_key_declaration_still_required(self, client):
        test_client, _ = client
        key = _api_key_headers(
            test_client, _player_token(test_client))
        resp = test_client.post('/robots/', data={
            'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data', headers=key)
        assert resp.status_code == 400, resp.data
        assert b'ai_built' in resp.data
        assert test_client.get('/robots/').get_json() == []

    def test_session_human_declaration_accepted(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        resp = _create(test_client, token, ai_built='false')
        assert resp.status_code == 201, resp.data
        assert resp.get_json()['ai_built'] is False

    def test_api_key_cannot_upload_version_to_human_robot(
            self, client):
        test_client, sender = client
        player = _player_token(test_client)
        key = _api_key_headers(test_client, player)
        human = _create(test_client, player,
                        ai_built='false').get_json()
        path = '/robots/' + human['id'] + '/versions'
        resp = test_client.post(
            path, data={'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data', headers=key)
        assert resp.status_code == 403, resp.data
        assert resp.get_json()['code'] == \
            'human_built_requires_session'
        assert len(test_client.get(path).get_json()) == 1
        assert sender.send.call_count == 1

        # The session login can still upload its new version,
        # and the API key can version an AI-built robot.
        resp = test_client.post(
            path, data={'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data',
            headers=_headers(player))
        assert resp.status_code == 201, resp.data
        ai_robot = _upload(test_client, key, name='AiBot')
        assert ai_robot.status_code == 201, ai_robot.data
        resp = test_client.post(
            '/robots/' + ai_robot.get_json()['id'] + '/versions',
            data={'file': (io.BytesIO(_jar()), 'benign.jar')},
            content_type='multipart/form-data', headers=key)
        assert resp.status_code == 201, resp.data


class TestBatchVersionsAndPagination:
    """#163: batch versions endpoint, SQL filters, pagination."""

    def test_batch_versions_and_filters(self, client):
        test_client, _ = client
        token = _player_token(test_client)
        first = _create(test_client, token, name='First')
        assert first.status_code == 201, first.data
        second = _create(test_client, token, ai_built='true',
                         name='Second')
        assert second.status_code == 201, second.data
        first_id = first.get_json()['id']
        second_id = second.get_json()['id']
        owner_id = first.get_json()['owner_id']

        resp = test_client.get(
            f'/robots/versions?ids={first_id},{second_id},bogus')
        assert resp.status_code == 200, resp.data
        grouped = resp.get_json()
        assert [v['version_label'] for v in grouped[first_id]] == ['1.0']
        assert [v['version_label'] for v in grouped[second_id]] == ['1.0']

        resp = test_client.get(f'/robots/?owner_id={owner_id}')
        assert {r['id'] for r in resp.get_json()} == {first_id, second_id}
        resp = test_client.get('/robots/?owner_id=not-a-uuid')
        assert resp.get_json() == []
        resp = test_client.get('/robots/?ai_built=true')
        assert [r['id'] for r in resp.get_json()] == [second_id]
        resp = test_client.get('/robots/?limit=1&offset=1')
        assert len(resp.get_json()) == 1
        resp = test_client.get('/robots/?limit=nope')
        assert resp.status_code == 400


def _seed_robots(test_client, count, ai_built=False):
    """Insert catalog rows directly (uploading 200+ jars would
    test the scanner, not pagination). All share one created_at
    so the (created_at, id) tie-breaker is what stabilizes pages."""
    from datetime import datetime
    ids = []
    with test_client.application.app_context():
        for index in range(count):
            robot = Robot(
                name=f'Bot{index:03d}', file_name='bot.jar',
                owner_id=None, author_name='Seed',
                ai_built=ai_built,
                created_at=datetime(2026, 1, 1))
            db.session.add(robot)
            db.session.flush()
            ids.append(str(robot.id))
        db.session.commit()
    return ids


class TestBoundedCatalogPagination:
    """Guest catalog reads are bounded: default page 100, max
    200, bare-array shape kept, total in X-Total-Count."""

    def test_default_page_is_bounded_with_total_header(self, client):
        test_client, _ = client
        ids = _seed_robots(test_client, 205)
        resp = test_client.get('/robots/')
        assert resp.status_code == 200, resp.data
        page = resp.get_json()
        assert isinstance(page, list)
        assert len(page) == 100
        assert resp.headers['X-Total-Count'] == '205'
        assert resp.headers['X-Limit'] == '100'
        assert resp.headers['X-Offset'] == '0'
        assert {r['id'] for r in page} <= set(ids)

    def test_limit_clamped_to_max_and_pages_partition(self, client):
        test_client, _ = client
        ids = set(_seed_robots(test_client, 205))
        first = test_client.get('/robots/?limit=10000')
        assert len(first.get_json()) == 200
        assert first.headers['X-Limit'] == '200'
        assert first.headers['X-Total-Count'] == '205'
        rest = test_client.get('/robots/?limit=200&offset=200')
        assert len(rest.get_json()) == 5
        assert rest.headers['X-Offset'] == '200'
        first_ids = {r['id'] for r in first.get_json()}
        rest_ids = {r['id'] for r in rest.get_json()}
        assert not first_ids & rest_ids
        assert first_ids | rest_ids == ids
        # Offset past the end (even absurdly past) is an empty
        # page, not a database error.
        beyond = test_client.get(
            '/robots/?offset=99999999999999999999')
        assert beyond.status_code == 200
        assert beyond.get_json() == []
        assert beyond.headers['X-Total-Count'] == '205'

    def test_total_reflects_filters(self, client):
        test_client, _ = client
        _seed_robots(test_client, 3, ai_built=False)
        _seed_robots(test_client, 2, ai_built=True)
        resp = test_client.get('/robots/?ai_built=true')
        assert len(resp.get_json()) == 2
        assert resp.headers['X-Total-Count'] == '2'
        resp = test_client.get('/robots/?owner_id=not-a-uuid')
        assert resp.get_json() == []
        assert resp.headers['X-Total-Count'] == '0'

    def test_invalid_pagination_params(self, client):
        test_client, _ = client
        assert test_client.get(
            '/robots/?offset=nope').status_code == 400
        # Historical clamps kept: negatives behave as 0.
        resp = test_client.get('/robots/?limit=-5&offset=-5')
        assert resp.status_code == 200
        assert resp.get_json() == []
        assert resp.headers['X-Limit'] == '0'
        assert resp.headers['X-Offset'] == '0'

    def test_batch_id_reads_are_bounded(self, client):
        test_client, _ = client
        from uuid import uuid4
        ids = ','.join(str(uuid4()) for _ in range(201))
        assert test_client.get(
            f'/robots/{ids}').status_code == 400
        assert test_client.get(
            f'/robots/versions?ids={ids}').status_code == 400
        ok_ids = ','.join(str(uuid4()) for _ in range(200))
        assert test_client.get(
            f'/robots/{ok_ids}').status_code == 200
        assert test_client.get(
            f'/robots/versions?ids={ok_ids}').status_code == 200

    def test_versions_pagination(self, client):
        test_client, _ = client
        from robot_service.domain.robot import RobotVersion
        robot_id = _seed_robots(test_client, 1)[0]
        with test_client.application.app_context():
            from uuid import UUID
            for index in range(105):
                db.session.add(RobotVersion(
                    robot_id=UUID(robot_id),
                    version_label=f'1.{index}',
                    classname='Bot', file_name='bot.jar',
                    is_active=index == 104))
            db.session.commit()
        resp = test_client.get(f'/robots/{robot_id}/versions')
        assert resp.status_code == 200, resp.data
        assert len(resp.get_json()) == 100
        assert resp.headers['X-Total-Count'] == '105'
        rest = test_client.get(
            f'/robots/{robot_id}/versions?limit=200&offset=100')
        assert len(rest.get_json()) == 5
        page_ids = {v['id'] for v in resp.get_json()}
        rest_ids = {v['id'] for v in rest.get_json()}
        assert not page_ids & rest_ids
        assert test_client.get(
            f'/robots/{robot_id}/versions?limit=nope'
        ).status_code == 400
