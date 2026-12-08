"""Ed25519 signing for Kafka events (issue #83, advisory F3).

Kafka itself is unauthenticated, so producers sign the raw payload
bytes and consumers verify before acting. The signature travels in
Kafka headers, never in the payload, so no cross-language JSON
canonicalisation is needed.

Keys (F3): each producer holds ONLY its own Ed25519 private key
(``EVENT_SIGNING_PRIVATE_KEY``, a base64url 32-byte seed, the same
encoding as the JWT keys in auth_tokens.py) and signs with its own
key id (``EVENT_SIGNING_KEY_ID``). Every service receives the
public-key ring ``EVENT_VERIFY_PUBLIC_KEYS`` (comma-separated
``key-id=base64url-public-key`` pairs) and can verify but cannot
forge another producer's events -- unlike the old HMAC ring, where
every holder of the shared ``EVENT_SIGNING_KEYS`` could sign as
any service. Key ids are ``<service>`` or ``<service>/<version>``;
a consumer only accepts an event from the service authorised to
produce that event type. Generate keys with
``scripts/event-signing-keys.py``.

Replay: the signed bytes bind the key id, a Unix timestamp and a
random nonce (headers ``x-event-timestamp`` / ``x-event-nonce``).
Consumers reject events older than
``EVENT_SIGNING_MAX_AGE_SECONDS`` (default 48h, so a consumer
outage/redelivery inside that window still processes; captured
events cannot be replayed after it) or more than 5 minutes in
the future. The nonce makes each signature unique; it is not
tracked, so the timestamp window is the replay bound and
consumers must stay idempotent on event ids inside it.

Legacy transition: HMAC events (no ``x-event-signature-alg``
header, or ``hmac-sha256``) signed with the old
``EVENT_SIGNING_KEYS`` ring are accepted -- and produced, when no
private key is configured -- ONLY when
``EVENT_SIGNING_ALLOW_LEGACY_HMAC=true`` is explicitly set. That
exists for one rollout: set the new keys plus the flag, deploy,
let in-flight HMAC events drain, then set the flag false and
remove ``EVENT_SIGNING_KEYS``. While the flag is on, any holder
of the old ring can still forge any producer, so do not leave
it on. See README "EVENT_SIGNING_*" for operator steps.

Rotation: add ``<service>/v2=<new public key>`` to the ring
everywhere, flip that producer's private key + ``EVENT_SIGNING_KEY_ID``
to the v2 id, then drop the old entry.
"""

import base64
import hashlib
import hmac
import logging
import os
import secrets
import time

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
    Ed25519PublicKey,
)

logger = logging.getLogger(__name__)

KEY_ID_HEADER = 'x-event-key-id'
SIGNATURE_HEADER = 'x-event-signature'
ALG_HEADER = 'x-event-signature-alg'
TIMESTAMP_HEADER = 'x-event-timestamp'
NONCE_HEADER = 'x-event-nonce'

ALG_ED25519 = 'ed25519'
ALG_LEGACY_HMAC = 'hmac-sha256'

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
_DEFAULT_MAX_AGE_SECONDS = 48 * 60 * 60
_MAX_FUTURE_SKEW_SECONDS = 5 * 60
_DOMAIN = b'robocode-event-v2\n'


def _b64url_encode(data):
    return base64.urlsafe_b64encode(data).rstrip(b'=').decode('ascii')


def _b64url_decode(value):
    if isinstance(value, bytes):
        value = value.decode('ascii')
    padding = '=' * (-len(value) % 4)
    return base64.urlsafe_b64decode(value.strip() + padding)


def parse_keys(raw=None):
    """Parse legacy EVENT_SIGNING_KEYS into {key_id: secret bytes}."""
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


def parse_public_keys(raw=None):
    """Parse EVENT_VERIFY_PUBLIC_KEYS into {key_id: Ed25519PublicKey}."""
    if raw is None:
        raw = os.environ.get('EVENT_VERIFY_PUBLIC_KEYS', '')
    keys = {}
    for pair in raw.split(','):
        pair = pair.strip()
        if not pair:
            continue
        key_id, sep, value = pair.partition('=')
        key_id, value = key_id.strip(), value.strip()
        try:
            raw_key = _b64url_decode(value)
        except Exception as error:
            raise ValueError(
                'EVENT_VERIFY_PUBLIC_KEYS entries must be '
                'key-id=base64url-public-key') from error
        if not sep or not key_id or len(raw_key) != 32:
            raise ValueError(
                'EVENT_VERIFY_PUBLIC_KEYS entries must be '
                'key-id=base64url-public-key (32 raw bytes)')
        keys[key_id] = Ed25519PublicKey.from_public_bytes(raw_key)
    return keys


def _coerce_private_key(value):
    if isinstance(value, Ed25519PrivateKey):
        return value
    raw = value if isinstance(value, bytes) else _b64url_decode(value)
    if len(raw) != 32:
        raise ValueError(
            'EVENT_SIGNING_PRIVATE_KEY must be a base64url '
            '32-byte Ed25519 seed')
    return Ed25519PrivateKey.from_private_bytes(raw)


def _coerce_public_key(value):
    if isinstance(value, Ed25519PublicKey):
        return value
    if isinstance(value, Ed25519PrivateKey):
        return value.public_key()
    raw = value if isinstance(value, bytes) else _b64url_decode(value)
    if len(raw) != 32:
        raise ValueError('verify key must be 32 raw bytes')
    return Ed25519PublicKey.from_public_bytes(raw)


def allow_legacy_hmac():
    """Legacy HMAC only on explicit opt-in (transition window)."""
    return os.environ.get(
        'EVENT_SIGNING_ALLOW_LEGACY_HMAC', '').strip().lower() == 'true'


def _max_age_seconds():
    raw = os.environ.get('EVENT_SIGNING_MAX_AGE_SECONDS', '').strip()
    if not raw:
        return _DEFAULT_MAX_AGE_SECONDS
    try:
        value = int(raw)
    except ValueError:
        logger.warning(
            'EVENT_SIGNING_MAX_AGE_SECONDS %r is not an integer; '
            'using default %d', raw, _DEFAULT_MAX_AGE_SECONDS)
        return _DEFAULT_MAX_AGE_SECONDS
    return value if value > 0 else _DEFAULT_MAX_AGE_SECONDS


def _signed_bytes(key_id, timestamp, nonce, payload):
    return (_DOMAIN + key_id.encode('utf-8') + b'\n'
            + str(timestamp).encode('ascii') + b'\n'
            + nonce.encode('ascii') + b'\n' + payload)


def _legacy_signature(secret, payload):
    return hmac.new(secret, payload, hashlib.sha256).hexdigest()


def sign_headers(payload, key_id=None, keys=None, private_key=None,
                 now=None, nonce=None):
    """Headers signing payload bytes with this service's key.

    Ed25519 when a private key is configured (the normal case).
    Falls back to legacy HMAC only under the explicit transition
    flag. Raises ValueError when signing is not configured:
    producers must fail loudly rather than emit unsigned events
    consumers will (correctly) reject. ``private_key``/``keys``/
    ``now``/``nonce`` are test seams.
    """
    key_id = key_id or os.environ.get('EVENT_SIGNING_KEY_ID', '')
    if private_key is None:
        private_key = os.environ.get('EVENT_SIGNING_PRIVATE_KEY', '')
    if private_key:
        timestamp = int(time.time() if now is None else now)
        nonce = nonce or _b64url_encode(secrets.token_bytes(16))
        signature = _coerce_private_key(private_key).sign(
            _signed_bytes(key_id, timestamp, nonce, payload))
        return [
            (KEY_ID_HEADER, key_id.encode('utf-8')),
            (ALG_HEADER, ALG_ED25519.encode('utf-8')),
            (TIMESTAMP_HEADER, str(timestamp).encode('ascii')),
            (NONCE_HEADER, nonce.encode('ascii')),
            (SIGNATURE_HEADER, _b64url_encode(signature).encode('ascii')),
        ]
    if allow_legacy_hmac():
        keys = parse_keys() if keys is None else keys
        secret = keys.get(key_id)
        if secret is None:
            raise ValueError(
                f'EVENT_SIGNING_KEY_ID {key_id!r} has no key in '
                'EVENT_SIGNING_KEYS; refusing to emit unsigned event')
        logger.warning(
            'Signing %s with legacy HMAC (transition flag on); '
            'configure EVENT_SIGNING_PRIVATE_KEY', key_id)
        return [
            (KEY_ID_HEADER, key_id.encode('utf-8')),
            (ALG_HEADER, ALG_LEGACY_HMAC.encode('utf-8')),
            (SIGNATURE_HEADER,
             _legacy_signature(secret, payload).encode('utf-8')),
        ]
    raise ValueError(
        'EVENT_SIGNING_PRIVATE_KEY is not set (and legacy HMAC is '
        'not explicitly allowed); refusing to emit unsigned event')


def _header_map(headers):
    result = {}
    for name, value in headers or []:
        if isinstance(value, bytes):
            value = value.decode('utf-8', 'replace')
        result[name] = value
    return result


def verify_event(event_type, payload, headers, keys=None,
                 public_keys=None, now=None, allow_legacy=None):
    """True only for a correctly signed event from its producer.

    ``keys`` is the legacy HMAC ring, ``public_keys`` the Ed25519
    ring; both default to the environment. ``now``/``allow_legacy``
    are test seams.
    """
    header = _header_map(headers)
    key_id = header.get(KEY_ID_HEADER, '')
    signature = header.get(SIGNATURE_HEADER, '')
    alg = header.get(ALG_HEADER, '')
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
    if not signature:
        logger.warning('REJECTED %s: unsigned (key %r)',
                       event_type, key_id)
        return False
    if alg == ALG_ED25519:
        return _verify_ed25519(
            event_type, payload, header, key_id, signature,
            public_keys, now)
    if alg in ('', ALG_LEGACY_HMAC):
        if allow_legacy is None:
            allow_legacy = allow_legacy_hmac()
        if not allow_legacy:
            logger.warning(
                'REJECTED %s: legacy HMAC not allowed (key %r); '
                'producer must sign with Ed25519',
                event_type, key_id)
            return False
        return _verify_legacy(
            event_type, payload, key_id, signature, keys)
    logger.warning('REJECTED %s: unknown signature alg %r',
                   event_type, alg)
    return False


def _verify_ed25519(event_type, payload, header, key_id, signature,
                    public_keys, now):
    if public_keys is None:
        try:
            public_keys = parse_public_keys()
        except ValueError as error:
            logger.warning('REJECTED %s: %s', event_type, error)
            return False
    public_key = public_keys.get(key_id)
    if public_key is None:
        logger.warning('REJECTED %s: unknown key %r',
                       event_type, key_id)
        return False
    timestamp_raw = header.get(TIMESTAMP_HEADER, '')
    nonce = header.get(NONCE_HEADER, '')
    try:
        timestamp = int(timestamp_raw)
        nonce_raw = _b64url_decode(nonce)
    except Exception:
        logger.warning(
            'REJECTED %s: missing/invalid timestamp or nonce',
            event_type)
        return False
    if not 8 <= len(nonce_raw) <= 64:
        logger.warning('REJECTED %s: invalid nonce', event_type)
        return False
    current = int(time.time() if now is None else now)
    if timestamp < current - _max_age_seconds():
        logger.warning(
            'REJECTED %s: stale event (timestamp %d, replay '
            'window %ds)', event_type, timestamp, _max_age_seconds())
        return False
    if timestamp > current + _MAX_FUTURE_SKEW_SECONDS:
        logger.warning(
            'REJECTED %s: timestamp %d too far in the future',
            event_type, timestamp)
        return False
    try:
        _coerce_public_key(public_key).verify(
            _b64url_decode(signature),
            _signed_bytes(key_id, timestamp, nonce, payload))
    except (InvalidSignature, ValueError):
        logger.warning('REJECTED %s: bad signature (key %r)',
                       event_type, key_id)
        return False
    except Exception:
        logger.warning('REJECTED %s: bad signature (key %r)',
                       event_type, key_id)
        return False
    return True


def _verify_legacy(event_type, payload, key_id, signature, keys):
    keys = parse_keys() if keys is None else keys
    secret = keys.get(key_id)
    if secret is None:
        logger.warning('REJECTED %s: unknown legacy key %r',
                       event_type, key_id)
        return False
    if not hmac.compare_digest(
            _legacy_signature(secret, payload), signature):
        logger.warning('REJECTED %s: bad legacy signature (key %r)',
                       event_type, key_id)
        return False
    logger.warning(
        'Accepted %s via legacy HMAC (transition flag on, key %r)',
        event_type, key_id)
    return True
