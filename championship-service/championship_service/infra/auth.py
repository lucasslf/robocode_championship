"""JWT guard for championship write endpoints (app slice 4).

Reads (results/standings) are guest-readable for public championships;
writes require a Bearer JWT issued by robot-service, validated locally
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
