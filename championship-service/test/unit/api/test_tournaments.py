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
from championship_service.data.events import BattleEvent, ChampionshipEvent
from championship_service.domain import results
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


def _robot(robot_id, owner_id, name='Bot', allowed=True):
    version = {
        'id': str(uuid4()), 'version_label': '1.0',
        'url': f'http://robot-service:8080/_uploads/robots/{name}_1.0.jar',
        'is_active': True,
    }
    return {
        'id': str(robot_id), 'name': name, 'owner_id': str(owner_id),
        'private_ladder_allowed': allowed,
        'active_version_id': version['id'], 'active_version': version,
        '_versions': [version],
    }


@pytest.fixture()
def fake_stack(monkeypatch):
    robots = {}
    saved = []

    class FakeRepo:
        def save(self, championship):
            saved.append(championship)

        def get(self, championship_id):
            return saved[-1] if saved else None

    monkeypatch.setattr(championship_api, '_repo', lambda: FakeRepo())
    monkeypatch.setattr(
        championship_api.robot_client, 'get_robots',
        lambda ids: [robots[i] for i in ids if i in robots])
    monkeypatch.setattr(
        championship_api.robot_client, 'get_versions',
        lambda robot_id: robots[str(robot_id)]['_versions'])
    return robots, saved


def _seed_robots(fake_stack, creator, other=None, allowed=True):
    robots, _ = fake_stack
    mine, theirs = uuid4(), uuid4()
    robots[str(mine)] = _robot(mine, creator, 'Mine')
    robots[str(theirs)] = _robot(
        theirs, other or creator, 'Theirs', allowed=allowed)
    return mine, theirs


def _create_tournament(client, creator, entries, visibility='public',
                       battles=1, **extra):
    return client.post('/championship/', json={
        'name': 'Cup', 'kind': 'tournament', 'visibility': visibility,
        'battles_per_pairing': battles, 'entries': entries, **extra,
    }, headers=_auth(creator))


class TestTournamentCreation:

    def test_public_tournament_snapshots_and_lists(
            self, app, client, fake_stack):
        creator, other = uuid4(), uuid4()
        mine, theirs = _seed_robots(fake_stack, creator, other)

        response = _create_tournament(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(theirs)},
        ])
        assert response.status_code == 200
        assert response.get_json()['kind'] == 'tournament'
        assert response.get_json()['format'] == 'round_robin'
        tournament_id = response.get_json()['id']

        projection = results.get_championship(tournament_id)
        assert projection['kind'] == 'tournament'
        assert projection['format'] == 'round_robin'
        assert projection['visibility'] == 'public'
        assert projection['winner'] is None
        assert len(projection['entries']) == 2

        # Event carries kind/format for replay.
        _, saved = fake_stack
        assert saved[-1].events[0].kind == 'tournament'
        assert saved[-1].events[0].format == 'round_robin'

        # Guest-readable, and kind-filtered lists work.
        assert client.get(
            f'/championship/{tournament_id}/results').status_code == 200
        listed = client.get('/championship/?kind=tournament').get_json()
        assert tournament_id in [c['id'] for c in listed]
        listed = client.get('/championship/?kind=championship').get_json()
        assert tournament_id not in [c['id'] for c in listed]
        assert client.get('/championship/?kind=bogus').status_code == 400

    def test_private_tournament_participants_only(
            self, app, client, fake_stack):
        creator, participant, outsider = uuid4(), uuid4(), uuid4()
        mine, theirs = _seed_robots(fake_stack, creator, participant)

        response = _create_tournament(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(theirs)},
        ], visibility='private')
        assert response.status_code == 200
        tournament_id = response.get_json()['id']

        for headers in (None, _auth(outsider)):
            assert client.get(
                f'/championship/{tournament_id}/results',
                headers=headers).status_code == 404
        public = client.get('/championship/?kind=tournament').get_json()
        assert tournament_id not in [c['id'] for c in public]
        for user in (creator, participant):
            assert client.get(
                f'/championship/{tournament_id}/results',
                headers=_auth(user)).status_code == 200
            mine_list = client.get(
                '/championship/mine?kind=tournament',
                headers=_auth(user)).get_json()
            assert tournament_id in [c['id'] for c in mine_list]

    def test_other_robot_without_permission_forbidden_even_public(
            self, app, client, fake_stack):
        creator, other = uuid4(), uuid4()
        mine, theirs = _seed_robots(
            fake_stack, creator, other, allowed=False)

        response = _create_tournament(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(theirs)},
        ], visibility='public')
        assert response.status_code == 403

    def test_invalid_kind_and_format_rejected(
            self, app, client, fake_stack):
        creator = uuid4()
        mine, theirs = _seed_robots(fake_stack, creator)

        response = _create_tournament(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(theirs)},
        ], format='playoff_bracket')
        assert response.status_code == 400

        response = client.post('/championship/', json={
            'name': 'Cup', 'kind': 'league',
            'robots': [str(mine), str(theirs)],
        }, headers=_auth(creator))
        assert response.status_code == 400

        response = client.post('/championship/', json={
            'name': 'Cup', 'format': 'round_robin',
            'robots': [str(mine), str(theirs)],
        }, headers=_auth(creator))
        assert response.status_code == 400


class TestTournamentRun:

    def test_start_once_and_winner_declared(
            self, app, client, fake_stack):
        creator = uuid4()
        mine, theirs = _seed_robots(fake_stack, creator)
        response = _create_tournament(client, creator, [
            {'robot_id': str(mine)}, {'robot_id': str(theirs)},
        ], battles=1)
        tournament_id = response.get_json()['id']

        # Simulate robot-service validation, then start (once only).
        _, saved = fake_stack
        championship = saved[-1]
        championship.add_event(ChampionshipEvent(
            id=uuid4(), championship_id=championship.id,
            championship_name=None, robots=None,
            created_at=datetime.now(timezone.utc),
            event='ChampionshipValidated',
        ))
        assert client.post(
            f'/championship/{tournament_id}/start',
            headers=_auth(creator)).status_code == 200
        assert client.post(
            f'/championship/{tournament_id}/start',
            headers=_auth(creator)).status_code == 400

        projection = results.get_championship(tournament_id)
        entry_1, entry_2 = [e['entry_id'] for e in projection['entries']]
        results.record_event(BattleEvent(
            id=uuid4(), battle_id=uuid4(),
            championship_id=tournament_id,
            robot_1=entry_1, robot_2=entry_2,
            battle_result_robot_1={'robot_name': 'Mine', 'score': '100'},
            battle_result_robot_2={'robot_name': 'Theirs', 'score': '50'},
            created_at=datetime.now(timezone.utc), event='BattleFinished',
        ))

        payload = client.get(
            f'/championship/{tournament_id}/results').get_json()
        assert payload['championship']['status'] == 'finished'
        assert payload['championship']['winner']['entry_id'] == entry_1
        assert payload['championship']['winner']['robot_name'] == 'Mine'
        assert payload['standings'][0]['entry_id'] == entry_1

    def test_legacy_event_decodes_as_championship(self, app):
        event = ChampionshipEvent.decode({
            'id': str(uuid4()), 'championship_id': str(uuid4()),
            'championship_name': 'Old', 'robots': [str(uuid4())],
            'created_at': datetime.now(timezone.utc).isoformat(),
            'event': 'ChampionshipCreated',
        })
        assert event.kind is None
        assert event.format is None
        projection = results.record_championship_event(event)
        assert projection.to_dict()['kind'] == 'championship'
        assert projection.to_dict()['winner'] is None
