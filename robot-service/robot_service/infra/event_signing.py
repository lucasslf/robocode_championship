"""HMAC signing for Kafka events (issue #83).

Kafka itself is unauthenticated, so producers sign the raw payload
bytes and consumers verify before acting. The signature travels in
Kafka headers (``x-event-key-id`` / ``x-event-signature``), never in
the payload, so no cross-language JSON canonicalisation is needed.

Keys: ``EVENT_SIGNING_KEYS`` is a comma-separated key ring,
``key-id=secret`` pairs. Each service signs with its own key id
(``EVENT_SIGNING_KEY_ID``) and verifies against the whole ring.
Key ids are ``<service>`` or ``<service>/<version>``; a consumer
only accepts an event from the service authorised to produce that
event type, so one service's key cannot forge another's events.

Rotation: add ``<service>/v2=<new secret>`` to the ring everywhere,
flip that producer's ``EVENT_SIGNING_KEY_ID`` to the v2 id, then
drop the old entry. Secrets come from the host .env in production
(sourced from SSM, like AUTH_SECRET_KEY); compose carries clearly
labelled dev-only defaults for local/smoke use.
"""

import hashlib
import hmac
import logging
import os

logger = logging.getLogger(__name__)

KEY_ID_HEADER = 'x-event-key-id'
SIGNATURE_HEADER = 'x-event-signature'

# Which service may produce each event type.
EVENT_PRODUCERS = {
    'BattleCreated': 'championship-service',
    'BattleFinished': 'battle-service',
    'BattleFailed': 'battle-service',
    'RobotCreated': 'robot-service',
    'ChampionshipCreated': 'championship-service',
    'ChampionshipStarted': 'championship-service',
    'ChampionshipFinished': 'championship-service',
    'ChampionshipDeleted': 'championship-service',
    'ChampionshipValidated': 'robot-service',
    'ChampionshipInvalidated': 'robot-service',
}

_MIN_SECRET_LEN = 16


def parse_keys(raw=None):
    """Parse EVENT_SIGNING_KEYS into {key_id: secret bytes}."""
    if raw is None:
        raw = os.environ.get('EVENT_SIGNING_KEYS', '')
    keys = {}
    for pair in raw.split(','):
        pair = pair.strip()
        if not pair:
            continue
        key_id, sep, secret = pair.partition('=')
        key_id, secret = key_id.strip(), secret.strip()
        if not sep or not key_id or len(secret) < _MIN_SECRET_LEN:
            raise ValueError(
                'EVENT_SIGNING_KEYS entries must be key-id=secret '
                f'with a secret of at least {_MIN_SECRET_LEN} chars')
        keys[key_id] = secret.encode('utf-8')
    return keys


def _signature(secret, payload):
    return hmac.new(secret, payload, hashlib.sha256).hexdigest()


def sign_headers(payload, key_id=None, keys=None):
    """Headers signing payload bytes with this service's key.

    Raises ValueError when signing is not configured: producers
    must fail loudly rather than emit unsigned events consumers
    will (correctly) reject.
    """
    keys = parse_keys() if keys is None else keys
    key_id = key_id or os.environ.get('EVENT_SIGNING_KEY_ID', '')
    secret = keys.get(key_id)
    if secret is None:
        raise ValueError(
            f'EVENT_SIGNING_KEY_ID {key_id!r} has no key in '
            'EVENT_SIGNING_KEYS; refusing to emit unsigned event')
    return [
        (KEY_ID_HEADER, key_id.encode('utf-8')),
        (SIGNATURE_HEADER, _signature(secret, payload).encode('utf-8')),
    ]


def _header_map(headers):
    result = {}
    for name, value in headers or []:
        if isinstance(value, bytes):
            value = value.decode('utf-8', 'replace')
        result[name] = value
    return result


def verify_event(event_type, payload, headers, keys=None):
    """True only for a correctly signed event from its producer."""
    keys = parse_keys() if keys is None else keys
    header = _header_map(headers)
    key_id = header.get(KEY_ID_HEADER, '')
    signature = header.get(SIGNATURE_HEADER, '')
    expected_producer = EVENT_PRODUCERS.get(event_type)
    if expected_producer is None:
        logger.warning('REJECTED event %r: unknown event type',
                       event_type)
        return False
    if key_id.split('/')[0] != expected_producer:
        logger.warning(
            'REJECTED %s: key id %r is not authorised producer %r',
            event_type, key_id, expected_producer)
        return False
    secret = keys.get(key_id)
    if secret is None or not signature:
        logger.warning('REJECTED %s: unsigned or unknown key %r',
                       event_type, key_id)
        return False
    if not hmac.compare_digest(_signature(secret, payload), signature):
        logger.warning('REJECTED %s: bad signature (key %r)',
                       event_type, key_id)
        return False
    return True
