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

from championship_service.data.events import BattleEvent, ChampionshipEvent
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


def _token(role='player', user_id=None):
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


def _finished(championship_id, robot_1, robot_2, score_1, score_2,
              battle_id=None):
    return BattleEvent(
        id=uuid4(),
        battle_id=battle_id or uuid4(),
        championship_id=championship_id,
        robot_1=robot_1,
        robot_2=robot_2,
        battle_result_robot_1={
            'robot_name': 'BotA', 'score': str(score_1),
        },
        battle_result_robot_2={
            'robot_name': 'BotB', 'score': str(score_2),
        },
        created_at=datetime.now(timezone.utc),
        event='BattleFinished',
    )


OWNER_ID = uuid4()


def _seed_championship(robots):
    championship_id = uuid4()
    results.record_championship_event(
        ChampionshipEvent.championship_created(
            championship_id, 'Test Cup', robots
        ),
        owner_id=str(OWNER_ID), visibility='private',
    )
    return championship_id


class TestProjection:

    def test_battle_finished_persisted_and_queryable(self, app):
        robot_1, robot_2 = uuid4(), uuid4()
        championship_id = _seed_championship([robot_1, robot_2])
        event = _finished(championship_id, robot_1, robot_2, 600, 400)

        results.record_event(event)

        record = results.get_battle_result(event.battle_id)
        assert record['status'] == 'finished'
        assert record['score_1'] == 600
        assert record['score_2'] == 400
        assert record['robot_1_name'] == 'BotA'
        # All pairings done -> championship finished.
        assert results.get_championship(championship_id)['status'] == 'finished'

    def test_deleted_is_terminal(self, app):
        # Janitor delete must survive replayed/late events: a
        # Started or Finished after Deleted used to resurrect the
        # ladder (deleted and finished shared a status rank).
        robot_1, robot_2 = uuid4(), uuid4()
        championship_id = _seed_championship([robot_1, robot_2])
        results.record_event(
            ChampionshipEvent.championship_deleted(championship_id))
        results.record_event(ChampionshipEvent.championship_started(
            championship_id, [robot_1, robot_2]))
        results.record_event(_finished(
            championship_id, robot_1, robot_2, 600, 400))
        assert results.get_championship(
            championship_id)['status'] == 'deleted'
        assert results.list_all_championships() == []

    def test_redelivered_battle_finished_is_idempotent(self, app):
        robot_1, robot_2 = uuid4(), uuid4()
        championship_id = _seed_championship([robot_1, robot_2])
        event = _finished(championship_id, robot_1, robot_2, 600, 400)

        results.record_event(event)
        results.record_event(event)

        payload = results.championship_results(championship_id)
        assert len(payload['battles']) == 1
        assert payload['standings'][0]['battles'] == 1

    def test_battle_created_is_pending_until_finished(self, app):
        robot_1, robot_2 = uuid4(), uuid4()
        championship_id = _seed_championship([robot_1, robot_2])
        created = BattleEvent.battle_created(championship_id, robot_1, robot_2)

        results.record_event(created)
        assert results.get_battle_result(created.battle_id)['status'] == 'pending'

        results.record_event(_finished(
            championship_id, robot_1, robot_2, 10, 5,
            battle_id=created.battle_id,
        ))
        record = results.get_battle_result(created.battle_id)
        assert record['status'] == 'finished'
        assert record['score_1'] == 10

    def test_unknown_championship_results_none(self, app):
        assert results.championship_results(uuid4()) is None


class TestStandings:

    def test_aps_is_average_percent_per_opponent(self, app):
        a, b, c = uuid4(), uuid4(), uuid4()
        championship_id = _seed_championship([a, b, c])
        # A beats B 75-25 (75%), loses to C 25-75 (25%) -> APS 50.
        # B vs C 50-50 -> B: 25 vs A, 50 vs C -> 37.5. C: 62.5.
        results.record_event(_finished(championship_id, a, b, 75, 25))
        results.record_event(_finished(championship_id, a, c, 25, 75))
        results.record_event(_finished(championship_id, b, c, 50, 50))

        standings = results.championship_results(championship_id)['standings']
        by_robot = {row['robot_id']: row for row in standings}
        assert by_robot[str(a)]['aps'] == 50.0
        assert by_robot[str(b)]['aps'] == 37.5
        assert by_robot[str(c)]['aps'] == 62.5
        assert standings[0]['robot_id'] == str(c)
        assert standings[0]['rank'] == 1
        assert by_robot[str(a)]['pairings'] == 2
        assert by_robot[str(a)]['battles'] == 2
        assert by_robot[str(a)]['total_score'] == 100

    def test_standings_and_battles_carry_ai_built_snapshot(self, app):
        # Mixed private-ladder surfaces dot AI-built robots from
        # the entry snapshot; unknown stays None.
        creator = uuid4()
        entry_1, entry_2 = str(uuid4()), str(uuid4())
        championship_id = uuid4()
        results.record_championship_event(
            ChampionshipEvent.championship_created(
                championship_id, 'Mixed', [uuid4(), uuid4()]),
            owner_id=str(creator), visibility='private',
            entries=[
                {'entry_id': entry_1, 'robot_id': str(uuid4()),
                 'owner_id': str(creator), 'ai_built': True},
                {'entry_id': entry_2, 'robot_id': str(uuid4()),
                 'owner_id': str(creator), 'ai_built': False},
            ])
        results.record_event(
            _finished(championship_id, entry_1, entry_2, 600, 400))
        payload = results.championship_results(championship_id)
        by_entry = {row['robot_id']: row
                    for row in payload['standings']}
        assert by_entry[entry_1]['ai_built'] is True
        assert by_entry[entry_2]['ai_built'] is False
        battle = payload['battles'][0]
        assert battle['robot_1_ai_built'] is True
        assert battle['robot_2_ai_built'] is False

    def test_robot_without_battles_ranks_last_with_no_aps(self, app):
        a, b, c = uuid4(), uuid4(), uuid4()
        championship_id = _seed_championship([a, b, c])
        results.record_event(_finished(championship_id, a, b, 60, 40))

        standings = results.championship_results(championship_id)['standings']
        assert standings[-1]['robot_id'] == str(c)
        assert standings[-1]['aps'] is None
        assert standings[-1]['battles'] == 0


class TestResultsApi:

    def test_list_results_standings_and_battle(self, app, client):
        robot_1, robot_2 = uuid4(), uuid4()
        championship_id = _seed_championship([robot_1, robot_2])
        event = _finished(championship_id, robot_1, robot_2, 600, 400)
        results.record_event(event)

        auth = {'Authorization': f'Bearer {_token(user_id=OWNER_ID)}'}
        listing = client.get('/championship/mine', headers=auth)
        assert listing.status_code == 200
        assert [c['id'] for c in listing.get_json()] == [str(championship_id)]
        # Guests cannot see the private ladder.
        assert client.get(
            f'/championship/{championship_id}/results').status_code == 404

        payload = client.get(f'/championship/{championship_id}/results',
                             headers=auth)
        assert payload.status_code == 200
        body = payload.get_json()
        assert body['championship']['name'] == 'Test Cup'
        assert len(body['battles']) == 1
        assert body['standings'][0]['aps'] == 60.0

        standings = client.get(f'/championship/{championship_id}/standings',
                               headers=auth)
        assert standings.status_code == 200
        assert standings.get_json()[0]['robot_id'] == str(robot_1)

        for path in (f'/championship/battles/{event.battle_id}',
                     f'/battle/{event.battle_id}'):
            battle = client.get(path, headers=auth)
            assert battle.status_code == 200
            assert battle.get_json()['score_2'] == 400

    def test_capture_access_private_ladder_owners_only(
            self, app, client):
        # Issue #153: capture is each robot owner's (admins both);
        # the opponent and a non-owning ladder creator get none.
        creator, owner_a, owner_b = uuid4(), uuid4(), uuid4()
        entry_1, entry_2 = uuid4(), uuid4()
        championship_id = uuid4()
        results.record_championship_event(
            ChampionshipEvent.championship_created(
                championship_id, 'Cup', [entry_1, entry_2]),
            owner_id=str(creator), visibility='private',
            entries=[
                {'entry_id': str(entry_1), 'robot_id': str(uuid4()),
                 'owner_id': str(owner_a), 'ai_built': True},
                {'entry_id': str(entry_2), 'robot_id': str(uuid4()),
                 'owner_id': str(owner_b), 'ai_built': False},
            ])
        event = _finished(championship_id, entry_1, entry_2, 600, 400)
        results.record_event(event)
        path = f'/championship/battles/{event.battle_id}'

        def access(user_id, role='player'):
            response = client.get(path, headers={
                'Authorization': f'Bearer {_token(role, user_id)}'})
            assert response.status_code == 200
            return response.get_json()['capture_access']

        assert access(owner_a) == {'robot_1': True, 'robot_2': False}
        assert access(owner_b) == {'robot_1': False, 'robot_2': True}
        assert access(creator) == {'robot_1': False, 'robot_2': False}
        assert access(uuid4(), role='admin') == {
            'robot_1': True, 'robot_2': True}
        assert client.get(path).status_code == 404
        # Entry snapshot also tags the AI-built side.
        body = client.get(path, headers={
            'Authorization': f'Bearer {_token(user_id=owner_a)}'}
        ).get_json()
        assert body['robot_1_ai_built'] is True
        assert body['robot_2_ai_built'] is False

    def test_capture_access_public_battle_guest_and_owner(
            self, app, client):
        from championship_service.domain import public_ladders
        from championship_service.infra.db import db

        owner_a, owner_b = uuid4(), uuid4()
        robot_1, robot_2 = uuid4(), uuid4()
        for robot_id, owner, ai in ((robot_1, owner_a, True),
                                    (robot_2, owner_b, False)):
            db.session.add(public_ladders.PublicLadderEntry(
                ladder='mega', robot_id=str(robot_id),
                owner_id=str(owner), ai_built=ai))
        db.session.commit()
        event = _finished(uuid4(), robot_1, robot_2, 600, 400)
        results.record_event(event)
        path = f'/championship/battles/{event.battle_id}'

        guest = client.get(path)
        assert guest.status_code == 200
        assert guest.get_json()['capture_access'] == {
            'robot_1': False, 'robot_2': False}
        # Membership snapshot tags the AI-built side for guests.
        assert guest.get_json()['robot_1_ai_built'] is True
        assert guest.get_json()['robot_2_ai_built'] is False
        mine = client.get(path, headers={
            'Authorization': f'Bearer {_token(user_id=owner_a)}'})
        assert mine.get_json()['capture_access'] == {
            'robot_1': True, 'robot_2': False}
        stranger = client.get(path, headers={
            'Authorization': f'Bearer {_token(user_id=uuid4())}'})
        assert stranger.get_json()['capture_access'] == {
            'robot_1': False, 'robot_2': False}

    def test_capture_access_legacy_falls_back_to_live_ownership(
            self, app, client, monkeypatch):
        from championship_service.api import championship_api

        owner_a = uuid4()
        robot_1, robot_2 = uuid4(), uuid4()
        monkeypatch.setattr(
            championship_api.robot_client, 'get_robots',
            lambda robot_ids: [
                {'id': str(robot_1), 'owner_id': str(owner_a)},
                {'id': str(robot_2), 'owner_id': str(uuid4())},
            ])
        event = _finished(uuid4(), robot_1, robot_2, 600, 400)
        results.record_event(event)
        response = client.get(
            f'/championship/battles/{event.battle_id}',
            headers={
                'Authorization': f'Bearer {_token(user_id=owner_a)}'})
        assert response.get_json()['capture_access'] == {
            'robot_1': True, 'robot_2': False}

    def test_missing_championship_and_battle_404(self, app, client):
        assert client.get(f'/championship/{uuid4()}/results').status_code == 404
        assert client.get(f'/championship/{uuid4()}/standings').status_code == 404
        assert client.get(f'/battle/{uuid4()}').status_code == 404

    def test_writes_require_auth(self, app, client):
        response = client.post('/championship/', json={
            'name': 'Nope', 'robots': [str(uuid4()), str(uuid4())],
        })
        assert response.status_code == 401

        response = client.post(
            f'/championship/{uuid4()}/start',
            headers={'Authorization': 'Bearer not-a-token'},
        )
        assert response.status_code == 401

    def test_create_with_token_projects_championship(
            self, app, client, monkeypatch):
        from championship_service.api import championship_api

        class FakeSender:
            def send(self, event):
                self.sent = event

        monkeypatch.setattr(
            championship_api, 'championship_message_sender', FakeSender())
        robot_1, robot_2 = uuid4(), uuid4()
        owner = uuid4()

        def fake_get_robots(robot_ids):
            return [{
                'id': robot_id, 'name': 'Bot', 'owner_id': str(owner),
                'private_ladder_allowed': True,
                'active_version_id': str(uuid4()),
                'active_version': {
                    'id': str(uuid4()), 'version_label': '1.0',
                    'url': 'http://x/Bot.jar', 'jar_sha256': None,
                },
            } for robot_id in robot_ids]

        monkeypatch.setattr(
            championship_api.robot_client, 'get_robots', fake_get_robots)
        response = client.post(
            '/championship/',
            json={'name': 'Cup', 'robots': [str(robot_1), str(robot_2)]},
            headers={'Authorization': f'Bearer {_token(user_id=owner)}'},
        )
        assert response.status_code == 200
        championship_id = response.get_json()['id']
        projection = results.get_championship(championship_id)
        assert projection['name'] == 'Cup'
        assert projection['visibility'] == 'private'
        assert projection['owner_id'] is not None

    def test_invalid_visibility_rejected(
            self, app, client, monkeypatch):
        from championship_service.api import championship_api

        monkeypatch.setattr(
            championship_api, 'championship_message_sender', object()
        )
        response = client.post(
            '/championship/',
            json={
                'name': 'Secret',
                'robots': [str(uuid4()), str(uuid4())],
                'visibility': 'secret',
            },
            headers={'Authorization': f'Bearer {_token()}'},
        )
        assert response.status_code == 400


def test_projection_insert_race_retries_and_keeps_status(app, monkeypatch):
    """API handler + Kafka listener project ChampionshipCreated at
    once; the loser hit UNIQUE constraint and 400'd the create
    (recurring smoke flake). Retry must succeed and a replayed
    Created must not downgrade ready back to pending."""
    from sqlalchemy.exc import IntegrityError

    from championship_service.infra.db import db

    championship_id = uuid4()
    robots = [uuid4(), uuid4()]
    created = ChampionshipEvent.championship_created(
        championship_id, 'Race Cup', robots)
    results.record_championship_event(created)
    validated = ChampionshipEvent(
        id=uuid4(), championship_id=championship_id,
        championship_name=None, robots=None,
        created_at=datetime.now(timezone.utc),
        event='ChampionshipValidated')
    results.record_championship_event(validated)

    real_commit = db.session.commit
    calls = {'n': 0}

    def flaky_commit():
        calls['n'] += 1
        if calls['n'] == 1:
            raise IntegrityError('INSERT', {}, Exception('UNIQUE'))
        return real_commit()

    monkeypatch.setattr(db.session, 'commit', flaky_commit)
    projection = results.record_championship_event(created)
    assert projection.status == 'ready'


class TestBattleProgressSnapshot:
    def _record(self, status, created_minutes_ago,
                finished_minutes_ago=None):
        from datetime import timedelta
        from championship_service.domain.common import utcnow
        from championship_service.infra.db import db
        now = utcnow()
        record = results.BattleResultRecord(
            battle_id=str(uuid4()),
            championship_id=str(uuid4()),
            robot_1=str(uuid4()), robot_2=str(uuid4()),
            status=status,
            created_at=now - timedelta(minutes=created_minutes_ago),
            finished_at=(now - timedelta(
                minutes=finished_minutes_ago)
                if finished_minutes_ago is not None else None),
        )
        db.session.add(record)
        db.session.commit()
        return record

    def test_no_pending_is_ok(self, app):
        self._record('finished', 120, finished_minutes_ago=90)
        snapshot = results.battle_progress_snapshot()
        assert snapshot['status'] == 'ok'
        assert snapshot['pending'] == 0

    def test_aging_pending_without_finishes_is_stall(self, app):
        self._record('finished', 120, finished_minutes_ago=90)
        self._record('pending', 30)
        snapshot = results.battle_progress_snapshot()
        assert snapshot['status'] == 'stall'
        assert snapshot['pending'] == 1
        assert snapshot['oldest_pending_minutes'] >= 29

    def test_draining_queue_is_not_stall(self, app):
        self._record('finished', 10, finished_minutes_ago=2)
        self._record('pending', 30)
        snapshot = results.battle_progress_snapshot()
        assert snapshot['status'] == 'ok'

    def test_fresh_pending_is_not_stall(self, app):
        self._record('pending', 5)
        snapshot = results.battle_progress_snapshot()
        assert snapshot['status'] == 'ok'
