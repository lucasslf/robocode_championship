"""Agent battle API: API-key scopes, budget, idempotency (agentic CLI)."""
import base64
import hashlib
import json
import threading
import time
from datetime import timezone
from uuid import UUID, uuid4

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey)
from cryptography.hazmat.primitives.serialization import (
    Encoding, PublicFormat)
from flask import Flask

from championship_service.api import agent_api
from championship_service.data.events import BattleEvent
from championship_service.domain import agent_battles, public_ladders, results
from championship_service.infra import robot_client
from championship_service.infra.db import db, init_db
from championship_service.infra.web import init_web

_SIGNING_KEY = Ed25519PrivateKey.from_private_bytes(
    hashlib.sha256(b'robocode-test-signing-seed').digest())
PUBLIC_KEY = base64.urlsafe_b64encode(
    _SIGNING_KEY.public_key().public_bytes(
        Encoding.Raw, PublicFormat.Raw)).rstrip(b'=').decode()

OWNER_ID = str(uuid4())
OTHER_ID = str(uuid4())


class FakeProducer:
    def __init__(self, fail=False):
        self.events = []
        self.fail = fail

    def send(self, event):
        if self.fail:
            raise RuntimeError('kafka down')
        self.events.append(event)


def _robot(name, owner_id=OWNER_ID, allowed=True):
    version_id = str(uuid4())
    return {
        'id': str(uuid4()),
        'name': name,
        'owner_id': owner_id,
        'ai_built': False,
        'private_ladder_allowed': allowed,
        'active_version_id': version_id,
        'active_version': {
            'id': version_id,
            'version_label': '1.0',
            'jar_sha256': hashlib.sha256(name.encode()).hexdigest(),
            'url': f'http://robot-service:8080/_uploads/robots/{name}.jar',
            'is_active': True,
        },
    }


@pytest.fixture()
def env(monkeypatch, tmp_path):
    # File-backed like prod: in-memory SQLite is per-connection,
    # so threaded requests would each see a different database.
    monkeypatch.setenv(
        'CHAMPIONSHIP_DATABASE_URL',
        'sqlite:///' + str(tmp_path / 't.db'))
    monkeypatch.setenv('AUTH_VERIFY_PUBLIC_KEY', PUBLIC_KEY)
    flask_app = Flask(__name__)
    init_db(flask_app)
    init_web(flask_app)

    mine = _robot('Mine')
    opponent = _robot('Opponent', owner_id=OTHER_ID)
    robots = {r['id']: r for r in (mine, opponent)}
    producer = FakeProducer()

    monkeypatch.setattr(
        robot_client, 'get_robots',
        lambda ids: [robots[i] for i in ids if i in robots])
    monkeypatch.setattr(
        agent_api, 'championship_message_sender', producer)
    monkeypatch.setattr(
        public_ladders, 'try_sync_memberships', lambda: None)

    api_key_client_ips = []

    def get_api_key_user(key, client_ip=None):
        api_key_client_ips.append(client_ip)
        keys = {
            'write-key': (OWNER_ID, ['battles:read', 'battles:write']),
            'read-key': (OWNER_ID, ['battles:read']),
            'robot-key': (OWNER_ID, ['robots:read', 'robots:write']),
            'other-key': (OTHER_ID, ['battles:read', 'battles:write']),
        }
        if key not in keys:
            raise robot_client.RobotServiceError('bad key', status=401)
        user_id, scopes = keys[key]
        return {'id': user_id, 'username': 'agent', 'role': 'player'}, scopes

    monkeypatch.setattr(
        robot_client, 'get_api_key_user', get_api_key_user)

    with flask_app.app_context():
        yield {
            'app': flask_app,
            'client': flask_app.test_client(),
            'mine': mine,
            'opponent': opponent,
            'robots': robots,
            'producer': producer,
            'api_key_client_ips': api_key_client_ips,
        }


def _token(user_id=OWNER_ID, role='player'):
    def encode(data):
        raw = json.dumps(data, separators=(',', ':')).encode()
        return base64.urlsafe_b64encode(raw).rstrip(b'=').decode()

    header = encode({'alg': 'EdDSA', 'typ': 'JWT'})
    payload = encode({'sub': user_id, 'username': 'tester',
                      'role': role, 'exp': int(time.time()) + 3600})
    signature = base64.urlsafe_b64encode(
        _SIGNING_KEY.sign(f'{header}.{payload}'.encode())
    ).rstrip(b'=').decode()
    return f'{header}.{payload}.{signature}'


def _post(env, key='write-key', idempotency='key-0001', **body):
    body.setdefault('robot_id', env['mine']['id'])
    body.setdefault('opponent_id', env['opponent']['id'])
    headers = {'X-Api-Key': key}
    if idempotency is not None:
        headers['Idempotency-Key'] = idempotency
    return env['client'].post('/battles', json=body, headers=headers)


class TestCreateBattle:
    def test_api_key_creates_battle_and_charges_budget(self, env):
        resp = _post(env, rounds=10)
        assert resp.status_code == 201, resp.data
        body = resp.get_json()
        assert body['idempotent_replay'] is False
        battle = body['battles'][0]
        assert battle['status'] == 'pending'
        assert battle['rounds'] == 10
        assert body['budget']['battles']['used'] == 1
        assert body['budget']['rounds']['used'] == 10

        assert len(env['producer'].events) == 1
        event = env['producer'].events[0]
        assert str(event.battle_id) == battle['battle_id']
        assert str(event.championship_id) == \
            results.AGENT_BATTLE_CHAMPIONSHIP_ID
        assert event.ladder_contexts is None
        assert event.rounds == 10
        assert event.robot_1_url.endswith('Mine.jar')
        assert event.robot_1_jar_sha256

        resp = env['client'].get(
            '/battles/' + battle['battle_id'],
            headers={'X-Api-Key': 'read-key'})
        assert resp.status_code == 200
        assert resp.get_json()['status'] == 'pending'
        assert resp.get_json()['robot_name'] == 'Mine'

        resp = env['client'].get(
            '/api/v1/budget', headers={'X-Api-Key': 'read-key'})
        assert resp.status_code == 200
        assert resp.get_json()['rounds']['remaining'] == 340

    def test_jwt_can_create_battle(self, env):
        resp = env['client'].post(
            '/battles',
            json={'robot_id': env['mine']['id'],
                  'opponent_id': env['opponent']['id']},
            headers={'Authorization': 'Bearer ' + _token(),
                     'Idempotency-Key': 'jwt-key-01'})
        assert resp.status_code == 201, resp.data

    def test_scope_required(self, env):
        resp = _post(env, key='read-key')
        assert resp.status_code == 403
        assert resp.get_json()['error']['code'] == \
            'api_key_scope_required'
        resp = _post(env, key='robot-key')
        assert resp.status_code == 403
        resp = _post(env, key='nope-key')
        assert resp.status_code == 401
        assert env['producer'].events == []

    def test_api_key_not_accepted_on_existing_endpoints(self, env):
        # A battle key must not spend compute via private ladders
        # or admin triggers.
        resp = env['client'].post(
            '/championship/', json={},
            headers={'X-Api-Key': 'write-key'})
        assert resp.status_code == 401
        resp = env['client'].post(
            '/public-ladders/schedule', json={},
            headers={'X-Api-Key': 'write-key'})
        assert resp.status_code == 401

    def test_idempotency_key_required(self, env):
        resp = _post(env, idempotency=None)
        assert resp.status_code == 400
        assert resp.get_json()['error']['code'] == \
            'idempotency_key_required'

    def test_idempotent_replay_and_conflict(self, env):
        first = _post(env)
        assert first.status_code == 201
        replay = _post(env)
        assert replay.status_code == 200
        assert replay.get_json()['idempotent_replay'] is True
        assert replay.get_json()['battles'][0]['battle_id'] == \
            first.get_json()['battles'][0]['battle_id']
        assert len(env['producer'].events) == 1
        assert replay.get_json()['budget']['battles']['used'] == 1

        other = _robot('Other', owner_id=OTHER_ID)
        env['robots'][other['id']] = other
        conflict = _post(env, opponent_id=other['id'])
        assert conflict.status_code == 409
        assert conflict.get_json()['error']['code'] == \
            'idempotency_conflict'
        assert len(env['producer'].events) == 1

    def test_validation(self, env):
        assert _post(env, rounds=36).status_code == 400
        assert _post(env, rounds=0).status_code == 400
        assert _post(
            env, opponent_id=env['mine']['id']).status_code == 400
        resp = _post(env, opponent_id=str(uuid4()))
        assert resp.status_code == 404
        assert resp.get_json()['error']['code'] == 'robot_not_found'
        resp = _post(env, robot_id=env['opponent']['id'],
                     opponent_id=env['mine']['id'])
        assert resp.status_code == 403
        assert resp.get_json()['error']['code'] == 'robot_not_owned'

    def test_opponent_opt_out_respected(self, env):
        env['opponent']['private_ladder_allowed'] = False
        resp = _post(env)
        assert resp.status_code == 403
        assert resp.get_json()['error']['code'] == \
            'opponent_not_allowed'
        assert env['producer'].events == []

    def test_producer_failure_rolls_back_budget(self, env, monkeypatch):
        monkeypatch.setattr(
            agent_api, 'championship_message_sender',
            FakeProducer(fail=True))
        resp = _post(env)
        assert resp.status_code == 503
        assert resp.get_json()['error']['code'] == \
            'battle_queue_unavailable'
        assert agent_battles.budget_snapshot(
            OWNER_ID)['battles']['used'] == 0
        assert agent_battles.AgentBattleRequest.query.count() == 0


class TestBudget:
    def test_round_budget_exceeded(self, env, monkeypatch):
        monkeypatch.setenv('AGENT_BATTLE_DAILY_ROUND_BUDGET', '15')
        assert _post(env, rounds=10).status_code == 201
        resp = _post(env, idempotency='key-0002', rounds=10)
        assert resp.status_code == 429
        error = resp.get_json()['error']
        assert error['code'] == 'budget_exceeded'
        assert error['retry_after'] > 0
        assert resp.headers['Retry-After'] == str(error['retry_after'])
        assert len(env['producer'].events) == 1

    def test_zero_budget_is_kill_switch(self, env, monkeypatch):
        monkeypatch.setenv('AGENT_BATTLE_DAILY_BATTLE_BUDGET', '0')
        resp = _post(env)
        assert resp.status_code == 429
        assert resp.get_json()['error']['code'] == 'budget_exceeded'

    def test_concurrent_requests_cannot_both_pass_budget(
            self, env, monkeypatch):
        monkeypatch.setenv('AGENT_BATTLE_DAILY_BATTLE_BUDGET', '1')
        barrier = threading.Barrier(2)
        responses = [None, None]
        errors = []

        def run(index):
            try:
                barrier.wait(timeout=10)
                responses[index] = env['app'].test_client().post(
                    '/battles',
                    json={'robot_id': env['mine']['id'],
                          'opponent_id': env['opponent']['id']},
                    headers={'X-Api-Key': 'write-key',
                             'Idempotency-Key': f'race-key-{index}'})
            except Exception as error:
                errors.append(error)

        threads = [threading.Thread(target=run, args=(i,))
                   for i in range(2)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(timeout=30)
        assert not errors, errors
        assert sorted(r.status_code for r in responses) == [201, 429]
        assert len(env['producer'].events) == 1
        assert agent_battles.budget_snapshot(
            OWNER_ID)['battles']['used'] == 1

    def test_pending_cap(self, env, monkeypatch):
        monkeypatch.setenv('AGENT_BATTLE_MAX_PENDING_PER_USER', '1')
        assert _post(env).status_code == 201
        resp = _post(env, idempotency='key-0002')
        assert resp.status_code == 429
        assert 'pending' in resp.get_json()['error']['message']


class TestLadderSample:
    def test_sample_from_ladder(self, env):
        for name in ('A', 'B', 'C'):
            robot = _robot(name, owner_id=OTHER_ID)
            env['robots'][robot['id']] = robot
            db.session.add(public_ladders.PublicLadderEntry(
                ladder='human', robot_id=robot['id'], active=True,
                owner_id=OTHER_ID, robot_name=name,
                version_id=robot['active_version_id'],
                url=robot['active_version']['url']))
        db.session.commit()

        resp = env['client'].post(
            '/battles',
            json={'robot_id': env['mine']['id'], 'ladder': 'human',
                  'sample': 2, 'rounds': 5},
            headers={'X-Api-Key': 'write-key',
                     'Idempotency-Key': 'sample-001'})
        assert resp.status_code == 201, resp.data
        battles = resp.get_json()['battles']
        assert len(battles) == 2
        assert resp.get_json()['budget']['rounds']['used'] == 10
        assert len(env['producer'].events) == 2
        assert all(e.ladder_contexts is None
                   for e in env['producer'].events)

    def test_sample_skips_ineligible_members(self, env):
        # Regression (2026-12-07): sampling before the eligibility
        # filter could pick only opted-out members and report no
        # opponents even though eligible ones exist.
        eligible_ids = set()
        for index in range(12):
            allowed = index < 2
            robot = _robot(f'R{index}', owner_id=OTHER_ID,
                           allowed=allowed)
            if allowed:
                eligible_ids.add(robot['id'])
            env['robots'][robot['id']] = robot
            db.session.add(public_ladders.PublicLadderEntry(
                ladder='human', robot_id=robot['id'], active=True,
                owner_id=OTHER_ID, robot_name=f'R{index}',
                version_id=robot['active_version_id'],
                url=robot['active_version']['url']))
        db.session.commit()

        resp = env['client'].post(
            '/battles',
            json={'robot_id': env['mine']['id'], 'ladder': 'human',
                  'sample': 2, 'rounds': 5},
            headers={'X-Api-Key': 'write-key',
                     'Idempotency-Key': 'sample-eligible'})
        assert resp.status_code == 201, resp.data
        battles = resp.get_json()['battles']
        assert len(battles) == 2
        assert {b['opponent_id'] for b in battles} == eligible_ids

    def test_unknown_ladder_and_empty_sample(self, env):
        resp = env['client'].post(
            '/battles',
            json={'robot_id': env['mine']['id'], 'ladder': 'nope'},
            headers={'X-Api-Key': 'write-key',
                     'Idempotency-Key': 'sample-002'})
        assert resp.status_code == 404
        assert resp.get_json()['error']['code'] == 'ladder_not_found'
        resp = env['client'].post(
            '/battles',
            json={'robot_id': env['mine']['id'], 'ladder': 'ai',
                  'sample': 3},
            headers={'X-Api-Key': 'write-key',
                     'Idempotency-Key': 'sample-003'})
        assert resp.status_code == 409
        assert resp.get_json()['error']['code'] == \
            'no_opponents_available'


class TestBattleReadPrivacy:
    def test_owner_only_and_legacy_endpoint_guard(self, env):
        battle_id = _post(env).get_json()['battles'][0]['battle_id']

        resp = env['client'].get(
            '/battles/' + battle_id,
            headers={'X-Api-Key': 'other-key'})
        assert resp.status_code == 404
        # Legacy guest-readable battle endpoint must not leak it.
        assert env['client'].get(
            '/battle/' + battle_id).status_code == 404
        resp = env['client'].get(
            '/battle/' + battle_id,
            headers={'Authorization': 'Bearer ' + _token()})
        assert resp.status_code == 200

    def test_finished_event_projects_without_championship(self, env):
        battle_id = _post(env).get_json()['battles'][0]['battle_id']
        event = BattleEvent(
            id=uuid4(), battle_id=UUID(battle_id),
            championship_id=UUID(results.AGENT_BATTLE_CHAMPIONSHIP_ID),
            robot_1=UUID(env['mine']['id']),
            robot_2=UUID(env['opponent']['id']),
            battle_result_robot_1={'robot_name': 'Mine',
                                   'score': '600'},
            battle_result_robot_2={'robot_name': 'Opponent',
                                   'score': '400'},
            created_at=agent_battles._utcnow().replace(
                tzinfo=timezone.utc),
            event='BattleFinished')
        results.record_battle_event(event)

        assert results.get_championship(
            results.AGENT_BATTLE_CHAMPIONSHIP_ID) is None
        resp = env['client'].get(
            '/battles/' + battle_id,
            headers={'X-Api-Key': 'read-key'})
        assert resp.get_json()['status'] == 'finished'
        assert resp.get_json()['score'] == 600


def test_openapi_spec(env):
    resp = env['client'].get('/openapi.json')
    assert resp.status_code == 200
    spec = resp.get_json()
    assert spec['openapi'].startswith('3.')
    # Canonical paths are the /api/v1 aliases the CLI pins.
    assert {'/api/v1/battles', '/api/v1/battles/{battle_id}',
            '/api/v1/budget'} <= set(spec['paths'])
    assert 'ApiKeyAuth' in spec['components']['securitySchemes']
    post = spec['paths']['/api/v1/battles']['post']
    rounds = post['requestBody']['content']['application/json'][
        'schema']['properties']['rounds']
    assert rounds['maximum'] == agent_battles.max_rounds()
    assert {'400', '401', '403', '404', '409', '429', '503'} <= \
        set(post['responses'])


def test_api_key_probing_rate_limited(env, monkeypatch):
    monkeypatch.setenv('AGENT_API_KEY_RATE_LIMIT_PER_MINUTE', '2')
    headers = {'X-Api-Key': 'read-key'}
    assert env['client'].get('/budget', headers=headers).status_code == 200
    assert env['client'].get('/budget', headers=headers).status_code == 200
    resp = env['client'].get('/budget', headers=headers)
    assert resp.status_code == 429
    assert resp.get_json()['error']['code'] == 'rate_limited'


def test_api_key_forwarding_buckets_per_forwarded_client(
        env, monkeypatch):
    # Behind Caddy every request arrives from the proxy container;
    # with TRUST_PROXY_HEADERS the forwarding cap must bucket by
    # the real client (last X-Forwarded-For hop, which Caddy
    # overwrites), so agents do not share one cap and a spoofed
    # prefix cannot mint a fresh bucket.
    monkeypatch.setenv('AGENT_API_KEY_RATE_LIMIT_PER_MINUTE', '2')
    monkeypatch.setenv('TRUST_PROXY_HEADERS', 'true')
    client = env['client']

    def budget(forwarded_for):
        return client.get(
            '/budget',
            headers={'X-Api-Key': 'read-key',
                     'X-Forwarded-For': forwarded_for})

    assert budget('198.51.100.9, 203.0.113.7').status_code == 200
    # Different spoofed prefix, same real client: same bucket.
    assert budget('198.51.100.10, 203.0.113.7').status_code == 200
    assert budget('203.0.113.7').status_code == 429
    # A different real client has its own bucket.
    assert budget('203.0.113.8').status_code == 200
    # The validated client IP is forwarded to robot-service so
    # its invalid-key bucket is per client too.
    assert env['api_key_client_ips'] == [
        '203.0.113.7', '203.0.113.7', '203.0.113.8']


def test_api_key_forwarding_ignores_forwarded_for_without_trust(
        env, monkeypatch):
    # Local dev publishes the port directly: a client-supplied
    # X-Forwarded-For must not choose its rate-limit bucket.
    monkeypatch.setenv('AGENT_API_KEY_RATE_LIMIT_PER_MINUTE', '2')
    monkeypatch.delenv('TRUST_PROXY_HEADERS', raising=False)
    client = env['client']
    for forwarded_for in ('203.0.113.7', '203.0.113.8'):
        assert client.get(
            '/budget',
            headers={'X-Api-Key': 'read-key',
                     'X-Forwarded-For': forwarded_for},
        ).status_code == 200
    assert client.get(
        '/budget',
        headers={'X-Api-Key': 'read-key',
                 'X-Forwarded-For': '203.0.113.9'},
    ).status_code == 429
    # Only the direct peer address is forwarded upstream.
    assert set(env['api_key_client_ips']) == {'127.0.0.1'}


def test_api_key_robot_service_rate_limit_surfaces_as_429(
        env, monkeypatch):
    # robot-service's per-client invalid-key bucket exhausted:
    # the agent API must say rate_limited, not 503 unavailable.
    def rate_limited(key, client_ip=None):
        raise robot_client.RobotServiceError(
            'robot-service returned 429', status=429, retry_after=42)

    monkeypatch.setattr(
        robot_client, 'get_api_key_user', rate_limited)
    resp = env['client'].get(
        '/budget', headers={'X-Api-Key': 'bad-key'})
    assert resp.status_code == 429
    assert resp.get_json()['error']['code'] == 'rate_limited'
    assert resp.get_json()['error']['retry_after'] == 42
    assert resp.headers['Retry-After'] == '42'


def test_optional_scoped_claims_forwarding_rate_limited(env, monkeypatch):
    # The guest-readable battle-result path forwards X-Api-Key via
    # optional_scoped_claims; it must share the forwarding cap, or
    # it is an unthrottled key-probing oracle against robot-service.
    battle_id = _post(env).get_json()['battles'][0]['battle_id']
    monkeypatch.setenv('AGENT_API_KEY_RATE_LIMIT_PER_MINUTE', '2')
    headers = {'X-Api-Key': 'read-key'}
    for _ in range(2):
        resp = env['client'].get('/battle/' + battle_id, headers=headers)
        assert resp.status_code == 200, resp.data
    resp = env['client'].get('/battle/' + battle_id, headers=headers)
    # Over the cap the key is not forwarded: guest view, and agent
    # battles are owner-only, so indistinguishable from missing.
    assert resp.status_code == 404


class _FailAfterProducer:
    def __init__(self, succeed):
        self.succeed = succeed
        self.events = []

    def send(self, event):
        if len(self.events) >= self.succeed:
            raise RuntimeError('kafka down mid-batch')
        self.events.append(event)


def _seed_ladder(env, names, opted_out=()):
    for name in names:
        robot = _robot(name, owner_id=OTHER_ID,
                       allowed=name not in opted_out)
        env['robots'][robot['id']] = robot
        db.session.add(public_ladders.PublicLadderEntry(
            ladder='human', robot_id=robot['id'], active=True,
            owner_id=OTHER_ID, robot_name=name,
            version_id=robot['active_version_id'],
            url=robot['active_version']['url']))
    db.session.commit()


def _post_sample(env, sample, idempotency):
    return env['client'].post(
        '/battles',
        json={'robot_id': env['mine']['id'], 'ladder': 'human',
              'sample': sample, 'rounds': 5},
        headers={'X-Api-Key': 'write-key',
                 'Idempotency-Key': idempotency})


class TestPartialEnqueue:
    def test_emit_failures_signalled_not_silent(self, env,
                                                monkeypatch):
        _seed_ladder(env, ('A', 'B', 'C'))
        monkeypatch.setattr(
            agent_api, 'championship_message_sender',
            _FailAfterProducer(succeed=1))
        resp = _post_sample(env, 3, 'partial-01')
        assert resp.status_code == 201, resp.data
        body = resp.get_json()
        assert body['requested'] == 3
        assert body['enqueued'] == 1
        assert body['partial'] is True
        assert body['failed_to_enqueue'] == 2
        assert len(body['battles']) == 1
        # Only the enqueued battle is charged.
        assert body['budget']['battles']['used'] == 1

        # Replay signals the same shortfall, enqueues nothing new.
        replay = _post_sample(env, 3, 'partial-01')
        assert replay.status_code == 200
        assert replay.get_json()['partial'] is True
        assert replay.get_json()['enqueued'] == 1
        assert replay.get_json()['budget']['battles']['used'] == 1

    def test_filtered_sample_signalled(self, env):
        # One sampled opponent opted out of private battles: fewer
        # battles than sampled must be visible, not silent.
        _seed_ladder(env, ('A', 'B'), opted_out=('B',))
        resp = _post_sample(env, 2, 'partial-02')
        assert resp.status_code == 201, resp.data
        body = resp.get_json()
        assert body['requested'] == 2
        assert body['enqueued'] == 1
        assert body['partial'] is True
        assert body['failed_to_enqueue'] == 0

    def test_full_enqueue_not_partial(self, env):
        resp = _post(env)
        body = resp.get_json()
        assert body['requested'] == 1
        assert body['enqueued'] == 1
        assert body['partial'] is False
        assert body['failed_to_enqueue'] == 0


class TestStalePendingExpiryOnRead:
    def test_get_battle_expires_stale_pending(self, env):
        from datetime import timedelta
        battle_id = _post(env).get_json()['battles'][0]['battle_id']
        row = agent_battles.get_agent_battle(battle_id)
        row.created_at -= timedelta(hours=2)
        db.session.commit()

        # No budget call first: the read itself must expire it, or
        # a polling client waits on a lost battle forever.
        resp = env['client'].get(
            '/battles/' + battle_id,
            headers={'X-Api-Key': 'read-key'})
        assert resp.status_code == 200
        assert resp.get_json()['status'] == 'failed'
        # And the pending slot is freed.
        assert agent_battles.budget_snapshot(
            OWNER_ID)['pending']['used'] == 0
