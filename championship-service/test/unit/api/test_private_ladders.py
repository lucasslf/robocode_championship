import base64
import hashlib
import json
import threading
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
from championship_service.data.events import (
    BattleEvent, ChampionshipEvent)
from championship_service.domain import results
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
def app(monkeypatch, tmp_path):
    # File-backed like prod: in-memory SQLite is per-connection,
    # so threaded requests would each see a different database.
    monkeypatch.setenv(
        'CHAMPIONSHIP_DATABASE_URL',
        'sqlite:///' + str(tmp_path / 't.db'))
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


def _robot(robot_id, owner_id, name='Bot', allowed=True, versions=None,
           ai=False):
    versions = versions or [{
        'id': str(uuid4()), 'version_label': '1.0',
        'url': f'http://robot-service:8080/_uploads/robots/{name}_1.0.jar',
        'is_active': True,
    }]
    active = next((v for v in versions if v['is_active']), versions[0])
    return {
        'id': str(robot_id), 'name': name, 'owner_id': str(owner_id),
        'ai_built': ai,
        'private_ladder_allowed': allowed,
        'active_version_id': active['id'], 'active_version': active,
        '_versions': versions,
    }


@pytest.fixture()
def fake_stack(monkeypatch):
    """Fake Kafka sender + robot-service; returns (robots, sent)."""
    robots = {}
    sent = []

    class FakeSender:
        def send(self, event):
            sent.append(event)

    monkeypatch.setattr(
        championship_api, 'championship_message_sender', FakeSender())
    monkeypatch.setattr(
        championship_api.robot_client, 'get_robots',
        lambda ids: [robots[i] for i in ids if i in robots])
    monkeypatch.setattr(
        championship_api.robot_client, 'get_versions',
        lambda robot_id: robots[str(robot_id)]['_versions'])
    return robots, sent


def _create_private(client, creator, entries, battles=2):
    return client.post('/championship/', json={
        'name': 'Secret Cup', 'visibility': 'private',
        'battles_per_pairing': battles, 'entries': entries,
    }, headers=_auth(creator))


class TestPrivateLadderCreation:

    def test_create_snapshots_versions_and_participants(
            self, app, client, fake_stack):
        robots, sent = fake_stack
        creator, other = uuid4(), uuid4()
        mine, theirs = uuid4(), uuid4()
        old_version = {
            'id': str(uuid4()), 'version_label': '0.9',
            'url': 'http://robot-service:8080/_uploads/robots/Mine_0.9.jar',
            'is_active': False,
        }
        robots[str(mine)] = _robot(mine, creator, 'Mine', versions=[
            old_version,
            {'id': str(uuid4()), 'version_label': '1.0',
             'url': 'http://x/Mine_1.0.jar', 'is_active': True},
        ])
        robots[str(theirs)] = _robot(theirs, other, 'Theirs', ai=True)

        response = _create_private(client, creator, [
            {'robot_id': str(mine), 'version_id': old_version['id']},
            {'robot_id': str(theirs)},  # resolves to active version
        ])
        assert response.status_code == 200
        championship_id = response.get_json()['id']

        projection = results.get_championship(championship_id)
        assert projection['visibility'] == 'private'
        assert projection['owner_id'] == str(creator)
        assert projection['battles_per_pairing'] == 2
        assert set(projection['participant_owner_ids']) == {
            str(creator), str(other)}
        entries = {e['robot_id']: e for e in projection['entries']}
        assert entries[str(mine)]['version_label'] == '0.9'
        assert entries[str(theirs)]['version_label'] == '1.0'
        # Declaration snapshot for mixed-surface AI markers.
        assert entries[str(mine)]['ai_built'] is False
        assert entries[str(theirs)]['ai_built'] is True
        # Event carries the snapshot for replay/handler.
        event = sent[-1]
        assert event.visibility == 'private'
        assert event.battles_per_pairing == 2
        assert len(event.entries) == 2

    def test_other_robot_without_permission_forbidden(
            self, app, client, fake_stack):
        robots, _ = fake_stack
        creator, other = uuid4(), uuid4()
        mine, theirs = uuid4(), uuid4()
        robots[str(mine)] = _robot(mine, creator, 'Mine')
        robots[str(theirs)] = _robot(theirs, other, 'Theirs', allowed=False)

        response = _create_private(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(theirs)},
        ])
        assert response.status_code == 403

    def test_unknown_robot_and_version_rejected(
            self, app, client, fake_stack):
        robots, _ = fake_stack
        creator = uuid4()
        mine = uuid4()
        robots[str(mine)] = _robot(mine, creator, 'Mine')

        response = _create_private(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(uuid4())},
        ])
        assert response.status_code == 400

        response = _create_private(client, creator, [
            {'robot_id': str(mine), 'version_id': str(uuid4())},
            {'robot_id': str(mine)},
        ])
        assert response.status_code == 400

    def test_duplicate_entry_and_bad_battles_rejected(
            self, app, client, fake_stack):
        robots, _ = fake_stack
        creator = uuid4()
        mine, other_robot = uuid4(), uuid4()
        robots[str(mine)] = _robot(mine, creator, 'Mine')
        robots[str(other_robot)] = _robot(other_robot, creator, 'Other')

        response = _create_private(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(mine)},
        ])
        assert response.status_code == 400

        response = _create_private(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(other_robot)},
        ], battles=0)
        assert response.status_code == 400

        response = _create_private(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(other_robot)},
        ], battles=11)
        assert response.status_code == 400


class TestPrivateVisibility:

    def _seed(self, client, fake_stack):
        robots, _ = fake_stack
        creator, participant, outsider = uuid4(), uuid4(), uuid4()
        mine, theirs = uuid4(), uuid4()
        robots[str(mine)] = _robot(mine, creator, 'Mine')
        robots[str(theirs)] = _robot(theirs, participant, 'Theirs')
        response = _create_private(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(theirs)},
        ], battles=1)
        assert response.status_code == 200
        return response.get_json()['id'], creator, participant, outsider

    def test_only_participants_can_see(self, app, client, fake_stack):
        championship_id, creator, participant, outsider = self._seed(
            client, fake_stack)

        for headers in (None, _auth(outsider)):
            for path in (f'/championship/{championship_id}',
                         f'/championship/{championship_id}/results',
                         f'/championship/{championship_id}/standings'):
                assert client.get(path, headers=headers).status_code == 404

        for user in (creator, participant):
            response = client.get(
                f'/championship/{championship_id}/results',
                headers=_auth(user))
            assert response.status_code == 200
            assert response.get_json()['championship']['name'] == 'Secret Cup'

        # Admin janitor access.
        assert client.get(
            f'/championship/{championship_id}/results',
            headers=_auth(outsider, role='admin')).status_code == 200

    def test_in_mine_only(self, app, client, fake_stack):
        championship_id, creator, participant, outsider = self._seed(
            client, fake_stack)

        # No public list endpoint anymore.
        assert client.get('/championship/').status_code == 405

        for user in (creator, participant):
            mine = client.get('/championship/mine',
                              headers=_auth(user)).get_json()
            assert championship_id in [c['id'] for c in mine]
        mine = client.get('/championship/mine',
                          headers=_auth(outsider)).get_json()
        assert championship_id not in [c['id'] for c in mine]
        assert client.get('/championship/mine').status_code == 401

    def test_battle_result_hidden_from_outsiders(
            self, app, client, fake_stack):
        championship_id, creator, participant, outsider = self._seed(
            client, fake_stack)
        projection = results.get_championship(championship_id)
        entry_1, entry_2 = [e['entry_id'] for e in projection['entries']]
        battle_id = uuid4()
        results.record_event(BattleEvent(
            id=uuid4(), battle_id=battle_id,
            championship_id=championship_id,
            robot_1=entry_1, robot_2=entry_2,
            battle_result_robot_1={'robot_name': 'Mine', 'score': '10'},
            battle_result_robot_2={'robot_name': 'Theirs', 'score': '5'},
            created_at=datetime.now(timezone.utc), event='BattleFinished',
        ))

        assert client.get(f'/battle/{battle_id}').status_code == 404
        assert client.get(
            f'/battle/{battle_id}',
            headers=_auth(outsider)).status_code == 404
        assert client.get(
            f'/battle/{battle_id}',
            headers=_auth(participant)).status_code == 200
        # Battles-per-pairing is 1 here, so the ladder is finished and
        # standings are keyed by entry with version metadata.
        payload = client.get(
            f'/championship/{championship_id}/results',
            headers=_auth(creator)).get_json()
        assert payload['championship']['status'] == 'finished'
        assert payload['standings'][0]['robot_name'] == 'Mine'
        assert payload['standings'][0]['version_label'] == '1.0'


class TestFiniteBattles:

    def test_finished_only_after_all_pairing_battles(self, app):
        creator = uuid4()
        championship_id = uuid4()
        entry_1, entry_2 = str(uuid4()), str(uuid4())
        from championship_service.data.events import ChampionshipEvent
        results.record_championship_event(
            ChampionshipEvent.championship_created(
                championship_id, 'Finite', [uuid4(), uuid4()],
                entries=[
                    {'entry_id': entry_1, 'robot_id': str(uuid4()),
                     'owner_id': str(creator)},
                    {'entry_id': entry_2, 'robot_id': str(uuid4()),
                     'owner_id': str(creator)},
                ],
                battles_per_pairing=2, visibility='private',
                owner_id=creator,
            ))

        def finished():
            return BattleEvent(
                id=uuid4(), battle_id=uuid4(),
                championship_id=championship_id,
                robot_1=entry_1, robot_2=entry_2,
                battle_result_robot_1={'robot_name': 'A', 'score': '10'},
                battle_result_robot_2={'robot_name': 'B', 'score': '5'},
                created_at=datetime.now(timezone.utc),
                event='BattleFinished',
            )

        results.record_event(finished())
        assert results.get_championship(championship_id)['status'] != 'finished'
        results.record_event(finished())
        assert results.get_championship(championship_id)['status'] == 'finished'


class TestPrivateLadderQuotas:
    """Security review #4/#6: total-battle cap, per-user active
    ladder quota, creation rate limit, standings cache."""

    def _two_robots(self, robots, creator):
        mine, other_robot = uuid4(), uuid4()
        robots[str(mine)] = _robot(mine, creator, 'Mine')
        robots[str(other_robot)] = _robot(other_robot, creator, 'Other')
        return [{'robot_id': str(mine)},
                {'robot_id': str(other_robot)}]

    def test_total_battles_cap(self, app, client, fake_stack,
                               monkeypatch):
        monkeypatch.setenv('PRIVATE_LADDER_MAX_BATTLES', '1')
        robots, _ = fake_stack
        creator = uuid4()
        entries = self._two_robots(robots, creator)
        # 2 entries x 2 battles/pairing = 2 battles > cap of 1.
        response = _create_private(client, creator, entries, battles=2)
        assert response.status_code == 400
        assert b'battle limit' in response.data

    def test_active_ladders_per_user_quota(
            self, app, client, fake_stack, monkeypatch):
        monkeypatch.setenv('MAX_ACTIVE_PRIVATE_LADDERS_PER_USER', '1')
        robots, _ = fake_stack
        creator = uuid4()
        entries = self._two_robots(robots, creator)
        assert _create_private(
            client, creator, entries).status_code == 200
        response = _create_private(client, creator, entries)
        assert response.status_code == 400
        assert b'quota' in response.data

    def _concurrently(self, app, fn, count=2):
        barrier = threading.Barrier(count)
        responses = [None] * count
        errors = []

        def run(index):
            try:
                barrier.wait(timeout=10)
                responses[index] = fn(app.test_client(), index)
            except Exception as error:
                errors.append(error)

        threads = [threading.Thread(target=run, args=(i,))
                   for i in range(count)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(timeout=30)
        assert not errors, errors
        return responses

    def test_concurrent_create_cannot_both_pass_quota(
            self, app, client, fake_stack, monkeypatch):
        monkeypatch.setenv('MAX_ACTIVE_PRIVATE_LADDERS_PER_USER', '1')
        robots, _ = fake_stack
        creator = uuid4()
        entries = self._two_robots(robots, creator)
        responses = self._concurrently(
            app, lambda c, i: _create_private(c, creator, entries))
        assert sorted(r.status_code for r in responses) == [200, 400]

    def test_create_send_failure_frees_quota(
            self, app, client, fake_stack, monkeypatch):
        monkeypatch.setenv('MAX_ACTIVE_PRIVATE_LADDERS_PER_USER', '1')
        robots, sent = fake_stack
        creator = uuid4()
        entries = self._two_robots(robots, creator)

        class FailingSender:
            def send(self, event):
                raise RuntimeError('kafka down')

        monkeypatch.setattr(
            championship_api, 'championship_message_sender',
            FailingSender())
        assert _create_private(
            client, creator, entries).status_code == 500

        class WorkingSender:
            def send(self, event):
                sent.append(event)

        monkeypatch.setattr(
            championship_api, 'championship_message_sender',
            WorkingSender())
        # The failed create left no projection consuming quota.
        assert _create_private(
            client, creator, entries).status_code == 200

    def test_creation_rate_limit(self, app, client, fake_stack,
                                 monkeypatch):
        monkeypatch.setenv(
            'PRIVATE_LADDER_CREATE_RATE_LIMIT_PER_HOUR', '1')
        robots, _ = fake_stack
        creator = uuid4()
        entries = self._two_robots(robots, creator)
        assert _create_private(
            client, creator, entries).status_code == 200
        response = _create_private(client, creator, entries)
        assert response.status_code == 429
        assert response.headers.get('Retry-After')

    def _ready_ladder(self, client, creator, robots, saved):
        entries = self._two_robots(robots, creator)
        response = _create_private(client, creator, entries, battles=2)
        assert response.status_code == 200
        championship_id = response.get_json()['id']
        # Validation normally arrives from robot-service; start is
        # projection-driven (#157), so record it on the projection.
        results.record_event(ChampionshipEvent.decode({
            'id': str(uuid4()),
            'championship_id': str(championship_id),
            'created_at': datetime.now(timezone.utc).isoformat(),
            'event': 'ChampionshipValidated',
        }))
        return championship_id

    def test_start_within_compute_budgets(
            self, app, client, fake_stack):
        robots, saved = fake_stack
        creator = uuid4()
        championship_id = self._ready_ladder(
            client, creator, robots, saved)
        response = client.post(
            f'/championship/{championship_id}/start',
            headers=_auth(creator))
        assert response.status_code == 200

    def test_start_rejected_over_daily_round_budget(
            self, app, client, fake_stack, monkeypatch):
        # 2 battles x 50 rounds = 100 battle-rounds > budget of 50.
        monkeypatch.setenv(
            'PRIVATE_LADDER_DAILY_ROUND_BUDGET_PER_USER', '50')
        robots, saved = fake_stack
        creator = uuid4()
        championship_id = self._ready_ladder(
            client, creator, robots, saved)
        response = client.post(
            f'/championship/{championship_id}/start',
            headers=_auth(creator))
        assert response.status_code == 429
        assert b'budget' in response.data

    def test_start_rejected_when_global_pending_full(
            self, app, client, fake_stack, monkeypatch):
        monkeypatch.setenv('PRIVATE_LADDER_MAX_PENDING_GLOBAL', '1')
        robots, saved = fake_stack
        creator = uuid4()
        championship_id = self._ready_ladder(
            client, creator, robots, saved)
        response = client.post(
            f'/championship/{championship_id}/start',
            headers=_auth(creator))
        assert response.status_code == 429
        assert b'queue is full' in response.data

    def test_concurrent_starts_cannot_both_pass_daily_budget(
            self, app, client, fake_stack, monkeypatch):
        # Each ladder: 2 battles x 50 rounds = 100; budget fits one.
        monkeypatch.setenv(
            'PRIVATE_LADDER_DAILY_ROUND_BUDGET_PER_USER', '100')
        robots, saved = fake_stack
        creator = uuid4()
        first = self._ready_ladder(client, creator, robots, saved)
        second = self._ready_ladder(client, creator, robots, saved)
        ids = [first, second]
        responses = self._concurrently(
            app,
            lambda c, i: c.post(
                f'/championship/{ids[i]}/start',
                headers=_auth(creator)))
        assert sorted(r.status_code for r in responses) == [200, 429]
        # Only the winning ladder's battles were reserved.
        pending = results.BattleResultRecord.query.filter_by(
            status='pending').count()
        assert pending == 2

    def test_concurrent_double_start_same_ladder(
            self, app, client, fake_stack):
        robots, saved = fake_stack
        creator = uuid4()
        championship_id = self._ready_ladder(
            client, creator, robots, saved)
        responses = self._concurrently(
            app,
            lambda c, i: c.post(
                f'/championship/{championship_id}/start',
                headers=_auth(creator)))
        assert sorted(r.status_code for r in responses) == [200, 409]
        started = [e for e in saved
                   if e.event == 'ChampionshipStarted']
        assert len(started) == 1

    def test_start_send_failure_releases_reservation(
            self, app, client, fake_stack, monkeypatch):
        robots, saved = fake_stack
        creator = uuid4()
        championship_id = self._ready_ladder(
            client, creator, robots, saved)

        class FailingSender:
            def send(self, event):
                raise RuntimeError('kafka down')

        monkeypatch.setattr(
            championship_api, 'championship_message_sender',
            FailingSender())
        assert client.post(
            f'/championship/{championship_id}/start',
            headers=_auth(creator)).status_code == 500
        assert results.get_championship(
            championship_id)['status'] == 'ready'
        assert results.BattleResultRecord.query.filter_by(
            championship_id=str(championship_id)).count() == 0

        class WorkingSender:
            def send(self, event):
                saved.append(event)

        monkeypatch.setattr(
            championship_api, 'championship_message_sender',
            WorkingSender())
        assert client.post(
            f'/championship/{championship_id}/start',
            headers=_auth(creator)).status_code == 200
        assert results.BattleResultRecord.query.filter_by(
            championship_id=str(championship_id),
            status='pending').count() == 2

    def test_standings_cached_with_cache_control(
            self, app, client, monkeypatch):
        from championship_service.api import public_ladders_api
        calls = {'count': 0}

        def fake_all_standings():
            calls['count'] += 1
            return {'ladders': []}

        monkeypatch.setattr(
            public_ladders_api.public_ladders, 'try_sync_memberships',
            lambda: None)
        monkeypatch.setattr(
            public_ladders_api.public_ladders, 'all_standings',
            fake_all_standings)
        first = client.get('/public-ladders/')
        second = client.get('/public-ladders/')
        assert first.status_code == second.status_code == 200
        assert calls['count'] == 1
        assert 'max-age=' in first.headers.get('Cache-Control', '')
