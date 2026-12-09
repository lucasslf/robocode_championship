from unittest.mock import MagicMock
from uuid import uuid4

import robot_service.messaging.championship as championship_messaging
from robot_service.messaging.championship import ChampionshipKafkaConsumer


def _consumer():
    # The consumer thread is never started; the mocks stand in for the
    # Kafka consumer and the Flask app the handler needs for its context.
    return ChampionshipKafkaConsumer(MagicMock(), MagicMock())


def _event(championship_id, robots=None):
    event = {'championship_id': str(championship_id)}
    if robots is not None:
        event['robots'] = [str(robot_id) for robot_id in robots]
    return event


class TestHandleChampionshipCreated:

    def test_missing_championship_id_sends_nothing(self, monkeypatch):
        mocked_sender = MagicMock()
        monkeypatch.setattr(
            championship_messaging, 'championship_message_sender', mocked_sender
        )
        mocked_check = MagicMock()
        monkeypatch.setattr(
            championship_messaging.robot, 'check_robots_existence', mocked_check
        )

        _consumer()._handle_championship_created({})

        mocked_sender.send.assert_not_called()
        mocked_check.assert_not_called()

    def test_missing_robots_invalidates(self, monkeypatch):
        mocked_sender = MagicMock()
        monkeypatch.setattr(
            championship_messaging, 'championship_message_sender', mocked_sender
        )
        championship_id = uuid4()

        _consumer()._handle_championship_created(_event(championship_id))

        mocked_sender.send.assert_called_once()
        sent = mocked_sender.send.call_args[0][0]
        assert sent.event == 'ChampionshipInvalidated'
        assert sent.championship_id == str(championship_id)

    def test_one_robot_invalidates(self, monkeypatch):
        mocked_sender = MagicMock()
        monkeypatch.setattr(
            championship_messaging, 'championship_message_sender', mocked_sender
        )
        championship_id = uuid4()

        _consumer()._handle_championship_created(_event(championship_id, [uuid4()]))

        mocked_sender.send.assert_called_once()
        assert mocked_sender.send.call_args[0][0].event == 'ChampionshipInvalidated'

    def test_all_robots_exist_validates(self, monkeypatch):
        mocked_sender = MagicMock()
        monkeypatch.setattr(
            championship_messaging, 'championship_message_sender', mocked_sender
        )
        mocked_check = MagicMock(return_value=True)
        monkeypatch.setattr(
            championship_messaging.robot, 'check_robots_existence', mocked_check
        )
        championship_id = uuid4()

        _consumer()._handle_championship_created(
            _event(championship_id, [uuid4(), uuid4()])
        )

        mocked_check.assert_called_once()
        mocked_sender.send.assert_called_once()
        assert mocked_sender.send.call_args[0][0].event == 'ChampionshipValidated'

    def test_missing_robot_invalidates(self, monkeypatch):
        mocked_sender = MagicMock()
        monkeypatch.setattr(
            championship_messaging, 'championship_message_sender', mocked_sender
        )
        mocked_check = MagicMock(return_value=False)
        monkeypatch.setattr(
            championship_messaging.robot, 'check_robots_existence', mocked_check
        )
        championship_id = uuid4()

        _consumer()._handle_championship_created(
            _event(championship_id, [uuid4(), uuid4()])
        )

        mocked_check.assert_called_once()
        mocked_sender.send.assert_called_once()
        assert mocked_sender.send.call_args[0][0].event == 'ChampionshipInvalidated'


    def test_two_versions_of_one_robot_validates(self, monkeypatch):
        mocked_sender = MagicMock()
        monkeypatch.setattr(
            championship_messaging, 'championship_message_sender', mocked_sender
        )
        mocked_check = MagicMock(return_value=True)
        monkeypatch.setattr(
            championship_messaging.robot, 'check_robots_existence', mocked_check
        )
        championship_id, robot_id = uuid4(), uuid4()
        event = _event(championship_id, [robot_id])
        event['entries'] = [
            {'entry_id': str(uuid4()), 'robot_id': str(robot_id)},
            {'entry_id': str(uuid4()), 'robot_id': str(robot_id)},
        ]

        _consumer()._handle_championship_created(event)

        mocked_check.assert_called_once_with([robot_id])
        assert mocked_sender.send.call_args[0][0].event == 'ChampionshipValidated'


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
    # Issue #83/F3: the consumer verifies Ed25519 headers
    # payload bytes before trusting it.
    from robot_service.infra.event_signing import sign_headers
    from robot_service.utils.serializer import dumps
    raw = dumps(payload).encode('utf-8')
    return _Msg(raw, sign_headers(
        raw, key_id=key_id,
        private_key=_TEST_PRIVATE_KEYS[key_id]))


class TestSupervision:
    def test_poison_message_skipped_consumer_survives(self, monkeypatch):
        app = MagicMock()
        app.app_context.return_value.__enter__ = MagicMock(return_value=None)
        app.app_context.return_value.__exit__ = MagicMock(return_value=False)
        consumer = ChampionshipKafkaConsumer(
            [_signed_msg({'event': 'ChampionshipCreated',
                          'championship_id': str(uuid4()),
                          'robots': [str(uuid4()), str(uuid4())]},
                         'championship-service'),
             _signed_msg({'event': 'SomethingElse'},
                         'championship-service')],
            app, sleep_fn=lambda seconds: None)
        # Handler always raises: poison, skipped after retries; the
        # next message still processes.
        monkeypatch.setattr(
            consumer, '_handle_championship_created',
            MagicMock(side_effect=RuntimeError('poison')))
        consumer.run()
        health = consumer.health_snapshot()
        assert health['messages_skipped'] == 1
        assert health['messages_processed'] == 1
        assert health['last_message_at'] is not None
