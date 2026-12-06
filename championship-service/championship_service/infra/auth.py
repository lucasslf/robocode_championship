"""Auth guard for championship endpoints (app slices 4-5, 8; agents).

Reads are guest-readable for public championships and participant-only
for private ladders; writes require a Bearer JWT issued by
robot-service, validated locally with robot-service's Ed25519 public key
(AUTH_VERIFY_PUBLIC_KEY); this service cannot mint tokens (#94).

Slice 8: after local signature/expiry validation, the account is
re-checked against robot-service (GET /auth/me), so deactivating a
user or changing their role there takes effect here immediately
instead of at token expiry. Role/identity come from that response,
not from token claims. If robot-service is unreachable, writes fail
closed (503) and optional-claims reads fall back to the public view.

Agentic CLI slice: endpoints that explicitly opt in with
require_auth(scope='battles:read'|'battles:write') also accept the
same per-user API keys as robot-service (X-Api-Key). Key hashes live
in robot-service's database, so the key is forwarded to its
GET /auth/me for validation and scope lookup. API keys are NOT
accepted anywhere else here — in particular not on private-ladder
writes or admin triggers — so a leaked battle key cannot spend
compute through those paths. JWT sessions are unscoped.
"""

import functools
import ipaddress
import os

from flask import g, jsonify, request

from championship_service.auth_tokens import (
    TokenError,
    public_key_from_b64,
    verify_token,
)
from championship_service.infra import robot_client
from championship_service.infra.rate_limit import (
    RateLimitExceeded, check_rate_limit)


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


def _error(message, status, code, nested=False):
    # Existing endpoints keep {error: string, code} (the web layer
    # reads `error` as a string); scoped agent endpoints use the
    # nested {error: {code, message}} shape of the agent API.
    if nested:
        return jsonify(error={'code': code, 'message': message}), status
    return jsonify(error=message, code=code), status


def _set_current_user(user, method, scopes=None):
    g.current_user_id = str(user['id'])
    g.current_username = user.get('username')
    # API keys never carry admin powers (issue #147): an admin's key
    # acts as an ordinary owner, session login keeps the role.
    role = user.get('role')
    g.current_role = 'player' if method == 'api_key' and role == 'admin' else role
    g.auth_method = method
    g.api_key_scopes = scopes


def _client_ip():
    """Client address for rate-limit buckets.

    Mirror of robot-service's helper: in production Caddy
    overwrites X-Forwarded-For with the real client address on
    the allowlisted agent-API routes (and web forwards that hop
    server-side), so taking the last entry (validated as an IP)
    means a spoofed client-supplied prefix can never choose its
    own bucket. The header is ignored unless
    TRUST_PROXY_HEADERS=true (prod compose sets it; local dev,
    where the port is published directly, does not).
    """
    try:
        remote_addr = request.remote_addr
    except RuntimeError:
        return 'unknown'  # no request context (service-level call)
    if os.environ.get('TRUST_PROXY_HEADERS', '').lower() == 'true':
        forwarded = request.headers.get('X-Forwarded-For', '')
        if forwarded.strip():
            candidate = forwarded.split(',')[-1].strip()
            try:
                return str(ipaddress.ip_address(candidate))
            except ValueError:
                pass
    return remote_addr or 'unknown'


def _api_key_forwarding_retry_after():
    """Retry-after seconds if this client IP is over the API-key
    forwarding cap, else None.

    Bound key-probing before forwarding: robot-service buckets
    invalid keys by the client IP forwarded with the key (see
    robot_client.get_api_key_user), and this per-client-IP cap
    (0 disables) keeps probing from spending robot-service
    capacity at full speed. Behind Caddy the bucket is the real
    client (_client_ip), not the proxy container, so legitimate
    agents do not share one cap.
    Every path that forwards an X-Api-Key to robot-service must
    check this first -- require_auth and optional_scoped_claims
    alike, or the optional path is an unthrottled probing oracle.
    """
    try:
        limit = int(os.environ.get(
            'AGENT_API_KEY_RATE_LIMIT_PER_MINUTE', 300))
    except ValueError:
        limit = 300
    try:
        check_rate_limit(
            'agent-api-key', _client_ip(), limit, 60)
    except RateLimitExceeded as error:
        return error.retry_after_seconds
    return None


def require_auth(view=None, *, scope=None):
    """401 unless authenticated; sets g.current_user_id/username/role.

    Bare @require_auth is JWT-only (existing endpoints). With
    scope='battles:write' etc., an X-Api-Key carrying that scope is
    also accepted; a key without the scope gets 403
    api_key_scope_required.
    """
    def decorator(view):
        @functools.wraps(view)
        def wrapper(*args, **kwargs):
            api_key = request.headers.get('X-Api-Key', '').strip()
            if api_key:
                if scope is None:
                    return _error(
                        'authentication required', 401, 'unauthorized')
                retry_after = _api_key_forwarding_retry_after()
                if retry_after is not None:
                    response = jsonify(error={
                        'code': 'rate_limited',
                        'message': 'too many requests, try again later',
                        'retry_after': retry_after})
                    response.headers['Retry-After'] = str(retry_after)
                    return response, 429
                try:
                    user, scopes = robot_client.get_api_key_user(
                        api_key, client_ip=_client_ip())
                except robot_client.RobotServiceError as error:
                    if error.status == 429:
                        # robot-service's invalid-key bucket for
                        # this client is exhausted; surface the
                        # rate limit instead of a misleading 503.
                        body = {'code': 'rate_limited',
                                'message': 'too many requests, '
                                           'try again later'}
                        if error.retry_after:
                            body['retry_after'] = error.retry_after
                        response = jsonify(error=body)
                        if error.retry_after:
                            response.headers['Retry-After'] = str(
                                error.retry_after)
                        return response, 429
                    if error.status in (401, 403):
                        return _error(
                            'authentication required', 401,
                            'unauthorized', nested=True)
                    return _error(
                        'account service is unavailable', 503,
                        'account_service_unavailable', nested=True)
                if scope not in scopes:
                    return _error(
                        'api key lacks required scope: %s' % scope,
                        403, 'api_key_scope_required', nested=True)
                _set_current_user(user, 'api_key', scopes)
                return view(*args, **kwargs)
            nested = scope is not None
            if _public_key() is None:
                return _error(
                    'auth is not configured', 503,
                    'auth_not_configured', nested=nested)
            claims, token = _verified_claims()
            if claims is None:
                return _error(
                    'authentication required', 401, 'unauthorized',
                    nested=nested)
            try:
                user = _current_user(claims, token)
            except robot_client.RobotServiceError as error:
                if error.status in (401, 403):
                    return _error(
                        'authentication required', 401,
                        'unauthorized', nested=nested)
                return _error(
                    'account service is unavailable', 503,
                    'account_service_unavailable', nested=nested)
            _set_current_user(user, 'jwt')
            return view(*args, **kwargs)

        return wrapper

    return decorator(view) if view is not None else decorator


def optional_claims():
    """DB-backed claims from a Bearer token if valid and the account
    is still active, else None.

    Used on read endpoints: guests (no token), bad tokens, and
    deactivated users all get the public view; a valid token unlocks
    private ladders the user participates in. API keys deliberately
    do not unlock anything through this path.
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


def optional_scoped_claims(scope):
    """optional_claims, plus an API key carrying `scope`.

    For read endpoints that are guest-readable for public data but
    owner-only for agent-requested battles: a battles:read key (or
    the owner's JWT) identifies the caller, everyone else is a
    guest. Invalid keys are guests too, never an error here.
    """
    claims = optional_claims()
    if claims is not None:
        return claims
    api_key = request.headers.get('X-Api-Key', '').strip()
    if not api_key:
        return None
    if _api_key_forwarding_retry_after() is not None:
        # Over the forwarding cap: guest view, never an error, and
        # the key is not forwarded (see helper).
        return None
    try:
        user, scopes = robot_client.get_api_key_user(
            api_key, client_ip=_client_ip())
    except robot_client.RobotServiceError:
        return None
    if scope not in scopes:
        return None
    return {
        'sub': str(user['id']),
        'username': user.get('username'),
        # API keys never carry admin powers (issue #147).
        'role': 'player' if user.get('role') == 'admin' else user.get('role'),
    }


def require_admin(view):
    """require_auth plus the admin role (public-ladder triggers).

    JWT-only: bare require_auth rejects API keys, so an admin's
    battle key cannot trigger ladder operations.
    """
    @functools.wraps(view)
    @require_auth
    def wrapper(*args, **kwargs):
        if g.current_role != 'admin':
            return _error('admin role required', 403, 'forbidden')
        return view(*args, **kwargs)

    return wrapper
