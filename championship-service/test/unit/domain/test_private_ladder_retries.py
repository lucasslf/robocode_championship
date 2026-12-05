"""Bounded retry for failed private-ladder battles.

Only infra failures before a battle starts (BattleFailed) are
retried, with a capped attempt count and visible retrying/failed
state. A battle that started finishes by result or forfeit and
must never be rerolled.
"""
from datetime import datetime, timedelta, timezone
from unittest.mock import MagicMock
from uuid import uuid4

import pytest
from flask import Flask

from championship_service.data.events import (
    BattleEvent, ChampionshipEvent, decode_message)
from championship_service.domain import private_ladder_retries, results
from championship_service.infra.db import db, init_db
from championship_service.infra.kafka import _partition_key
from championship_service.messaging.championship_event_handler import (
    ChampionshipKafkaListener, _within_bounds)

OWNER_ID = uuid4()


@pytest.fixture()
def app(monkeypatch):
    monkeypatch.setenv('CHAMPIONSHIP_DATABASE_URL', 'sqlite:///:memory:')
    flask_app = Flask(__name__)
    init_db(flask_app)
    with flask_app.app_context():
        yield flask_app


class FakeProducer:
    def __init__(self, fail=False):
        self.sent = []
        self.fail = fail

    def send(self, event):
        if self.fail:
            raise RuntimeError('broker down')
        self.sent.append(event)


def _seed_private_ladder(battles_per_pairing=1):
    """Started private ladder, 2 entries, its battle(s) pending."""
    championship_id = uuid4()
    entry_1, entry_2 = uuid4(), uuid4()
    entries = [
        {'entry_id': str(entry_1), 'robot_id': str(uuid4()),
         'version_id': str(entry_1), 'robot_name': 'BotA',
         'version_label': '1.0', 'owner_id': str(OWNER_ID),
         'url': 'http://robot-service/_uploads/robots/BotA_1.0.jar',
         'jar_sha256': 'a' * 64},
        {'entry_id': str(entry_2), 'robot_id': str(uuid4()),
         'version_id': str(entry_2), 'robot_name': 'BotB',
         'version_label': '2.0', 'owner_id': str(uuid4()),
         'url': 'http://robot-service/_uploads/robots/BotB_2.0.jar',
         'jar_sha256': 'b' * 64},
    ]
    results.record_championship_event(
        ChampionshipEvent.championship_created(
            championship_id, 'Retry Cup', [entry_1, entry_2],
            entries=entries, battles_per_pairing=battles_per_pairing,
            visibility='private', owner_id=str(OWNER_ID)),
        owner_id=str(OWNER_ID), visibility='private', entries=entries,
        battles_per_pairing=battles_per_pairing)
    results.record_event(ChampionshipEvent.championship_started(
        championship_id, [entry_1, entry_2], entries=entries,
        battles_per_pairing=battles_per_pairing))
    battles = []
    for _ in range(battles_per_pairing):
        created = BattleEvent.battle_created(
            championship_id, entry_1, entry_2,
            robot_1_url=entries[0]['url'], robot_2_url=entries[1]['url'],
            robot_1_name='BotA', robot_2_name='BotB',
            robot_1_jar_sha256='a' * 64, robot_2_jar_sha256='b' * 64)
        results.record_event(created)
        battles.append(created)
    return championship_id, entry_1, entry_2, entries, battles


def _failed(championship_id, battle, attempt=1, reason='queue_full'):
    return BattleEvent(
        id=uuid4(), battle_id=battle.battle_id,
        championship_id=championship_id,
        robot_1=battle.robot_1, robot_2=battle.robot_2,
        battle_result_robot_1=None, battle_result_robot_2=None,
        created_at=datetime.now(timezone.utc), event='BattleFailed',
        attempt=attempt, failure_reason=reason)


def _finished(championship_id, battle, forfeit=False):
    result_1 = {'robot_name': 'BotA', 'score': 600}
    result_2 = {'robot_name': 'BotB', 'score': 0 if forfeit else 400}
    if forfeit:
        result_2.update(forfeit=True, forfeit_reason='sandbox_crash')
    return BattleEvent(
        id=uuid4(), battle_id=battle.battle_id,
        championship_id=championship_id,
        robot_1=battle.robot_1, robot_2=battle.robot_2,
        battle_result_robot_1=result_1, battle_result_robot_2=result_2,
        created_at=datetime.now(timezone.utc), event='BattleFinished')


def _record(battle):
    return results.get_battle_result(battle.battle_id)


def _make_due(battle):
    record = db.session.get(
        results.BattleResultRecord, str(battle.battle_id))
    record.next_retry_at = results._utcnow() - timedelta(seconds=1)
    db.session.commit()


class TestBattleFailedRecording:

    def test_infra_failure_schedules_visible_retry(self, app):
        championship_id, _, _, _, battles = _seed_private_ladder()
        results.record_event(_failed(championship_id, battles[0]))

        record = _record(battles[0])
        assert record['status'] == 'retrying'
        assert record['attempts'] == 1
        assert record['failure_reason'] == 'queue_full'
        assert record['next_retry_at'] is not None
        # Ladder is still running, not finished/failed.
        assert results.get_championship(
            championship_id)['status'] == 'started'

    def test_duplicate_failure_does_not_push_retry_back(self, app):
        championship_id, _, _, _, battles = _seed_private_ladder()
        event = _failed(championship_id, battles[0])
        results.record_event(event)
        due = _record(battles[0])['next_retry_at']
        results.record_event(event)
        assert _record(battles[0])['next_retry_at'] == due

    def test_stale_attempt_failure_ignored(self, app):
        championship_id, _, _, _, battles = _seed_private_ladder()
        record = db.session.get(
            results.BattleResultRecord, str(battles[0].battle_id))
        record.attempts = 2
        record.status = 'retrying'
        db.session.commit()

        results.record_event(_failed(championship_id, battles[0],
                                     attempt=1))
        record = _record(battles[0])
        assert record['attempts'] == 2
        assert record['failure_reason'] is None
        assert record['next_retry_at'] is None

    def test_finished_and_forfeit_battles_never_retried(self, app):
        # No reroll after start: a result (fought or forfeit) is
        # terminal even if a stray BattleFailed arrives after it.
        for forfeit in (False, True):
            championship_id, _, _, _, battles = _seed_private_ladder()
            results.record_event(_finished(
                championship_id, battles[0], forfeit=forfeit))
            results.record_event(_failed(championship_id, battles[0]))

            record = _record(battles[0])
            assert record['status'] == 'finished'
            assert record['next_retry_at'] is None
            producer = FakeProducer()
            summary = private_ladder_retries.retry_due_private_battles(
                producer)
            assert summary['retried'] == 0
            assert producer.sent == []

    def test_unknown_battle_failure_invents_nothing(self, app):
        championship_id, entry_1, entry_2, _, _ = _seed_private_ladder()
        ghost = BattleEvent.battle_created(
            championship_id, entry_1, entry_2)
        results.record_event(_failed(championship_id, ghost))
        assert results.get_battle_result(ghost.battle_id) is None

    def test_public_ladder_battle_not_retried(self, app):
        # Public battles keep scheduler expiry semantics.
        championship_id, _, _, _, battles = _seed_private_ladder()
        record = db.session.get(
            results.BattleResultRecord, str(battles[0].battle_id))
        record.ladder_contexts = ['human', 'mega']
        db.session.commit()

        results.record_event(_failed(championship_id, battles[0]))
        assert _record(battles[0])['status'] == 'pending'

    def test_attempt_cap_exhaustion_fails_battle_and_ladder(
            self, app, monkeypatch):
        monkeypatch.setenv('PRIVATE_LADDER_BATTLE_MAX_ATTEMPTS', '2')
        championship_id, _, _, _, battles = _seed_private_ladder()
        results.record_event(_failed(championship_id, battles[0],
                                     attempt=1))
        assert _record(battles[0])['status'] == 'retrying'

        producer = FakeProducer()
        _make_due(battles[0])
        private_ladder_retries.retry_due_private_battles(producer)
        assert [event.attempt for event in producer.sent] == [2]

        results.record_event(_failed(
            championship_id, battles[0], attempt=2,
            reason='infra_before_start'))
        record = _record(battles[0])
        assert record['status'] == 'failed'
        assert record['attempts'] == 2
        assert record['failure_reason'] == 'infra_before_start'
        assert record['next_retry_at'] is None
        # Every battle terminal, pairing incomplete: ladder failed
        # instead of hanging in 'started' forever.
        assert results.get_championship(
            championship_id)['status'] == 'failed'

        # A late result still wins over the failed derivation.
        results.record_event(_finished(championship_id, battles[0]))
        assert _record(battles[0])['status'] == 'finished'
        assert results.get_championship(
            championship_id)['status'] == 'finished'


class TestRetrySweeper:

    def test_due_retry_reemits_same_battle_next_attempt(self, app):
        championship_id, _, _, entries, battles = _seed_private_ladder()
        results.record_event(_failed(championship_id, battles[0]))
        _make_due(battles[0])

        producer = FakeProducer()
        summary = private_ladder_retries.retry_due_private_battles(
            producer)

        assert summary['retried'] == 1
        [event] = producer.sent
        assert event.battle_id == battles[0].battle_id
        assert event.championship_id == championship_id
        assert event.attempt == 2
        assert event.robot_1_url == entries[0]['url']
        assert event.robot_2_url == entries[1]['url']
        assert event.robot_1_jar_sha256 == 'a' * 64
        assert event.robot_2_jar_sha256 == 'b' * 64
        record = _record(battles[0])
        # Still visibly retrying until a result lands.
        assert record['status'] == 'retrying'
        assert record['attempts'] == 2
        assert record['next_retry_at'] is None
        assert record['last_attempt_at'] is not None

    def test_not_yet_due_retry_not_emitted(self, app):
        championship_id, _, _, _, battles = _seed_private_ladder()
        results.record_event(_failed(championship_id, battles[0]))

        producer = FakeProducer()
        summary = private_ladder_retries.retry_due_private_battles(
            producer)
        assert summary['retried'] == 0
        assert producer.sent == []

    def test_producer_failure_leaves_retry_due_without_burning_attempt(
            self, app):
        championship_id, _, _, _, battles = _seed_private_ladder()
        results.record_event(_failed(championship_id, battles[0]))
        _make_due(battles[0])

        summary = private_ladder_retries.retry_due_private_battles(
            FakeProducer(fail=True))
        assert summary['errors'] == 1
        record = _record(battles[0])
        assert record['status'] == 'retrying'
        assert record['attempts'] == 1
        assert record['next_retry_at'] is not None

        # Next sweep succeeds with the same next attempt.
        producer = FakeProducer()
        private_ladder_retries.retry_due_private_battles(producer)
        assert [event.attempt for event in producer.sent] == [2]

    def test_deleted_ladder_retry_not_emitted(self, app):
        championship_id, _, _, _, battles = _seed_private_ladder()
        results.record_event(_failed(championship_id, battles[0]))
        _make_due(battles[0])
        results.record_event(
            ChampionshipEvent.championship_deleted(championship_id))

        producer = FakeProducer()
        summary = private_ladder_retries.retry_due_private_battles(
            producer)
        assert summary['retried'] == 0
        assert producer.sent == []

    def test_lowered_cap_fails_scheduled_retry(self, app, monkeypatch):
        championship_id, _, _, _, battles = _seed_private_ladder()
        results.record_event(_failed(championship_id, battles[0]))
        _make_due(battles[0])
        monkeypatch.setenv('PRIVATE_LADDER_BATTLE_MAX_ATTEMPTS', '1')

        producer = FakeProducer()
        private_ladder_retries.retry_due_private_battles(producer)
        assert producer.sent == []
        assert _record(battles[0])['status'] == 'failed'
        assert results.get_championship(
            championship_id)['status'] == 'failed'

    def test_stale_pending_battle_treated_as_lost(self, app):
        championship_id, _, _, _, battles = _seed_private_ladder()
        record = db.session.get(
            results.BattleResultRecord, str(battles[0].battle_id))
        record.last_attempt_at = results._utcnow() - timedelta(hours=13)
        db.session.commit()

        producer = FakeProducer()
        summary = private_ladder_retries.retry_due_private_battles(
            producer)
        assert summary['scheduled_lost'] == 1
        assert [event.attempt for event in producer.sent] == [2]
        record = _record(battles[0])
        assert record['status'] == 'retrying'
        assert record['failure_reason'] == 'battle_lost'

    def test_lost_retry_attempt_rescheduled(self, app):
        # Retry emitted (retrying, no due time), then the runner
        # died with it: the stale backstop must schedule the next
        # attempt instead of hanging in 'retrying' forever.
        championship_id, _, _, _, battles = _seed_private_ladder()
        results.record_event(_failed(championship_id, battles[0]))
        _make_due(battles[0])
        producer = FakeProducer()
        private_ladder_retries.retry_due_private_battles(producer)
        assert [event.attempt for event in producer.sent] == [2]

        record = db.session.get(
            results.BattleResultRecord, str(battles[0].battle_id))
        record.last_attempt_at = results._utcnow() - timedelta(hours=13)
        db.session.commit()

        producer = FakeProducer()
        summary = private_ladder_retries.retry_due_private_battles(
            producer)
        assert summary['scheduled_lost'] == 1
        assert [event.attempt for event in producer.sent] == [3]
        assert _record(battles[0])['failure_reason'] == 'battle_lost'

    def test_fresh_pending_battle_left_alone(self, app):
        _seed_private_ladder()
        producer = FakeProducer()
        summary = private_ladder_retries.retry_due_private_battles(
            producer)
        assert summary == {
            'scheduled_lost': 0, 'retried': 0, 'errors': 0}
        assert producer.sent == []

    def test_stale_battle_at_cap_fails(self, app, monkeypatch):
        monkeypatch.setenv('PRIVATE_LADDER_BATTLE_MAX_ATTEMPTS', '1')
        championship_id, _, _, _, battles = _seed_private_ladder()
        record = db.session.get(
            results.BattleResultRecord, str(battles[0].battle_id))
        record.last_attempt_at = results._utcnow() - timedelta(hours=13)
        db.session.commit()

        producer = FakeProducer()
        private_ladder_retries.retry_due_private_battles(producer)
        assert producer.sent == []
        assert _record(battles[0])['status'] == 'failed'
        assert results.get_championship(
            championship_id)['status'] == 'failed'


class TestRetryConfigAndContract:

    def test_max_attempts_clamped(self, monkeypatch):
        monkeypatch.setenv('PRIVATE_LADDER_BATTLE_MAX_ATTEMPTS', '99')
        assert results.max_battle_attempts() == 10
        monkeypatch.setenv('PRIVATE_LADDER_BATTLE_MAX_ATTEMPTS', '0')
        assert results.max_battle_attempts() == 1
        monkeypatch.setenv('PRIVATE_LADDER_BATTLE_MAX_ATTEMPTS', 'junk')
        assert results.max_battle_attempts() == 3

    def test_backoff_grows_and_caps(self, monkeypatch):
        monkeypatch.setenv(
            'PRIVATE_LADDER_BATTLE_RETRY_BACKOFF_SECONDS', '60')
        assert results.battle_retry_backoff_seconds(1) == 60
        assert results.battle_retry_backoff_seconds(2) == 120
        assert results.battle_retry_backoff_seconds(9) == 600

    def test_battle_failed_decode_and_bounds(self):
        payload = {
            'id': str(uuid4()), 'battle_id': str(uuid4()),
            'championship_id': str(uuid4()),
            'robot_1': str(uuid4()), 'robot_2': str(uuid4()),
            'event': 'BattleFailed', 'attempt': 2,
            'failure_reason': 'queue_full',
            'created_at': datetime.now(timezone.utc).isoformat(),
        }
        assert _within_bounds(payload)
        event = decode_message(payload)
        assert event.attempt == 2
        assert event.failure_reason == 'queue_full'

        for bad in ({'attempt': 0}, {'attempt': 11},
                    {'attempt': '2'}, {'failure_reason': 'Queue Full!'},
                    {'failure_reason': ''}):
            assert not _within_bounds({**payload, **bad})

    def test_battle_created_partition_key_is_battle_id(self):
        created = BattleEvent.battle_created(uuid4(), uuid4(), uuid4())
        assert _partition_key(created) == str(
            created.battle_id).encode()
        started = ChampionshipEvent.championship_started(
            uuid4(), [uuid4(), uuid4()])
        assert _partition_key(started) is None

    def test_started_replay_skips_retrying_and_failed(self):
        # Replaying ChampionshipStarted must not re-emit attempt 1
        # for a battle the retry sweeper owns or that exhausted
        # its attempts (that would bypass the cap after a runner
        # restart forgets its dedupe).
        for status in ('retrying', 'failed', 'finished'):
            listener = ChampionshipKafkaListener(
                MagicMock(), MagicMock(), MagicMock(),
                recorder=MagicMock(
                    side_effect=[MagicMock(status='started'),
                                 MagicMock(status=status)]))
            listener._handle_event(
                ChampionshipEvent.championship_started(
                    uuid4(), [uuid4(), uuid4()]))
            listener._producer.send.assert_not_called()
