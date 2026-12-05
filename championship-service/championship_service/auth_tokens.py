"""Ed25519 JWT verification (issue #94).

Verify-only by design: this service holds just the public key
(AUTH_VERIFY_PUBLIC_KEY, raw 32 bytes base64url) and has no signing
code or key material, so compromising it cannot mint tokens for
robot-service. Only EdDSA is accepted.
"""

import base64
import json
import time

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PublicKey,
)


class TokenError(Exception):
    pass


def _b64url_decode(segment: str) -> bytes:
    padding = '=' * (-len(segment) % 4)
    return base64.urlsafe_b64decode(segment + padding)


def public_key_from_b64(value: str) -> Ed25519PublicKey:
    try:
        raw = _b64url_decode(value.strip())
    except Exception as error:
        raise TokenError('invalid verify key encoding') from error
    if len(raw) != 32:
        raise TokenError('verify key must be 32 bytes')
    return Ed25519PublicKey.from_public_bytes(raw)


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
    key = (public_key if isinstance(public_key, Ed25519PublicKey)
           else public_key_from_b64(public_key))
    try:
        key.verify(
            _b64url_decode(signature_segment),
            (header_segment + '.' + payload_segment).encode('ascii'))
    except (InvalidSignature, ValueError):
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
