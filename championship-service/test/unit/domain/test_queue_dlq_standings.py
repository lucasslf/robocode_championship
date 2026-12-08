"""Issues #251 (agent queue fairness), #252 (Kafka DLQ),
#255 (standings cache)."""
import hashlib
import json
from unittest.mock import MagicMock
from uuid import uuid4

import pytest
from flask import Flask

from championship_service.domain import (
    agent_battles, dead_letter, public_ladders, results)
from championship_service.infra.db import db, init_db
from championship_service.messaging.championship_event_handler import (
    ChampionshipKafkaListener)


@pytest.fixture()
def app(monkeypatch, tmp_path):
    monkeypatch.setenv(
        'CHAMPIONSHIP_DATABASE_URL',
        'sqlite:///' + str(tmp_path / 't.db'))
    flask_app = Flask(__name__)
    init_db(flask_app)
    public_ladders.invalidate_standings_cache()
    with flask_app.app_context():
        yield flask_app
    public_ladders.invalidate_standings_cache()


def _robot(name):
    version_id = str(uuid4())
    return {
        'id': str(uuid4()), 'name': name, 'owner_id': str(uuid4()),
        'owner_username': 'owner-' + name, 'ai_built': False,
        'ladder_participation': True,
        'active_version_id': version_id,
        'active_version': {
            'id': version_id, 'version_label': '1.0',
            'jar_sha256': hashlib.sha256(name.encode()).hexdigest(),
            'url': f'http://robot-service:8080/_uploads/{name}.jar',
            'is_active': True,
        },
    }


class TestAgentQueueFairness:
    def test_global_default_is_several_times_per_user(
            self, monkeypatch):
        monkeypatch.delenv(
            'AGENT_BATTLE_MAX_PENDING_GLOBAL', raising=False)
        monkeypatch.delenv(
            'AGENT_BATTLE_MAX_PENDING_PER_USER', raising=False)
        assert agent_battles._max_pending_global() == 32
        assert agent_battles.fair_share_pending_limit() == 4

    def test_fair_share_reserves_room_when_global_lowered(
            self, monkeypatch):
        monkeypatch.setenv('AGENT_BATTLE_MAX_PENDING_GLOBAL', '8')
        monkeypatch.setenv('AGENT_BATTLE_MAX_PENDING_PER_USER', '4')
        # Two accounts can no longer fill the queue: each is
        # capped at a quarter, leaving room for two more.
        assert agent_battles.fair_share_pending_limit() == 2

    def test_other_user_can_queue_while_one_is_at_fair_share(
            self, app, monkeypatch):
        monkeypatch.setenv('AGENT_BATTLE_MAX_PENDING_GLOBAL', '8')
        monkeypatch.setenv('AGENT_BATTLE_MAX_PENDING_PER_USER', '4')
        hog, other = str(uuid4()), str(uuid4())
        for _ in range(2):
            battle_id = str(uuid4())
            db.session.add(agent_battles.AgentBattleRequest(
                battle_id=battle_id, owner_id=hog,
                robot_id=str(uuid4()), opponent_id=str(uuid4()),
                rounds=5, idempotency_key=str(uuid4()),
                request_fingerprint='x' * 64))
            db.session.add(results.BattleResultRecord(
                battle_id=battle_id,
                championship_id=results.AGENT_BATTLE_CHAMPIONSHIP_ID,
                robot_1=str(uuid4()), robot_2=str(uuid4()),
                status='pending'))
        db.session.commit()

        snapshot = agent_battles.budget_snapshot(hog)
        assert snapshot['pending']['limit'] == 2
        assert snapshot['pending']['remaining'] == 0
        assert snapshot['pending']['pending_users'] == 1
        # The hog is refused more, another account still queues.
        now = agent_battles._utcnow()
        with pytest.raises(agent_battles.AgentBattleError):
            agent_battles._check_budget(hog, 1, 5, now)
        agent_battles._check_budget(other, 2, 5, now)


class TestDeadLetter:
    def test_record_and_snapshot(self, app):
        message = MagicMock()
        message.value = json.dumps(
            {'event': 'BattleFinished', 'battle_id': 'b1'}
        ).encode()
        row = dead_letter.record_dead_letter(
            message, RuntimeError('boom'), 3)
        assert row is not None
        assert row.event_type == 'BattleFinished'
        assert 'boom' in row.error
        snapshot = dead_letter.dead_letter_snapshot()
        assert snapshot['total'] == 1
        assert snapshot['recent'] == 1
        assert snapshot['latest']['attempts'] == 3

    def test_poison_message_dead_lettered(self):
        sunk = []
        listener = ChampionshipKafkaListener(
            MagicMock(), MagicMock(), MagicMock(),
            sleep_fn=lambda seconds: None,
            dead_letter_fn=lambda m, e, a: sunk.append((m, e, a)))
        listener.handle_message = MagicMock(
            side_effect=RuntimeError('poison'))
        message = MagicMock()
        message.value = b'{"event": "BattleFinished"}'
        listener._process_with_retries(message)
        assert len(sunk) == 1
        assert sunk[0][2] == listener.MAX_MESSAGE_ATTEMPTS
        health = listener.health_snapshot()
        assert health['messages_skipped'] == 1
        assert health['messages_dead_lettered'] == 1
        assert health['last_dead_letter_at'] is not None

    def test_health_503s_on_recent_dead_letter(
            self, app, monkeypatch):
        from championship_service.infra import kafka, web
        web.init_web(app)
        fake = MagicMock()
        fake.health_snapshot.return_value = {'alive': True}
        monkeypatch.setattr(kafka, 'active_listener', fake)
        monkeypatch.setattr(
            results, 'battle_progress_snapshot',
            lambda: {'status': 'ok', 'pending': 0})
        client = app.test_client()
        assert client.get('/health').status_code == 200

        message = MagicMock()
        message.value = b'{"event": "BattleFinished"}'
        dead_letter.record_dead_letter(
            message, RuntimeError('boom'), 3)
        response = client.get('/health')
        assert response.status_code == 503
        body = response.get_json()
        assert body['status'] == 'dead_letter'
        assert body['dead_letter']['recent'] == 1


class TestStandingsCache:
    def _seed(self):
        robots = [_robot('A'), _robot('B')]
        public_ladders.sync_memberships(robots)
        return robots

    def test_second_call_served_from_cache(self, app, monkeypatch):
        self._seed()
        scans = []
        original = public_ladders._ladder_battle_query

        def counting(*args, **kwargs):
            scans.append(args)
            return original(*args, **kwargs)

        monkeypatch.setattr(
            public_ladders, '_ladder_battle_query', counting)
        first = public_ladders.all_standings()
        first['ladders'][0]['divisions']['access'][0][
            'robot_name'] = 'MUTATED'
        second = public_ladders.all_standings()
        assert len(scans) == 1
        # Caller mutation must not poison the cached payload.
        names = {row['robot_name'] for ladder in second['ladders']
                 for rows in ladder['divisions'].values()
                 for row in rows}
        assert 'MUTATED' not in names

    def test_new_finished_battle_busts_cache(self, app):
        robots = self._seed()
        before = public_ladders.all_standings()
        human = next(l for l in before['ladders']
                     if l['ladder'] == 'human')
        assert sum(r['battles'] for r in
                   human['divisions']['access']) == 0
        # Direct insert (no explicit invalidation): the SQL
        # fingerprint must notice the new finished battle.
        db.session.add(results.BattleResultRecord(
            battle_id=str(uuid4()), championship_id=str(uuid4()),
            robot_1=robots[0]['id'], robot_2=robots[1]['id'],
            status='finished', score_1=600, score_2=400,
            ladder_contexts=['human', 'mega'],
            robot_1_version_id=robots[0]['active_version_id'],
            robot_2_version_id=robots[1]['active_version_id'],
            finished_at=public_ladders._utcnow()))
        db.session.commit()
        after = public_ladders.all_standings()
        human = next(l for l in after['ladders']
                     if l['ladder'] == 'human')
        assert sum(r['battles'] for r in
                   human['divisions']['access']) == 2

    def test_promotion_invalidates(self, app, monkeypatch):
        self._seed()
        public_ladders.all_standings()
        scans = []
        original = public_ladders._ladder_battle_query

        def counting(*args, **kwargs):
            scans.append(args)
            return original(*args, **kwargs)

        monkeypatch.setattr(
            public_ladders, '_ladder_battle_query', counting)
        public_ladders.all_standings()
        assert scans == []  # cached
        public_ladders.run_promotion(force=True, sync=False)
        scans.clear()
        public_ladders.all_standings()
        assert len(scans) == 1  # recomputed after promotion
