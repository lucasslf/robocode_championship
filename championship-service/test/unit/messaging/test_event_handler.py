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
