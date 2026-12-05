import base64
import hashlib
import json
import time
from datetime import datetime, timezone
from uuid import uuid4

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey)
from cryptography.hazmat.primitives.serialization import (
    Encoding, PublicFormat)
from flask import Flask

from championship_service.api import championship_api
from championship_service.data.events import ChampionshipEvent
from championship_service.domain import results
from championship_service.infra import robot_client
from championship_service.infra.db import init_db
from championship_service.infra.web import init_web

# Test-only Ed25519 signing key; the service gets only the public
# half via AUTH_VERIFY_PUBLIC_KEY, exactly like production (#94).
_SIGNING_KEY = Ed25519PrivateKey.from_private_bytes(
    hashlib.sha256(b'robocode-test-signing-seed').digest())
PUBLIC_KEY = base64.urlsafe_b64encode(
    _SIGNING_KEY.public_key().public_bytes(
        Encoding.Raw, PublicFormat.Raw)).rstrip(b'=').decode()


@pytest.fixture()
def app(monkeypatch):
    monkeypatch.setenv('CHAMPIONSHIP_DATABASE_URL', 'sqlite:///:memory:')
    monkeypatch.setenv('AUTH_VERIFY_PUBLIC_KEY', PUBLIC_KEY)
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

    header = encode({'alg': 'EdDSA', 'typ': 'JWT'})
    payload = encode({
        'sub': str(user_id or uuid4()),
        'username': 'tester',
        'role': role,
        'exp': int(time.time()) + 3600,
    })
    signature = base64.urlsafe_b64encode(
        _SIGNING_KEY.sign(f'{header}.{payload}'.encode())
    ).rstrip(b'=').decode()
    return f'{header}.{payload}.{signature}'


def _auth(user_id=None, role='player'):
    return {'Authorization': f'Bearer {_token(user_id, role)}'}


def _seed(name='Cup', visibility='private', kind='championship',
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
        kind=kind,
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

    def test_admin_lists_private_ladders_only(self, app, client):
        private_id, _ = _seed()
        # Legacy rows from removed features stay in the DB but are
        # no longer listed.
        public_id, _ = _seed(
            name='Open', visibility='public', kind='championship')
        tournament_id, _ = _seed(name='Cup2', kind='tournament')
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
        assert str(public_id) not in ids
        assert str(tournament_id) not in ids
        assert str(deleted_id) not in ids

        listed = client.get(
            '/championship/admin?include_deleted=true',
            headers=_auth(role='admin')).get_json()
        assert str(deleted_id) in [c['id'] for c in listed]



class TestAdminDelete:

    def test_admin_deletes_private_ladder_idempotently(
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
        championship_id, owner_id = _seed()
        assert client.get(
            f'/championship/{championship_id}/results',
            headers=_auth(owner_id)).status_code == 404


class TestVerifyOnlyTokens:
    """#94: championship-service holds only the public key, so tokens
    signed any other way (legacy HS256 shared secret, wrong Ed25519
    key) are rejected."""

    def test_hs256_token_rejected(self, app, client):
        import hmac as hmac_module

        def encode(data):
            raw = json.dumps(data, separators=(',', ':')).encode()
            return base64.urlsafe_b64encode(raw).rstrip(b'=').decode()

        header = encode({'alg': 'HS256', 'typ': 'JWT'})
        payload = encode({
            'sub': str(uuid4()), 'username': 'tester', 'role': 'admin',
            'exp': int(time.time()) + 3600})
        signature = base64.urlsafe_b64encode(
            hmac_module.new(
                b'test-secret-key-at-least-32-chars-long!!',
                f'{header}.{payload}'.encode(),
                hashlib.sha256).digest()).rstrip(b'=').decode()
        token = f'{header}.{payload}.{signature}'
        assert client.get(
            '/championship/admin',
            headers={'Authorization': f'Bearer {token}'},
        ).status_code == 401

    def test_wrong_ed25519_key_rejected(self, app, client):
        def encode(data):
            raw = json.dumps(data, separators=(',', ':')).encode()
            return base64.urlsafe_b64encode(raw).rstrip(b'=').decode()

        other_key = Ed25519PrivateKey.from_private_bytes(
            hashlib.sha256(b'attacker-key').digest())
        header = encode({'alg': 'EdDSA', 'typ': 'JWT'})
        payload = encode({
            'sub': str(uuid4()), 'username': 'tester', 'role': 'admin',
            'exp': int(time.time()) + 3600})
        signature = base64.urlsafe_b64encode(
            other_key.sign(f'{header}.{payload}'.encode())
        ).rstrip(b'=').decode()
        token = f'{header}.{payload}.{signature}'
        assert client.get(
            '/championship/admin',
            headers={'Authorization': f'Bearer {token}'},
        ).status_code == 401
