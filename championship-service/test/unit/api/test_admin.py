import base64
import hashlib
import hmac
import json
import time
from datetime import datetime, timezone
from uuid import uuid4

import pytest
from flask import Flask

from championship_service.api import championship_api
from championship_service.data.events import ChampionshipEvent
from championship_service.domain import results
from championship_service.infra import robot_client
from championship_service.infra.db import init_db
from championship_service.infra.web import init_web

SECRET = 'test-secret-key-at-least-32-chars-long!!'


@pytest.fixture()
def app(monkeypatch):
    monkeypatch.setenv('CHAMPIONSHIP_DATABASE_URL', 'sqlite:///:memory:')
    monkeypatch.setenv('AUTH_SECRET_KEY', SECRET)
    flask_app = Flask(__name__)
    init_db(flask_app)
    init_web(flask_app)
    with flask_app.app_context():
        yield flask_app


@pytest.fixture()
def client(app):
    return app.test_client()


def _token(user_id=None, role='player'):
    def encode(data):
        raw = json.dumps(data, separators=(',', ':')).encode()
        return base64.urlsafe_b64encode(raw).rstrip(b'=').decode()

    header = encode({'alg': 'HS256', 'typ': 'JWT'})
    payload = encode({
        'sub': str(user_id or uuid4()),
        'username': 'tester',
        'role': role,
        'exp': int(time.time()) + 3600,
    })
    signature = base64.urlsafe_b64encode(
        hmac.new(SECRET.encode(), f'{header}.{payload}'.encode(),
                 hashlib.sha256).digest()
    ).rstrip(b'=').decode()
    return f'{header}.{payload}.{signature}'


def _auth(user_id=None, role='player'):
    return {'Authorization': f'Bearer {_token(user_id, role)}'}


def _seed(name='Cup', visibility='private', kind='tournament',
          owner_id=None):
    championship_id = uuid4()
    owner_id = owner_id or uuid4()
    participant = uuid4()
    entries = [{
        'entry_id': str(uuid4()), 'robot_id': str(uuid4()),
        'version_id': str(uuid4()), 'robot_name': 'Bot',
        'version_label': '1.0', 'owner_id': str(participant),
        'url': 'http://x/Bot.jar',
    }]
    results.record_championship_event(
        ChampionshipEvent(
            id=uuid4(), championship_id=championship_id,
            championship_name=name, robots=[uuid4(), uuid4()],
            created_at=datetime.now(timezone.utc),
            event='ChampionshipCreated',
        ),
        owner_id=str(owner_id), visibility=visibility, entries=entries,
        kind=kind, format='round_robin' if kind == 'tournament' else None,
    )
    return championship_id, owner_id


@pytest.fixture()
def fake_repo(monkeypatch):
    saved = []

    class FakeRepo:
        def save(self, championship):
            saved.append(championship)

        def get(self, championship_id):
            from championship_service.domain.championship import Championship
            championship = Championship(championship_id)
            championship.current_state.status = 'ready'
            return championship

    monkeypatch.setattr(championship_api, '_repo', lambda: FakeRepo())
    return saved


class TestAdminList:

    def test_admin_lists_every_visibility_and_kind(self, app, client):
        private_id, _ = _seed()
        public_id, _ = _seed(
            name='Open', visibility='public', kind='championship')
        deleted_id, _ = _seed(name='Stale')
        results.record_event(ChampionshipEvent.championship_deleted(
            deleted_id))

        assert client.get('/championship/admin').status_code == 401
        assert client.get('/championship/admin',
                          headers=_auth()).status_code == 403

        listed = client.get('/championship/admin',
                            headers=_auth(role='admin')).get_json()
        ids = [c['id'] for c in listed]
        assert str(private_id) in ids
        assert str(public_id) in ids
        assert str(deleted_id) not in ids

        listed = client.get(
            '/championship/admin?include_deleted=true',
            headers=_auth(role='admin')).get_json()
        assert str(deleted_id) in [c['id'] for c in listed]

        listed = client.get('/championship/admin?kind=tournament',
                            headers=_auth(role='admin')).get_json()
        assert [c['id'] for c in listed] == [str(private_id)]


class TestAdminDelete:

    def test_admin_deletes_private_tournament_idempotently(
            self, app, client, fake_repo):
        championship_id, _ = _seed()
        admin = _auth(role='admin')
        assert client.delete(
            f'/championship/{championship_id}',
            headers=_auth()).status_code == 404  # outsider: invisible
        assert client.delete(
            f'/championship/{championship_id}',
            headers=admin).status_code == 204
        assert results.get_championship(
            championship_id)['status'] == 'deleted'
        assert client.delete(
            f'/championship/{championship_id}',
            headers=admin).status_code == 204

    def test_delete_unknown_championship_404(self, app, client, monkeypatch):
        from championship_service.domain.championship import Championship

        class EmptyRepo:
            def get(self, championship_id):
                return Championship(championship_id)  # transient

            def save(self, championship):
                raise AssertionError('must not save')

        monkeypatch.setattr(championship_api, '_repo', lambda: EmptyRepo())
        assert client.delete(
            f'/championship/{uuid4()}',
            headers=_auth(role='admin')).status_code == 404


class TestAccountRecheck:
    """Slice 8: role/active status come from robot-service's DB, not
    token claims, so deactivation takes effect immediately."""

    def test_deactivated_user_token_rejected(self, app, client, monkeypatch):
        def deactivated(token):
            raise robot_client.RobotServiceError(
                'robot-service returned 401', status=401)

        monkeypatch.setattr(robot_client, 'get_current_user', deactivated)
        assert client.get('/championship/mine',
                          headers=_auth()).status_code == 401
        assert client.get('/championship/admin',
                          headers=_auth(role='admin')).status_code == 401

    def test_role_from_db_not_claims(self, app, client, monkeypatch):
        user_id = uuid4()

        def demoted(token):
            return {'id': str(user_id), 'username': 'tester',
                    'role': 'player'}

        monkeypatch.setattr(robot_client, 'get_current_user', demoted)
        # Token claims admin; DB says player.
        assert client.get(
            '/championship/admin',
            headers=_auth(user_id, role='admin')).status_code == 403

    def test_robot_service_outage_fails_writes_closed(
            self, app, client, monkeypatch):
        def unavailable(token):
            raise robot_client.RobotServiceError(
                'robot-service is unavailable')

        monkeypatch.setattr(robot_client, 'get_current_user', unavailable)
        assert client.get('/championship/mine',
                          headers=_auth()).status_code == 503
        # Public reads still work; private view falls back to public.
        championship_id, owner_id = _seed()
        assert client.get('/championship/').status_code == 200
        assert client.get(
            f'/championship/{championship_id}/results',
            headers=_auth(owner_id)).status_code == 404
