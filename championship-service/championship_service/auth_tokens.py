"""HS256 JWT verification, standard library only.

Copied verify logic from robot-service's auth_tokens.py (slice 1 design:
the same shared AUTH_SECRET_KEY lets other Python services validate tokens
without calling robot-service). Only HS256 is accepted. This service never
issues tokens, so there is deliberately no issue_token here.
"""

import base64
import hashlib
import hmac
import json
import time


class TokenError(Exception):
    pass


def _b64url_decode(segment: str) -> bytes:
    padding = '=' * (-len(segment) % 4)
    return base64.urlsafe_b64decode(segment + padding)


def _sign(signing_input: str, secret: str) -> str:
    digest = hmac.new(
        secret.encode('utf-8'),
        signing_input.encode('ascii'),
        hashlib.sha256,
    ).digest()
    return base64.urlsafe_b64encode(digest).rstrip(b'=').decode('ascii')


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
