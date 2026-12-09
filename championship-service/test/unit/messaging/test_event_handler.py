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

    def test_started_for_deleted_championship_sends_nothing(self):
        # Deleted before Started was consumed: emitting its
        # battles would run a ladder the janitor removed.
        championship_id = uuid4()
        robots = [uuid4(), uuid4()]
        recorder = MagicMock(
            return_value=MagicMock(status='deleted'))
        listener = ChampionshipKafkaListener(
            MagicMock(), MagicMock(), MagicMock(),
            recorder=recorder)
        listener._handle_event(
            ChampionshipEvent.championship_started(
                championship_id, robots))
        listener._producer.send.assert_not_called()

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


_TEST_PRIVATE_KEYS = {
    'championship-service': 'Y0KN1cE5ECLLP9UvB_NFgvFIMOf-jdgapWm7SAMDuD8',
    'battle-service': 'qUee1F3KNaqKV478qV8V9ekJuPRh1uMrY527VfV8tmA',
    'robot-service': '1xyTLIdN55vuZv_gSqXY3vTkYHasY4TgA5Yf6N_1fMU',
}


def _signed_msg(payload, key_id):
    # Issue #83/F3: the live listener verifies Ed25519 headers
    # raw payload bytes before trusting it, so supervision tests
    # feed it signed byte messages like real producers emit.
    from championship_service.infra.event_signing import sign_headers
    from championship_service.utils.serializer import dumps
    raw = dumps(payload).encode('utf-8')
    return _Msg(raw, sign_headers(
        raw, key_id=key_id,
        private_key=_TEST_PRIVATE_KEYS[key_id]))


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
        from championship_service.domain import results
        monkeypatch.setattr(
            results, 'battle_progress_snapshot',
            lambda: {'status': 'ok', 'pending': 0})
        response = client.get('/health')
        assert response.status_code == 200
        body = response.get_json()
        assert body['status'] == 'ok'
        assert body['consumer']['messages_processed'] == 7
        assert body['battle_progress']['pending'] == 0

        # Battle stall (phantom pendings, finishes stopped) 503s
        # so the host monitor alerts.
        monkeypatch.setattr(
            results, 'battle_progress_snapshot',
            lambda: {'status': 'stall', 'pending': 8})
        response = client.get('/health')
        assert response.status_code == 503
        assert response.get_json()['status'] == 'battle_stall'


class TestStartedReplayIdempotence:
    """Issue #150: retry/redelivery/replay of ChampionshipStarted
    must not duplicate private-ladder battles, and send failures
    must surface into the supervised retry."""

    def _started(self, championship_id=None, robots=None, **kwargs):
        return ChampionshipEvent.championship_started(
            championship_id or uuid4(),
            robots or [uuid4(), uuid4(), uuid4()], **kwargs)

    def _sent_battle_ids(self, listener):
        return [call[0][0].battle_id
                for call in listener._producer.send.call_args_list]

    def test_redelivery_emits_same_battle_ids(self):
        event = self._started()
        listener = _listener()
        listener._handle_event(event)
        first = self._sent_battle_ids(listener)
        listener._producer.send.reset_mock()
        listener._handle_event(event)
        assert self._sent_battle_ids(listener) == first
        assert len(set(first)) == 3

    def test_entry_order_does_not_mint_new_battles(self):
        championship_id = uuid4()
        entries = [{'entry_id': str(uuid4())},
                   {'entry_id': str(uuid4())}]
        listener = _listener()
        listener._handle_event(self._started(
            championship_id, entries=entries))
        listener._handle_event(self._started(
            championship_id, entries=list(reversed(entries))))
        ids = self._sent_battle_ids(listener)
        assert ids[0] == ids[1]

    def test_battles_per_pairing_get_distinct_stable_ids(self):
        event = self._started(robots=[uuid4(), uuid4()],
                              battles_per_pairing=3)
        listener = _listener()
        listener._handle_event(event)
        listener._handle_event(event)
        ids = self._sent_battle_ids(listener)
        assert len(set(ids)) == 3
        assert ids[:3] == ids[3:]

    def test_send_failure_mid_loop_retry_creates_no_duplicates(self):
        # Broker hiccup on pairing 2 of 3: the handler raises, the
        # supervised retry re-runs it, and the union of emitted
        # battle ids is still exactly the 3 pairings.
        event = self._started()
        listener = _listener()
        sent = []
        attempts = {'count': 0}

        def flaky_send(battle):
            attempts['count'] += 1
            if attempts['count'] == 2:
                raise RuntimeError('broker down')
            sent.append(battle.battle_id)

        listener._producer.send.side_effect = flaky_send
        try:
            listener._handle_event(event)
            raise AssertionError('send failure must surface')
        except RuntimeError:
            pass
        listener._handle_event(event)  # supervised retry
        assert len(set(sent)) == 3

    def test_finished_battles_not_reemitted_on_replay(self):
        from types import SimpleNamespace
        recorder = MagicMock(side_effect=lambda event: (
            SimpleNamespace(status='finished')
            if event.event == 'BattleCreated' else None))
        listener = ChampionshipKafkaListener(
            MagicMock(), MagicMock(), MagicMock(), recorder=recorder)
        listener._handle_event(self._started())
        listener._producer.send.assert_not_called()

    def test_pending_battles_still_emitted(self):
        from types import SimpleNamespace
        recorder = MagicMock(side_effect=lambda event: (
            SimpleNamespace(status='pending')
            if event.event == 'BattleCreated' else None))
        listener = ChampionshipKafkaListener(
            MagicMock(), MagicMock(), MagicMock(), recorder=recorder)
        listener._handle_event(self._started())
        assert listener._producer.send.call_count == 3

    def test_oversized_started_rejected_by_bounds(self):
        from championship_service.messaging.championship_event_handler import (  # noqa: E501
            _within_bounds)
        base = {'event': 'ChampionshipStarted'}
        assert _within_bounds({**base, 'robots': ['x'] * 3})
        # entries over the cap
        assert not _within_bounds(
            {**base, 'entries': [{'entry_id': 'x'}] * 33})
        # battles_per_pairing over the cap / wrong type
        assert not _within_bounds(
            {**base, 'robots': ['a', 'b'], 'battles_per_pairing': 11})
        assert not _within_bounds(
            {**base, 'robots': ['a', 'b'], 'battles_per_pairing': 'x'})
        assert not _within_bounds(
            {**base, 'robots': ['a', 'b'], 'battles_per_pairing': True})
        # total battles over the cap: 32 entries x 1 = 496 ok,
        # x 2 = 992 not ok
        assert _within_bounds({**base, 'robots': ['x'] * 32})
        assert not _within_bounds(
            {**base, 'robots': ['x'] * 32, 'battles_per_pairing': 2})
        # non-list shapes
        assert not _within_bounds({**base, 'entries': 'nope'})
        assert not _within_bounds({**base, 'robots': 'nope'})


class TestProducerAwaitDelivery:
    """Issue #150: producer.send blocks on the delivery future."""

    def _producer(self):
        from championship_service.infra.kafka import (
            ChampionshipKafkaProducer)
        return ChampionshipKafkaProducer.__new__(
            ChampionshipKafkaProducer)

    def test_send_awaits_future(self):
        from unittest.mock import patch
        future = MagicMock()
        future.get.return_value = 'metadata'
        with patch('championship_service.infra.kafka.KafkaProducer.send',
                   return_value=future):
            result = self._producer().send(
                ChampionshipEvent.championship_started(uuid4(), []))
        assert result == 'metadata'
        future.get.assert_called_once()
        assert future.get.call_args.kwargs['timeout'] > 0

    def test_delivery_failure_raises_to_caller(self):
        from unittest.mock import patch
        import pytest
        future = MagicMock()
        future.get.side_effect = RuntimeError('delivery failed')
        with patch('championship_service.infra.kafka.KafkaProducer.send',
                   return_value=future):
            with pytest.raises(RuntimeError, match='delivery failed'):
                self._producer().send(
                    ChampionshipEvent.championship_started(uuid4(), []))
