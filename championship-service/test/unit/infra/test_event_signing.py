"""Issue #83: forged/unsigned Kafka events are rejected."""
import json
import logging
from types import SimpleNamespace
from unittest.mock import MagicMock
from uuid import uuid4

import pytest

from championship_service.infra.event_signing import (
    parse_keys, sign_headers, verify_event)
from championship_service.messaging.championship_event_handler import (
    ChampionshipKafkaListener)

KEYS = ('championship-service=championship-secret-000000000,'
        'battle-service=battle-secret-000000000000000,'
        'robot-service=robot-secret-0000000000000000')


@pytest.fixture(autouse=True)
def signing_env(monkeypatch):
    monkeypatch.setenv('EVENT_SIGNING_KEYS', KEYS)
    monkeypatch.setenv('EVENT_SIGNING_KEY_ID', 'battle-service')


def _battle_finished(score='9999'):
    return json.dumps({
        'id': str(uuid4()), 'battle_id': str(uuid4()),
        'championship_id': str(uuid4()),
        'robot_1': str(uuid4()), 'robot_2': str(uuid4()),
        'battle_result_robot_1': {'score': score},
        'battle_result_robot_2': {'score': '0'},
        'event': 'BattleFinished',
        'created_at': '2026-12-04T00:00:00+00:00',
    }).encode()


def _listener():
    recorder = MagicMock()
    app = MagicMock()
    app.app_context.return_value.__enter__ = MagicMock()
    app.app_context.return_value.__exit__ = MagicMock()
    listener = ChampionshipKafkaListener(
        MagicMock(), MagicMock(), app, recorder=recorder)
    return listener, recorder


def test_signed_battle_finished_accepted():
    payload = _battle_finished()
    listener, recorder = _listener()
    listener.handle_message(SimpleNamespace(
        value=payload, headers=sign_headers(payload)))
    recorder.assert_called_once()


def test_forged_battle_finished_rejected_and_logged(caplog):
    payload = _battle_finished()
    listener, recorder = _listener()
    with caplog.at_level(logging.WARNING):
        listener.handle_message(SimpleNamespace(
            value=payload, headers=[]))
    recorder.assert_not_called()
    assert 'REJECTED BattleFinished' in caplog.text


def test_tampered_payload_rejected():
    payload = _battle_finished(score='10')
    headers = sign_headers(payload)
    tampered = _battle_finished(score='9999')
    assert not verify_event('BattleFinished', tampered, headers)


def test_wrong_producer_key_rejected(monkeypatch):
    # Championship key cannot forge BattleFinished.
    monkeypatch.setenv('EVENT_SIGNING_KEY_ID', 'championship-service')
    payload = _battle_finished()
    assert not verify_event(
        'BattleFinished', payload, sign_headers(payload))


def test_out_of_bounds_score_rejected_even_when_signed():
    payload = _battle_finished(score='999999999')
    listener, recorder = _listener()
    listener.handle_message(SimpleNamespace(
        value=payload, headers=sign_headers(payload)))
    recorder.assert_not_called()


def test_rotation_key_id_accepted(monkeypatch):
    monkeypatch.setenv(
        'EVENT_SIGNING_KEYS',
        KEYS + ',battle-service/v2=battle-secret-v2-00000000000')
    monkeypatch.setenv('EVENT_SIGNING_KEY_ID', 'battle-service/v2')
    payload = _battle_finished()
    assert verify_event(
        'BattleFinished', payload, sign_headers(payload))


def test_parse_keys_rejects_short_secret():
    with pytest.raises(ValueError):
        parse_keys('battle-service=short')
