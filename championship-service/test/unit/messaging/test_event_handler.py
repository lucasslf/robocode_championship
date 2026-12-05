from datetime import datetime, timezone
from unittest.mock import MagicMock
from uuid import uuid4

from championship_service.data.events import BattleEvent, ChampionshipEvent, decode_message
from championship_service.messaging.championship_event_handler import (
    ChampionshipKafkaListener,
    _get_pairings,
)


def _listener():
    # The listener thread is never started; the mocks stand in for the
    # Kafka consumer, producer and Flask app.
    return ChampionshipKafkaListener(MagicMock(), MagicMock(), MagicMock())


class TestGetPairings:

    def test_no_robots(self):
        assert _get_pairings([]) == []

    def test_one_robot(self):
        assert _get_pairings([uuid4()]) == []

    def test_two_robots(self):
        a, b = uuid4(), uuid4()
        assert _get_pairings([a, b]) == [(a, b)]

    def test_three_robots(self):
        a, b, c = uuid4(), uuid4(), uuid4()
        assert _get_pairings([a, b, c]) == [(a, b), (a, c), (b, c)]

    def test_four_robots(self):
        robots = [uuid4() for _ in range(4)]
        pairs = _get_pairings(robots)
        assert len(pairs) == 6
        assert len(set(pairs)) == 6


class TestHandleEvent:

    def test_started_creates_one_battle_per_pair(self):
        championship_id = uuid4()
        robots = [uuid4(), uuid4(), uuid4()]
        listener = _listener()

        listener._handle_event(
            ChampionshipEvent.championship_started(championship_id, robots)
        )

        producer = listener._producer
        assert producer.send.call_count == 3
        sent_pairs = {
            (call[0][0].robot_1, call[0][0].robot_2)
            for call in producer.send.call_args_list
        }
        assert sent_pairs == {(robots[0], robots[1]), (robots[0], robots[2]),
                              (robots[1], robots[2])}
        for call in producer.send.call_args_list:
            battle = call[0][0]
            assert battle.event == 'BattleCreated'
            assert battle.championship_id == championship_id

    def test_started_with_entries_repeats_pairings(self):
        # Slice 5: finite private ladder, 2 battles per pairing,
        # entry ids + jar URLs travel with BattleCreated.
        championship_id = uuid4()
        entries = [
            {'entry_id': str(uuid4()), 'robot_name': 'A',
             'jar_sha256': 'a' * 64,
             'url': 'http://robot-service:8080/_uploads/robots/A_1.0.jar'},
            {'entry_id': str(uuid4()), 'robot_name': 'B',
             'jar_sha256': 'b' * 64,
             'url': 'http://robot-service:8080/_uploads/robots/B_2.0.jar'},
        ]
        listener = _listener()

        listener._handle_event(
            ChampionshipEvent.championship_started(
                championship_id, [uuid4(), uuid4()],
                entries=entries, battles_per_pairing=2)
        )

        assert listener._producer.send.call_count == 2
        for call in listener._producer.send.call_args_list:
            battle = call[0][0]
            assert str(battle.robot_1) == entries[0]['entry_id']
            assert str(battle.robot_2) == entries[1]['entry_id']
            assert battle.robot_1_url == entries[0]['url']
            assert battle.robot_2_url == entries[1]['url']
            assert battle.robot_1_jar_sha256 == 'a' * 64
            assert battle.robot_2_jar_sha256 == 'b' * 64

    def test_battle_finished_sends_nothing(self):
        listener = _listener()
        finished = BattleEvent(
            id=uuid4(),
            battle_id=uuid4(),
            championship_id=uuid4(),
            robot_1=uuid4(),
            robot_2=uuid4(),
            battle_result_robot_1={'robot_name': 'A'},
            battle_result_robot_2={'robot_name': 'B'},
            created_at=datetime.now(timezone.utc),
            event='BattleFinished',
        )

        listener._handle_event(finished)

        listener._producer.send.assert_not_called()


class TestDecodeMessage:

    def test_battle_finished_keeps_robot_results_separate(self):
        # Regression test for the Phase 2 decode bug, which read
        # battle_result_robot_2 from the battle_result_robot_1 key.
        message = {
            'id': str(uuid4()),
            'battle_id': str(uuid4()),
            'championship_id': str(uuid4()),
            'robot_1': str(uuid4()),
            'robot_2': str(uuid4()),
            'battle_result_robot_1': {'robot_name': 'SmokeBotA', 'score': 7531},
            'battle_result_robot_2': {'robot_name': 'SmokeBotB', 'score': 6137},
            'created_at': datetime.now(timezone.utc).isoformat(),
            'event': 'BattleFinished',
        }

        event = decode_message(message)

        assert isinstance(event, BattleEvent)
        assert event.battle_result_robot_1['robot_name'] == 'SmokeBotA'
        assert event.battle_result_robot_2['robot_name'] == 'SmokeBotB'

    def test_battle_created_without_hashes_decodes(self):
        # Pre-slice-3 events carry no jar hashes.
        message = {
            'id': str(uuid4()), 'battle_id': str(uuid4()),
            'championship_id': str(uuid4()), 'robot_1': str(uuid4()),
            'robot_2': str(uuid4()),
            'created_at': datetime.now(timezone.utc).isoformat(),
            'event': 'BattleCreated',
        }
        event = decode_message(message)
        assert event.robot_1_jar_sha256 is None
        assert event.robot_2_jar_sha256 is None

    def test_unknown_event_returns_none(self):
        assert decode_message({'event': 'SomethingElse'}) is None

    def test_malformed_message_returns_none(self):
        assert decode_message({}) is None


class TestBattleTopicRouting:
    """Slice 4: BattleCreated travels on the partitioned battles
    topic; the handler records the pending battle itself since its
    listener no longer sees BattleCreated come back."""

    def test_started_records_each_battle_created(self):
        recorder = MagicMock()
        listener = ChampionshipKafkaListener(
            MagicMock(), MagicMock(), MagicMock(), recorder=recorder)
        listener._handle_event(ChampionshipEvent.championship_started(
            uuid4(), [uuid4(), uuid4()]))
        recorded = [call[0][0].event
                    for call in recorder.call_args_list]
        assert recorded == ['ChampionshipStarted', 'BattleCreated']

    def test_producer_routes_battle_created_to_battles_topic(self):
        from unittest.mock import patch
        from championship_service.infra.kafka import (
            ChampionshipKafkaProducer)
        producer = ChampionshipKafkaProducer.__new__(
            ChampionshipKafkaProducer)
        battle = BattleEvent.battle_created(uuid4(), uuid4(), uuid4())
        other = ChampionshipEvent.championship_started(uuid4(), [])
        with patch('championship_service.infra.kafka.KafkaProducer.send') as send:
            producer.send(battle)
            producer.send(other)
        topics = [call[0][0] for call in send.call_args_list]
        assert topics == ['robot-championship.battles',
                          'robot-championship.championships']


class _Msg:
    def __init__(self, value, headers=None):
        self.value = value
        self.headers = headers or []


def _signed_msg(payload, key_id):
    # Issue #83: the live listener verifies HMAC headers over the
    # raw payload bytes before trusting it, so supervision tests
    # feed it signed byte messages like real producers emit.
    from championship_service.infra.event_signing import sign_headers
    from championship_service.utils.serializer import dumps
    raw = dumps(payload).encode('utf-8')
    return _Msg(raw, sign_headers(raw, key_id=key_id))


class TestSupervision:
    """Adversarial review: one poison message must not kill the
    consumer thread; loop failures restart with backoff; health
    reflects liveness."""

    def _supervised_listener(self, messages, recorder=None):
        from unittest.mock import MagicMock
        app = MagicMock()
        app.app_context.return_value.__enter__ = MagicMock(return_value=None)
        app.app_context.return_value.__exit__ = MagicMock(return_value=False)
        listener = ChampionshipKafkaListener(
            messages, MagicMock(), app, recorder=recorder,
            sleep_fn=lambda seconds: None)
        return listener

    def test_poison_message_skipped_consumer_survives(self):
        good = {
            'id': str(uuid4()), 'battle_id': str(uuid4()),
            'championship_id': str(uuid4()), 'robot_1': str(uuid4()),
            'robot_2': str(uuid4()),
            'battle_result_robot_1': {'robot_name': 'A', 'score': 10},
            'battle_result_robot_2': {'robot_name': 'B', 'score': 5},
            'created_at': datetime.now(timezone.utc).isoformat(),
            'event': 'BattleFinished',
        }
        # Handler raises for the first message every attempt (poison),
        # then the good message must still be processed.
        calls = []

        def recorder(event):
            calls.append(event.event)
            if len(calls) <= 3:
                raise RuntimeError('poison')

        listener = self._supervised_listener(
            [_signed_msg(good, 'battle-service'),
             _signed_msg(good, 'battle-service')],
            recorder=recorder)
        listener.run()

        health = listener.health_snapshot()
        assert health['messages_skipped'] == 1
        assert health['messages_processed'] == 1
        assert health['last_message_at'] is not None
        assert health['last_error'] is not None

    def test_loop_failure_restarts_with_backoff(self):
        sleeps = []
        good = {
            'id': str(uuid4()), 'battle_id': str(uuid4()),
            'championship_id': str(uuid4()), 'robot_1': str(uuid4()),
            'robot_2': str(uuid4()),
            'created_at': datetime.now(timezone.utc).isoformat(),
            'event': 'BattleCreated',
        }

        class FlakyConsumer:
            def __iter__(self):
                raise RuntimeError('kafka down')

        from unittest.mock import MagicMock
        app = MagicMock()
        app.app_context.return_value.__enter__ = MagicMock(return_value=None)
        app.app_context.return_value.__exit__ = MagicMock(return_value=False)
        listener = ChampionshipKafkaListener(
            FlakyConsumer(), MagicMock(), app,
            consumer_factory=lambda: [
                _signed_msg(good, 'championship-service')],
            sleep_fn=sleeps.append)
        # Second iteration uses the factory consumer; stop after it
        # exhausts by clearing the factory via recorder side effect.
        def recorder(event):
            listener._consumer_factory = None
        listener._recorder = recorder
        listener.run()

        health = listener.health_snapshot()
        assert health['restarts'] >= 1
        assert sleeps and sleeps[0] == listener.INITIAL_BACKOFF_SECONDS
        assert health['messages_processed'] == 1


class TestHealthRoute:
    def test_health_reflects_consumer_liveness(self, monkeypatch):
        from flask import Flask
        from championship_service.infra import kafka, web
        app = Flask(__name__)
        web.init_web(app)
        client = app.test_client()

        monkeypatch.setattr(kafka, 'active_listener', None)
        response = client.get('/health')
        assert response.status_code == 503
        assert response.get_json()['status'] == 'consumer_down'

        fake = MagicMock()
        fake.health_snapshot.return_value = {
            'alive': True, 'messages_processed': 7,
            'messages_skipped': 1, 'restarts': 2,
            'last_message_at': '2026-12-04T00:00:00+00:00',
        }
        monkeypatch.setattr(kafka, 'active_listener', fake)
        response = client.get('/health')
        assert response.status_code == 200
        body = response.get_json()
        assert body['status'] == 'ok'
        assert body['consumer']['messages_processed'] == 7
