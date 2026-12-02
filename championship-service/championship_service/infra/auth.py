"""JWT guard for championship endpoints (app slices 4-5).

Reads are guest-readable for public championships and participant-only
for private ladders; writes require a Bearer JWT issued by
robot-service, validated locally
with the shared AUTH_SECRET_KEY. API keys are not accepted here yet —
their hashes live in robot-service's database. Role/owner claims come
from the token (robot-service re-checks them against its DB; this
service has no user table).
"""

import functools
import os

from flask import g, jsonify, request

from championship_service.auth_tokens import TokenError, verify_token


def _secret():
    secret = os.environ.get('AUTH_SECRET_KEY', '')
    return secret if len(secret) >= 32 else None


def require_auth(view):
    @functools.wraps(view)
    def wrapper(*args, **kwargs):
        secret = _secret()
        if secret is None:
            return jsonify(error='auth is not configured'), 503
        header = request.headers.get('Authorization', '')
        if not header.startswith('Bearer '):
            return jsonify(error='authentication required'), 401
        try:
            claims = verify_token(header[len('Bearer '):].strip(), secret)
        except TokenError:
            return jsonify(error='invalid or expired token'), 401
        g.current_user_id = claims.get('sub')
        g.current_username = claims.get('username')
        g.current_role = claims.get('role')
        return view(*args, **kwargs)

    return wrapper


def optional_claims():
    """Claims from a Bearer token if a valid one was sent, else None.

    Used on read endpoints: guests (no token) and bad tokens both get
    the public view; a valid token unlocks private ladders the user
    participates in.
    """
    secret = _secret()
    header = request.headers.get('Authorization', '')
    if secret is None or not header.startswith('Bearer '):
        return None
    try:
        return verify_token(header[len('Bearer '):].strip(), secret)
    except TokenError:
        return None


def require_admin(view):
    """require_auth plus the admin role (public-ladder triggers)."""
    @functools.wraps(view)
    @require_auth
    def wrapper(*args, **kwargs):
        if g.current_role != 'admin':
            return jsonify(error='admin role required'), 403
        return view(*args, **kwargs)

    return wrapper
