"""Ed25519 JSON Web Tokens (issue #94).

robot-service is the only signer: it holds the private key
(AUTH_SIGNING_PRIVATE_KEY, or derived domain-separated from
AUTH_SECRET_KEY for existing deployments). Other services hold only
the public key (AUTH_VERIFY_PUBLIC_KEY) and cannot mint tokens, so a
championship-service compromise no longer yields admin tokens.

Keys are raw 32-byte Ed25519 seed/public key, base64url-encoded.
Only EdDSA is accepted; HS256 tokens from before #94 are rejected.
"""

import base64
import hashlib
import json
import time

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
    Ed25519PublicKey,
)
from cryptography.hazmat.primitives.serialization import (
    Encoding,
    PublicFormat,
)

_DERIVATION_CONTEXT = b'robocode-auth-ed25519-v1:'


class TokenError(Exception):
    pass


def _b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b'=').decode('ascii')


def _b64url_decode(segment: str) -> bytes:
    padding = '=' * (-len(segment) % 4)
    return base64.urlsafe_b64decode(segment + padding)


def private_key_from_seed(seed: str) -> Ed25519PrivateKey:
    """Load a private key from a base64url 32-byte seed."""
    try:
        raw = _b64url_decode(seed.strip())
    except Exception as error:
        raise TokenError('invalid signing key encoding') from error
    if len(raw) != 32:
        raise TokenError('signing key must be a 32-byte seed')
    return Ed25519PrivateKey.from_private_bytes(raw)


def derive_private_key(secret: str) -> Ed25519PrivateKey:
    """Derive the signing key from the legacy AUTH_SECRET_KEY.

    Only robot-service receives that secret, so derivation does not
    give verifiers signing ability. Prefer an explicit
    AUTH_SIGNING_PRIVATE_KEY for new deployments.
    """
    seed = hashlib.sha256(
        _DERIVATION_CONTEXT + secret.encode('utf-8')).digest()
    return Ed25519PrivateKey.from_private_bytes(seed)


def public_key_b64(private_key: Ed25519PrivateKey) -> str:
    raw = private_key.public_key().public_bytes(
        Encoding.Raw, PublicFormat.Raw)
    return _b64url_encode(raw)


def public_key_from_b64(value: str) -> Ed25519PublicKey:
    try:
        raw = _b64url_decode(value.strip())
    except Exception as error:
        raise TokenError('invalid verify key encoding') from error
    if len(raw) != 32:
        raise TokenError('verify key must be 32 bytes')
    return Ed25519PublicKey.from_public_bytes(raw)


def _coerce_public_key(key) -> Ed25519PublicKey:
    if isinstance(key, Ed25519PublicKey):
        return key
    if isinstance(key, Ed25519PrivateKey):
        return key.public_key()
    return public_key_from_b64(key)


def issue_token(claims: dict, private_key: Ed25519PrivateKey,
                ttl_seconds: int) -> str:
    now = int(time.time())
    payload = dict(claims)
    payload['iat'] = now
    payload['exp'] = now + ttl_seconds
    header = {'alg': 'EdDSA', 'typ': 'JWT'}
    signing_input = '.'.join([
        _b64url_encode(json.dumps(header, separators=(',', ':')).encode()),
        _b64url_encode(json.dumps(payload, separators=(',', ':')).encode()),
    ])
    signature = private_key.sign(signing_input.encode('ascii'))
    return signing_input + '.' + _b64url_encode(signature)


def verify_token(token: str, public_key) -> dict:
    """Return the claims, or raise TokenError. Checks signature + expiry."""
    if not token or not isinstance(token, str):
        raise TokenError('missing token')
    parts = token.split('.')
    if len(parts) != 3:
        raise TokenError('malformed token')
    header_segment, payload_segment, signature_segment = parts
    try:
        header = json.loads(_b64url_decode(header_segment))
    except Exception:
        raise TokenError('malformed token header')
    if not isinstance(header, dict) or header.get('alg') != 'EdDSA':
        raise TokenError('unsupported token algorithm')
    try:
        signature = _b64url_decode(signature_segment)
        _coerce_public_key(public_key).verify(
            signature,
            (header_segment + '.' + payload_segment).encode('ascii'))
    except (InvalidSignature, TokenError, ValueError):
        raise TokenError('bad token signature')
    try:
        payload = json.loads(_b64url_decode(payload_segment))
    except Exception:
        raise TokenError('malformed token payload')
    if not isinstance(payload, dict):
        raise TokenError('malformed token payload')
    try:
        expires = int(payload.get('exp', 0))
    except (TypeError, ValueError):
        raise TokenError('malformed token payload')
    if expires <= int(time.time()):
        raise TokenError('token expired')
    return payload
