"""Minimal HS256 JSON Web Tokens, standard library only.

Deliberately dependency-free: the same verify logic can be copied into
the other Python services (championship-service) later so they can
validate tokens with the shared AUTH_SECRET_KEY without calling
robot-service. Only HS256 is accepted; anything else is rejected.
"""

import base64
import hashlib
import hmac
import json
import time


class TokenError(Exception):
    pass


def _b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b'=').decode('ascii')


def _b64url_decode(segment: str) -> bytes:
    padding = '=' * (-len(segment) % 4)
    return base64.urlsafe_b64decode(segment + padding)


def _sign(signing_input: str, secret: str) -> str:
    digest = hmac.new(
        secret.encode('utf-8'),
        signing_input.encode('ascii'),
        hashlib.sha256,
    ).digest()
    return _b64url_encode(digest)


def issue_token(claims: dict, secret: str, ttl_seconds: int) -> str:
    now = int(time.time())
    payload = dict(claims)
    payload['iat'] = now
    payload['exp'] = now + ttl_seconds
    header = {'alg': 'HS256', 'typ': 'JWT'}
    signing_input = '.'.join([
        _b64url_encode(json.dumps(header, separators=(',', ':')).encode()),
        _b64url_encode(json.dumps(payload, separators=(',', ':')).encode()),
    ])
    return signing_input + '.' + _sign(signing_input, secret)


def verify_token(token: str, secret: str) -> dict:
    """Return the claims, or raise TokenError. Checks signature + expiry."""
    if not token or not isinstance(token, str):
        raise TokenError('missing token')
    parts = token.split('.')
    if len(parts) != 3:
        raise TokenError('malformed token')
    header_segment, payload_segment, signature = parts
    try:
        header = json.loads(_b64url_decode(header_segment))
    except Exception:
        raise TokenError('malformed token header')
    if header.get('alg') != 'HS256':
        raise TokenError('unsupported token algorithm')
    expected = _sign(header_segment + '.' + payload_segment, secret)
    if not hmac.compare_digest(expected, signature):
        raise TokenError('bad token signature')
    try:
        payload = json.loads(_b64url_decode(payload_segment))
    except Exception:
        raise TokenError('malformed token payload')
    if int(payload.get('exp', 0)) <= int(time.time()):
        raise TokenError('token expired')
    return payload
