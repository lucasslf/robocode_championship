"""Accounts and authentication (app slice 1).

Registration is invite-only: an admin creates single-use invite codes,
and registering consumes one. The first admin is seeded from the
ADMIN_USERNAME / ADMIN_PASSWORD environment variables at startup.

Login returns a stateless HS256 JWT (shared secret AUTH_SECRET_KEY).
Programmatic access uses per-user API keys; only hashes are stored and
the plaintext is shown once at creation.

Auth enforcement on the existing robot endpoints is slice 2; this
module only adds the account endpoints and the require_auth /
require_admin decorators for later use.
"""

import hashlib
import logging
import os
import re
import secrets
from datetime import datetime, timedelta, timezone
from functools import wraps

from flask import g, jsonify, request
from werkzeug.security import check_password_hash, generate_password_hash

from robot_service.auth_tokens import TokenError, issue_token, verify_token
from robot_service.domain.account import (
    ROLE_ADMIN,
    ROLE_PLAYER,
    ApiKey,
    InviteCode,
    User,
)
from robot_service.infra.db import db
from robot_service.infra.rate_limit import (
    RateLimitExceeded,
    check_rate_limit,
)

logger = logging.getLogger(__name__)

USERNAME_RE = re.compile(r'^[A-Za-z0-9_.-]{3,32}$')
MIN_PASSWORD_LENGTH = 10
DEFAULT_TOKEN_TTL_HOURS = 24
MIN_SECRET_LENGTH = 32

# Verified against when the username does not exist, so login timing
# does not reveal which usernames are registered.
_DUMMY_HASH = generate_password_hash('not-a-real-password')


class AuthError(Exception):
    def __init__(self, message, status=400, retry_after=None):
        super().__init__(message)
        self.message = message
        self.status = status
        self.retry_after = retry_after


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


def _hash_secret(value: str) -> str:
    return hashlib.sha256(value.encode('utf-8')).hexdigest()


def _secret() -> str:
    secret = os.environ.get('AUTH_SECRET_KEY', '')
    if len(secret) < MIN_SECRET_LENGTH:
        raise AuthError(
            'AUTH_SECRET_KEY is not configured (min %d chars)'
            % MIN_SECRET_LENGTH,
            status=500,
        )
    return secret


def _token_ttl_seconds() -> int:
    try:
        hours = int(os.environ.get(
            'AUTH_TOKEN_TTL_HOURS', DEFAULT_TOKEN_TTL_HOURS))
    except ValueError:
        hours = DEFAULT_TOKEN_TTL_HOURS
    return hours * 3600

def _env_int(name, default):
    try:
        return int(os.environ.get(name, default))
    except ValueError:
        return default


def _client_ip():
    """Client address for rate-limit buckets.

    The web tier calls this service server-side, so without help every
    login would share the web container's IP. In production the web
    tier forwards the browser's address (set by Caddy) and
    TRUST_PROXY_HEADERS=true lets us use it; robot-service is not
    publicly reachable there, so the header cannot be spoofed by
    clients. Locally the header is ignored unless explicitly trusted.
    """
    if os.environ.get('TRUST_PROXY_HEADERS', '').lower() == 'true':
        forwarded = request.headers.get('X-Forwarded-For', '')
        if forwarded.strip():
            return forwarded.split(',')[0].strip()
    return request.remote_addr or 'unknown'


def _rate_limit(name, key, limit, window_seconds):
    try:
        check_rate_limit(name, key, limit, window_seconds)
    except RateLimitExceeded as error:
        raise AuthError(
            'too many requests, try again later', status=429,
            retry_after=error.retry_after_seconds) from error



def normalize_username(username) -> str:
    if not isinstance(username, str) or not USERNAME_RE.match(username.strip()):
        raise AuthError(
            'username must be 3-32 characters: letters, digits, _ . -')
    return username.strip().lower()


def validate_password(password):
    if not isinstance(password, str) or len(password) < MIN_PASSWORD_LENGTH:
        raise AuthError(
            'password must be at least %d characters' % MIN_PASSWORD_LENGTH)


def get_user_by_username(username: str):
    return db.session.execute(
        db.select(User).where(User.username == username)
    ).scalar_one_or_none()


def register(username, password, invite_code) -> User:
    _rate_limit(
        'register', _client_ip(),
        _env_int('REGISTER_RATE_LIMIT_PER_HOUR', 20), 3600)
    username = normalize_username(username)
    validate_password(password)
    if not invite_code or not isinstance(invite_code, str):
        raise AuthError('an invite code is required', status=403)
    invite = db.session.execute(
        db.select(InviteCode).where(
            InviteCode.code_hash == _hash_secret(invite_code.strip()))
    ).scalar_one_or_none()
    if invite is None or invite.used_at is not None:
        raise AuthError('invalid invite code', status=403)
    if invite.expires_at is not None and invite.expires_at <= _utcnow():
        raise AuthError('invite code expired', status=403)
    if get_user_by_username(username) is not None:
        raise AuthError('username already taken', status=409)

    user = User(
        username=username,
        password_hash=generate_password_hash(password),
        role=ROLE_PLAYER,
    )
    db.session.add(user)
    db.session.flush()
    invite.used_by = user.id
    invite.used_at = _utcnow()
    db.session.commit()
    return user


def login(username, password):
    """Return (user, token). Raises AuthError(401) on bad credentials."""
    if not isinstance(username, str) or not isinstance(password, str):
        raise AuthError('invalid username or password', status=401)
    _rate_limit(
        'login', '%s:%s' % (_client_ip(), username.strip().lower()),
        _env_int('LOGIN_RATE_LIMIT_PER_MINUTE', 20), 60)
    user = get_user_by_username(username.strip().lower())
    password_hash = user.password_hash if user else _DUMMY_HASH
    if not check_password_hash(password_hash, password) \
            or user is None or not user.is_active:
        raise AuthError('invalid username or password', status=401)
    token = issue_token(
        {'sub': str(user.id), 'username': user.username, 'role': user.role},
        _secret(),
        _token_ttl_seconds(),
    )
    return user, token


def token_for(user: User) -> str:
    return issue_token(
        {'sub': str(user.id), 'username': user.username, 'role': user.role},
        _secret(),
        _token_ttl_seconds(),
    )


def create_invite(admin: User, expires_in_days=None):
    """Return (invite, plaintext_code). The code is shown only here."""
    code = 'inv_' + secrets.token_urlsafe(24)
    invite = InviteCode(
        code_hash=_hash_secret(code),
        created_by=admin.id,
        expires_at=(
            _utcnow() + timedelta(days=expires_in_days)
            if expires_in_days else None
        ),
    )
    db.session.add(invite)
    db.session.commit()
    return invite, code


def create_api_key(user: User, name):
    """Return (api_key, plaintext_key). The key is shown only here."""
    if not isinstance(name, str) or not name.strip() or len(name) > 64:
        raise AuthError('api key name is required (max 64 characters)')
    plaintext = 'rck_' + secrets.token_urlsafe(32)
    api_key = ApiKey(
        user_id=user.id,
        name=name.strip(),
        key_prefix=plaintext[:12],
        key_hash=_hash_secret(plaintext),
    )
    db.session.add(api_key)
    db.session.commit()
    return api_key, plaintext


def list_api_keys(user: User):
    return db.session.execute(
        db.select(ApiKey)
        .where(ApiKey.user_id == user.id)
        .order_by(ApiKey.created_at)
    ).scalars().all()


def revoke_api_key(user: User, api_key_id):
    api_key = db.session.get(ApiKey, api_key_id)
    if api_key is None or api_key.user_id != user.id:
        raise AuthError('api key not found', status=404)
    if api_key.revoked_at is None:
        api_key.revoked_at = _utcnow()
        db.session.commit()
    return api_key


def authenticate():
    """Resolve the request's credentials to (user, method).

    Accepts `Authorization: Bearer <jwt>` or `X-Api-Key: <key>`.
    Returns (None, None) when no valid credentials are present.
    Role/active status always come from the database, not the token.
    """
    api_key_value = request.headers.get('X-Api-Key')
    if api_key_value:
        api_key = db.session.execute(
            db.select(ApiKey).where(
                ApiKey.key_hash == _hash_secret(api_key_value.strip()))
        ).scalar_one_or_none()
        if api_key is None or api_key.revoked_at is not None:
            return None, None
        user = db.session.get(User, api_key.user_id)
        if user is None or not user.is_active:
            return None, None
        _rate_limit(
            'api-key', str(api_key.id),
            _env_int('API_KEY_RATE_LIMIT_PER_MINUTE', 600), 60)
        api_key.last_used_at = _utcnow()
        db.session.commit()
        return user, 'api_key'

    header = request.headers.get('Authorization', '')
    if header.startswith('Bearer '):
        try:
            claims = verify_token(header[len('Bearer '):].strip(), _secret())
        except (TokenError, AuthError):
            return None, None
        user = db.session.get(User, claims.get('sub'))
        if user is None or not user.is_active:
            return None, None
        return user, 'jwt'
    return None, None


def require_auth(jwt_only=False):
    """Decorator: 401 unless authenticated. Sets g.current_user and
    g.auth_method. jwt_only=True for credential management, so a leaked
    API key cannot mint or revoke keys/invites."""
    def decorator(view):
        @wraps(view)
        def wrapped(*args, **kwargs):
            try:
                user, method = authenticate()
            except AuthError as error:
                response = jsonify(error=error.message)
                if error.retry_after:
                    response.headers['Retry-After'] = str(error.retry_after)
                return response, error.status
            if user is None or (jwt_only and method != 'jwt'):
                return jsonify(error='authentication required'), 401
            g.current_user = user
            g.auth_method = method
            return view(*args, **kwargs)
        return wrapped
    return decorator


def require_admin(view):
    @wraps(view)
    @require_auth(jwt_only=True)
    def wrapped(*args, **kwargs):
        if g.current_user.role != ROLE_ADMIN:
            return jsonify(error='admin role required'), 403
        return view(*args, **kwargs)
    return wrapped


def seed_admin_from_env():
    """Create the first admin from ADMIN_USERNAME/ADMIN_PASSWORD if set
    and that username does not exist yet. No-op otherwise, so it is
    safe to leave the variables set (but removing the password from
    the environment after seeding is still recommended)."""
    username = os.environ.get('ADMIN_USERNAME')
    password = os.environ.get('ADMIN_PASSWORD')
    if not username or not password:
        return None
    normalized = normalize_username(username)
    existing = get_user_by_username(normalized)
    if existing is not None:
        return existing
    validate_password(password)
    admin = User(
        username=normalized,
        password_hash=generate_password_hash(password),
        role=ROLE_ADMIN,
    )
    db.session.add(admin)
    db.session.commit()
    logger.info('Seeded admin user %s', normalized)
    return admin
