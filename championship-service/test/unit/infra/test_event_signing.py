"""Issue #83/F3: forged/unsigned/replayed Kafka events rejected.

Producers sign with per-service Ed25519 private keys; consumers
hold only public keys, so holding the verify ring (or another
service's private key) cannot forge a BattleFinished.
"""
import json
import logging
import time
from types import SimpleNamespace
from unittest.mock import MagicMock
from uuid import uuid4

import pytest

from championship_service.infra.event_signing import (
    parse_keys, parse_public_keys, sign_headers, verify_event)
from championship_service.messaging.championship_event_handler import (
    ChampionshipKafkaListener)

# Throwaway test keypairs (same seeds as test/conftest.py).
PRIVATE_KEYS = {
    'championship-service': 'Y0KN1cE5ECLLP9UvB_NFgvFIMOf-jdgapWm7SAMDuD8',
    'battle-service': 'qUee1F3KNaqKV478qV8V9ekJuPRh1uMrY527VfV8tmA',
    'battle-service/v2': 'J19UiWW1r7Jmf9yAFyfO3maBLh8QJbBegluuDoIpZ-s',
    'robot-service': '1xyTLIdN55vuZv_gSqXY3vTkYHasY4TgA5Yf6N_1fMU',
}
PUBLIC_RING = (
    'championship-service=-UpNiIplEoMmBeml6OJ94m6IsNeas2GziwFPap0GcbQ,'
    'battle-service=iNhAJHirWmbV2dUQzSisxOCuOk_7coF0-tPBkgawX7s,'
    'robot-service=lVGbjddBjFjMyqGknJgVErCEM-Y6jyi9V9h-_q6IH8A')
LEGACY_KEYS = ('championship-service=championship-secret-000000000,'
               'battle-service=battle-secret-000000000000000,'
               'robot-service=robot-secret-0000000000000000')


@pytest.fixture(autouse=True)
def signing_env(monkeypatch):
    # Simulate battle-service as the producer under test.
    monkeypatch.setenv('EVENT_SIGNING_PRIVATE_KEY',
                       PRIVATE_KEYS['battle-service'])
    monkeypatch.setenv('EVENT_VERIFY_PUBLIC_KEYS', PUBLIC_RING)
    monkeypatch.setenv('EVENT_SIGNING_KEY_ID', 'battle-service')
    monkeypatch.delenv('EVENT_SIGNING_KEYS', raising=False)
    monkeypatch.setenv('EVENT_SIGNING_ALLOW_LEGACY_HMAC', 'false')
    monkeypatch.delenv('EVENT_SIGNING_MAX_AGE_SECONDS',
                       raising=False)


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


def test_wrong_producer_key_rejected():
    # Championship key cannot forge BattleFinished, even though
    # its signature is valid for its own key id.
    payload = _battle_finished()
    headers = sign_headers(
        payload, key_id='championship-service',
        private_key=PRIVATE_KEYS['championship-service'])
    assert not verify_event('BattleFinished', payload, headers)


def test_forge_with_wrong_private_key_rejected():
    # F3 core: a compromised robot-service holds its own private
    # key and the public ring. Signing as battle-service with
    # the robot key must not verify against battle's public key.
    payload = _battle_finished()
    headers = sign_headers(
        payload, key_id='battle-service',
        private_key=PRIVATE_KEYS['robot-service'])
    assert not verify_event('BattleFinished', payload, headers)


def test_out_of_bounds_score_rejected_even_when_signed():
    payload = _battle_finished(score='999999999')
    listener, recorder = _listener()
    listener.handle_message(SimpleNamespace(
        value=payload, headers=sign_headers(payload)))
    recorder.assert_not_called()


def test_rotation_key_id_accepted(monkeypatch):
    monkeypatch.setenv(
        'EVENT_VERIFY_PUBLIC_KEYS',
        PUBLIC_RING + ',battle-service/v2='
        'jFyyBbdH-b0Xb65w-2_XLz7C_Dfg41zG8v7TM_9oycQ')
    payload = _battle_finished()
    headers = sign_headers(
        payload, key_id='battle-service/v2',
        private_key=PRIVATE_KEYS['battle-service/v2'])
    assert verify_event('BattleFinished', payload, headers)


def test_replayed_event_outside_window_rejected():
    payload = _battle_finished()
    signed_at = int(time.time()) - 49 * 60 * 60  # default max 48h
    headers = sign_headers(payload, now=signed_at)
    assert not verify_event('BattleFinished', payload, headers)
    # Same headers inside the window verify (redelivery is fine).
    assert verify_event('BattleFinished', payload, headers,
                        now=signed_at + 60)


def test_future_timestamp_rejected():
    payload = _battle_finished()
    headers = sign_headers(payload, now=int(time.time()) + 3600)
    assert not verify_event('BattleFinished', payload, headers)


def test_tampered_timestamp_rejected():
    # Timestamp/nonce are inside the signed bytes.
    payload = _battle_finished()
    headers = [
        (name, str(int(value) + 10).encode()
         if name == 'x-event-timestamp' else value)
        for name, value in sign_headers(payload)]
    assert not verify_event('BattleFinished', payload, headers)


def test_legacy_hmac_rejected_by_default(monkeypatch):
    monkeypatch.setenv('EVENT_SIGNING_KEYS', LEGACY_KEYS)
    monkeypatch.delenv('EVENT_SIGNING_PRIVATE_KEY')
    monkeypatch.setenv('EVENT_SIGNING_ALLOW_LEGACY_HMAC', 'true')
    payload = _battle_finished()
    headers = sign_headers(payload)  # legacy, flag on
    monkeypatch.setenv('EVENT_SIGNING_ALLOW_LEGACY_HMAC', 'false')
    assert not verify_event('BattleFinished', payload, headers)


def test_legacy_hmac_accepted_only_with_explicit_flag(monkeypatch):
    monkeypatch.setenv('EVENT_SIGNING_KEYS', LEGACY_KEYS)
    monkeypatch.delenv('EVENT_SIGNING_PRIVATE_KEY')
    monkeypatch.setenv('EVENT_SIGNING_ALLOW_LEGACY_HMAC', 'true')
    payload = _battle_finished()
    assert verify_event(
        'BattleFinished', payload, sign_headers(payload))
    # Pre-F3 producers sent no alg header at all; same gate.
    old_style = [(name, value) for name, value in sign_headers(payload)
                 if name != 'x-event-signature-alg']
    assert verify_event('BattleFinished', payload, old_style)
    monkeypatch.setenv('EVENT_SIGNING_ALLOW_LEGACY_HMAC', 'false')
    assert not verify_event('BattleFinished', payload, old_style)


def test_signing_without_private_key_or_flag_fails(monkeypatch):
    monkeypatch.delenv('EVENT_SIGNING_PRIVATE_KEY')
    with pytest.raises(ValueError):
        sign_headers(_battle_finished())


def test_parse_keys_rejects_short_secret():
    with pytest.raises(ValueError):
        parse_keys('battle-service=short')


def test_parse_public_keys_rejects_bad_key():
    with pytest.raises(ValueError):
        parse_public_keys('battle-service=not-a-32-byte-key')


def test_cross_language_signature_vector():
    # Same fixed vector as battle-service EventSigningTest:
    # Ed25519 is deterministic, so Python and Java must produce
    # byte-identical headers for the same inputs.
    payload = b'{"event":"BattleFinished","score":"9999"}'
    headers = dict(sign_headers(
        payload, key_id='battle-service',
        private_key=PRIVATE_KEYS['battle-service'],
        now=1700000000, nonce='AAECAwQFBgcICQoLDA0ODw'))
    assert headers['x-event-signature'] == (
        b'l_h7ilLjqkxmztH9IntJmjSvkzLk2LxEm8TlgiPCEu1yb55xVDC9w'
        b'XbV2j8lI8xJSpAS9SeXxYqWYTM4i5p2AQ')
    assert verify_event(
        'BattleFinished', payload, list(headers.items()),
        now=1700000000)
