"""JWT guard for championship endpoints (app slices 4-5, 8).

Reads are guest-readable for public championships and participant-only
for private ladders; writes require a Bearer JWT issued by
robot-service, validated locally with robot-service's Ed25519 public key
(AUTH_VERIFY_PUBLIC_KEY); this service cannot mint tokens (#94).
API keys are not accepted here yet — their hashes live in
robot-service's database.

Slice 8: after local signature/expiry validation, the account is
re-checked against robot-service (GET /auth/me), so deactivating a
user or changing their role there takes effect here immediately
instead of at token expiry. Role/identity come from that response,
not from token claims. If robot-service is unreachable, writes fail
closed (503) and optional-claims reads fall back to the public view.
"""

import functools
import os

from flask import g, jsonify, request

from championship_service.auth_tokens import (
    TokenError,
    public_key_from_b64,
    verify_token,
)
from championship_service.infra import robot_client


def _public_key():
    value = os.environ.get('AUTH_VERIFY_PUBLIC_KEY', '').strip()
    if not value:
        return None
    try:
        return public_key_from_b64(value)
    except TokenError:
        return None


def _verified_claims():
    """(claims, token) for a locally valid Bearer JWT, else (None, None)."""
    public_key = _public_key()
    header = request.headers.get('Authorization', '')
    if public_key is None or not header.startswith('Bearer '):
        return None, None
    token = header[len('Bearer '):].strip()
    try:
        return verify_token(token, public_key), token
    except TokenError:
        return None, None


def _current_user(claims, token):
    """DB-backed account for the token, or raise RobotServiceError."""
    user = robot_client.get_current_user(token)
    if str(user.get('id')) != str(claims.get('sub')):
        raise robot_client.RobotServiceError(
            'token does not match account', status=401)
    return user


def require_auth(view):
    @functools.wraps(view)
    def wrapper(*args, **kwargs):
        if _public_key() is None:
            return jsonify(error='auth is not configured'), 503
        claims, token = _verified_claims()
        if claims is None:
            return jsonify(error='authentication required'), 401
        try:
            user = _current_user(claims, token)
        except robot_client.RobotServiceError as error:
            if error.status in (401, 403):
                return jsonify(error='authentication required'), 401
            return jsonify(
                error='account service is unavailable'), 503
        g.current_user_id = str(user['id'])
        g.current_username = user.get('username')
        g.current_role = user.get('role')
        return view(*args, **kwargs)

    return wrapper


def optional_claims():
    """DB-backed claims from a Bearer token if valid and the account
    is still active, else None.

    Used on read endpoints: guests (no token), bad tokens, and
    deactivated users all get the public view; a valid token unlocks
    private ladders the user participates in.
    """
    claims, token = _verified_claims()
    if claims is None:
        return None
    try:
        user = _current_user(claims, token)
    except robot_client.RobotServiceError:
        return None
    return {
        'sub': str(user['id']),
        'username': user.get('username'),
        'role': user.get('role'),
    }


def require_admin(view):
    """require_auth plus the admin role (public-ladder triggers)."""
    @functools.wraps(view)
    @require_auth
    def wrapper(*args, **kwargs):
        if g.current_role != 'admin':
            return jsonify(error='admin role required'), 403
        return view(*args, **kwargs)

    return wrapper
