"""Accounts and authentication (app slice 1).

Registration is invite-gated while testing: an admin creates
single-use invite codes, and registering consumes one. The owner
decision is open registration at public launch, so the gate is the
REGISTRATION_INVITE_REQUIRED environment flag (default true); set it
to false at publish time and registering needs no invite code. The
first admin is seeded from the ADMIN_USERNAME / ADMIN_PASSWORD
environment variables at startup.

Login returns an Ed25519 JWT signed only here (issue #94); other
services verify with the public key and cannot mint tokens. JWTs
carry the user's token_version, bumped on password change/reset.
Programmatic access uses scoped, expirable per-user API keys; only
hashes are stored and the plaintext is shown once at creation.

Auth enforcement on the existing robot endpoints is slice 2; this
module only adds the account endpoints and the require_auth /
require_admin decorators for later use.
"""

from robot_service.infra.errors import ApiError

import hashlib
import ipaddress
import json
import logging
import os
import re
import secrets
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone
from functools import wraps

from flask import g, jsonify, request
from werkzeug.security import check_password_hash, generate_password_hash

from sqlalchemy.exc import IntegrityError

from robot_service.auth_tokens import (
    TokenError,
    derive_private_key,
    issue_token,
    private_key_from_seed,
    verify_token,
)
from robot_service.domain.account import (
    ROLE_ADMIN,
    ROLE_PLAYER,
    ApiKey,
    InviteCode,
    PasswordResetToken,
    User,
)
from robot_service.infra.db import db, touch_lock
from robot_service.infra.rate_limit import (
    RateLimitExceeded,
    check_rate_limit,
    clear_rate_limit,
    record_rate_limit,
)

logger = logging.getLogger(__name__)

USERNAME_RE = re.compile(r'^[A-Za-z0-9_.-]{3,32}$')
# Names registration must never hand out: staff impersonation, and
# the legacy-test-* prefix the launch cleanup inventories by
# (docs/public-launch-checklist.md section 1) -- a public account
# under that prefix would be mistaken for test seeding. The seeded
# admin bypasses register(), so ADMIN_USERNAME=admin still works.
RESERVED_USERNAMES = frozenset({
    'admin', 'administrator', 'support', 'system', 'root',
    'moderator', 'official',
})
RESERVED_USERNAME_PREFIXES = ('legacy-test-',)
MIN_PASSWORD_LENGTH = 10
MAX_PASSWORD_LENGTH = 256
DEFAULT_INVITE_EXPIRY_DAYS = 7
DEFAULT_API_KEY_EXPIRY_DAYS = 365
MAX_API_KEYS_PER_USER = 20
# battles:* scopes gate the agent battle API on championship-service
# (docs/agentic-cli.md); they are never in the default set, so a key
# only spends battle budget when its creator asked for that scope.
API_KEY_SCOPES = (
    'robots:read', 'robots:write', 'battles:read', 'battles:write')
DEFAULT_API_KEY_SCOPES = ['robots:read', 'robots:write']
PASSWORD_RESET_TTL_HOURS = 1
DEFAULT_TOKEN_TTL_HOURS = 24
MIN_SECRET_LENGTH = 32

# Verified against when the username does not exist, so login timing
# does not reveal which usernames are registered.
_DUMMY_HASH = generate_password_hash('not-a-real-password')


class AuthError(ApiError):
    code = 'auth_error'


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


def _hash_secret(value: str) -> str:
    return hashlib.sha256(value.encode('utf-8')).hexdigest()


def _signing_key():
    """Ed25519 private key; only this service ever sees it (#94).

    AUTH_SIGNING_PRIVATE_KEY (base64url 32-byte seed) wins; otherwise
    derive domain-separated from the legacy AUTH_SECRET_KEY, which
    likewise only this service receives now.
    """
    seed = os.environ.get('AUTH_SIGNING_PRIVATE_KEY', '').strip()
    if seed:
        try:
            return private_key_from_seed(seed)
        except TokenError as error:
            raise AuthError(
                'AUTH_SIGNING_PRIVATE_KEY is invalid',
                status=500) from error
    secret = os.environ.get('AUTH_SECRET_KEY', '')
    if len(secret) < MIN_SECRET_LENGTH:
        raise AuthError(
            'AUTH_SIGNING_PRIVATE_KEY or AUTH_SECRET_KEY (min %d '
            'chars) is not configured' % MIN_SECRET_LENGTH,
            status=500,
        )
    return derive_private_key(secret)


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


# Only these values open registration; anything else (unset, empty,
# or a typo) keeps the invite gate on, so a misconfigured deploy
# fails closed instead of silently opening signup.
_INVITE_NOT_REQUIRED_VALUES = frozenset({'false', '0', 'no', 'off'})
_INVITE_REQUIRED_VALUES = frozenset({'true', '1', 'yes', 'on'})


def registration_invite_required() -> bool:
    """Whether registering needs an invite code.

    REGISTRATION_INVITE_REQUIRED defaults to true (invite-only while
    testing); flip it to false in the host .env at public launch to
    open registration (docs/public-launch-checklist.md section 3).
    Read per call so the flag is the single source of truth for both
    the register endpoint and the web UI (via
    GET /auth/registration-config).
    """
    raw = os.environ.get('REGISTRATION_INVITE_REQUIRED', '')
    value = raw.strip().lower()
    if value in _INVITE_NOT_REQUIRED_VALUES:
        return False
    if value and value not in _INVITE_REQUIRED_VALUES:
        logger.warning(
            'Ignoring invalid REGISTRATION_INVITE_REQUIRED=%r; '
            'invite code stays required', raw)
    return True


def _client_ip():
    """Client address for rate-limit buckets.

    The web tier calls this service server-side, so without help every
    login would share the web container's IP. In production Caddy
    appends the real client address as the LAST X-Forwarded-For hop
    and the web tier forwards only that hop; taking the last entry
    (validated as an IP) means a spoofed client-supplied prefix can
    never choose its own rate-limit bucket (#94). Locally the header
    is ignored unless TRUST_PROXY_HEADERS=true.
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
    if not isinstance(password, str) \
            or len(password) < MIN_PASSWORD_LENGTH \
            or len(password) > MAX_PASSWORD_LENGTH:
        raise AuthError(
            'password must be %d-%d characters'
            % (MIN_PASSWORD_LENGTH, MAX_PASSWORD_LENGTH))


def get_user_by_username(username: str):
    return db.session.execute(
        db.select(User).where(User.username == username)
    ).scalar_one_or_none()


def register(username, password, invite_code) -> User:
    _rate_limit(
        'register', _client_ip(),
        _env_int('REGISTER_RATE_LIMIT_PER_HOUR', 20), 3600)
    username = normalize_username(username)
    if username in RESERVED_USERNAMES or username.startswith(
            RESERVED_USERNAME_PREFIXES):
        raise AuthError('username is reserved', status=409)
    validate_password(password)
    invite = None
    now = _utcnow()
    if registration_invite_required():
        if not invite_code or not isinstance(invite_code, str):
            raise AuthError('an invite code is required', status=403)
        invite = db.session.execute(
            db.select(InviteCode).where(
                InviteCode.code_hash == _hash_secret(invite_code.strip()))
        ).scalar_one_or_none()
        if invite is None or invite.used_at is not None:
            raise AuthError('invalid invite code', status=403)
        if invite.expires_at is not None and invite.expires_at <= now:
            raise AuthError('invite code expired', status=403)
    # Open registration (flag off): a supplied invite_code is ignored
    # and not consumed, so outstanding codes stay usable if the gate
    # is ever turned back on.
    if get_user_by_username(username) is not None:
        raise AuthError('username already taken', status=409)

    # Hash before claiming so the atomic claim below is the last step.
    user = User(
        username=username,
        password_hash=generate_password_hash(password),
        role=ROLE_PLAYER,
    )
    db.session.add(user)
    try:
        db.session.flush()
    except IntegrityError as error:
        # Username race: unique constraint is the authority (#94).
        db.session.rollback()
        raise AuthError('username already taken', status=409) from error
    if invite is not None:
        # Atomic single-use claim (#94): exactly one concurrent
        # registration can flip used_at from NULL; losers roll back
        # their just-created user row with the transaction.
        claimed = db.session.execute(
            db.update(InviteCode)
            .where(
                InviteCode.id == invite.id,
                InviteCode.used_at.is_(None),
                db.or_(InviteCode.expires_at.is_(None),
                       InviteCode.expires_at > now),
            )
            .values(used_by=user.id, used_at=now)
        ).rowcount
        if claimed != 1:
            db.session.rollback()
            raise AuthError('invalid invite code', status=403)
    db.session.commit()
    return user


def login(username, password):
    """Return (user, token). Raises AuthError(401) on bad credentials."""
    if not isinstance(username, str) or not isinstance(password, str):
        raise AuthError('invalid username or password', status=401)
    if len(password) > MAX_PASSWORD_LENGTH:
        raise AuthError('invalid username or password', status=401)
    # Validate the username shape before any rate-limit bucket
    # (#146): registered usernames are 3-32 chars of [A-Za-z0-9_.-]
    # (normalize_username), so anything else cannot match an account.
    # Recording attacker-chosen usernames of unbounded length as
    # limiter keys was an unauthenticated memory-exhaustion hole, and
    # rejecting here also skips the dummy-hash scrypt. The generic
    # 401 keeps malformed and merely-wrong indistinguishable.
    normalized = username.strip().lower()
    if not USERNAME_RE.match(normalized):
        raise AuthError('invalid username or password', status=401)
    client_ip = _client_ip()
    # Per-IP buckets (#94), checked before the password: per IP
    # across accounts (spraying) and per IP+account. The IP bucket
    # goes first (#146) so once it rejects, a flood stops inserting
    # fresh username keys into the other bucket. 0 disables a bucket.
    # These only ever throttle the address making the attempts, so
    # they cannot lock the account owner out from their own address.
    _rate_limit(
        'login-ip', client_ip,
        _env_int('LOGIN_IP_RATE_LIMIT_PER_MINUTE', 100), 60)
    _rate_limit(
        'login', '%s:%s' % (client_ip, normalized),
        _env_int('LOGIN_RATE_LIMIT_PER_MINUTE', 20), 60)
    user = get_user_by_username(normalized)
    # OAuth-only accounts have no password hash; dummy keeps timing.
    password_hash = (user.password_hash if user and user.password_hash
                     else _DUMMY_HASH)
    account_limit = _env_int(
        'LOGIN_ACCOUNT_RATE_LIMIT_PER_MINUTE', 30)
    if not check_password_hash(password_hash, password) \
            or user is None or not user.is_active:
        # Per-account bucket (GHSA-579m-cx82-74gj): failures only,
        # recorded after the password check, never a pre-check. The
        # old shape counted every attempt keyed on the username
        # alone and rejected before verifying, so ~30 junk logins a
        # minute from anywhere hard-blocked the owner's correct
        # password indefinitely. Now a correct password always gets
        # through (and clears the bucket below); failed attempts
        # past the limit get a progressive Retry-After (1, 2, 4, ...
        # capped at the 60s window) instead of a plain 401. The
        # bucket is recorded for unknown usernames too, so the
        # 401/429 shape does not reveal which usernames exist.
        failures = record_rate_limit(
            'login-account', normalized, account_limit, 60)
        if account_limit > 0 and failures > account_limit:
            excess = failures - account_limit
            raise AuthError(
                'too many requests, try again later', status=429,
                retry_after=min(60, 2 ** min(excess - 1, 6)))
        raise AuthError('invalid username or password', status=401)
    if not user.password_hash:
        raise AuthError('invalid username or password', status=401)
    clear_rate_limit(
        'login-account', normalized, account_limit, 60)
    return user, token_for(user)


def token_for(user: User) -> str:
    return issue_token(
        {
            'sub': str(user.id),
            'username': user.username,
            'role': user.role,
            'tv': user.token_version or 0,
        },
        _signing_key(),
        _token_ttl_seconds(),
    )


def _revoke_api_keys(user: User):
    """Revoke every active API key (#162): credential rotation must
    kill a stolen key too, not just JWTs. Caller commits."""
    now = _utcnow()
    keys = db.session.execute(
        db.select(ApiKey).where(
            ApiKey.user_id == user.id,
            ApiKey.revoked_at.is_(None))).scalars().all()
    for key in keys:
        key.revoked_at = now
    return len(keys)


def change_password(user: User, current_password, new_password):
    """Change password; revokes every existing JWT via token_version
    and every API key (#162).

    Returns a fresh token for the current session.
    """
    # Rate-limit before the scrypt (#162): a stolen session must not
    # brute-force the current password at full hash speed on the
    # single worker. Per user+IP; 0 disables.
    _rate_limit(
        'change-password', '%s:%s' % (_client_ip(), user.id),
        _env_int('CHANGE_PASSWORD_RATE_LIMIT_PER_HOUR', 10), 3600)
    if not isinstance(current_password, str) \
            or len(current_password) > MAX_PASSWORD_LENGTH \
            or not user.password_hash \
            or not check_password_hash(
                user.password_hash, current_password):
        raise AuthError('current password is incorrect', status=401)
    validate_password(new_password)
    if check_password_hash(user.password_hash, new_password):
        raise AuthError('new password must differ from the current one')
    user.password_hash = generate_password_hash(new_password)
    user.token_version = (user.token_version or 0) + 1
    _revoke_api_keys(user)
    db.session.commit()
    return token_for(user)


def create_password_reset(admin: User, user: User):
    """Return (reset_token_row, plaintext). Shown only here (#94).

    Issuing a new token invalidates any outstanding ones for the user.
    """
    now = _utcnow()
    outstanding = db.session.execute(
        db.select(PasswordResetToken).where(
            PasswordResetToken.user_id == user.id,
            PasswordResetToken.used_at.is_(None))
    ).scalars().all()
    for row in outstanding:
        row.used_at = now
    plaintext = 'rst_' + secrets.token_urlsafe(32)
    row = PasswordResetToken(
        user_id=user.id,
        token_hash=_hash_secret(plaintext),
        created_by=admin.id,
        expires_at=now + timedelta(hours=PASSWORD_RESET_TTL_HOURS),
    )
    db.session.add(row)
    db.session.commit()
    return row, plaintext


def reset_password(token_value, new_password):
    """Consume an admin-issued reset token atomically (#94)."""
    _rate_limit(
        'password-reset', _client_ip(),
        _env_int('PASSWORD_RESET_RATE_LIMIT_PER_HOUR', 20), 3600)
    validate_password(new_password)
    if not token_value or not isinstance(token_value, str):
        raise AuthError('invalid reset token', status=403)
    row = db.session.execute(
        db.select(PasswordResetToken).where(
            PasswordResetToken.token_hash
            == _hash_secret(token_value.strip()))
    ).scalar_one_or_none()
    now = _utcnow()
    if row is None or row.used_at is not None:
        raise AuthError('invalid reset token', status=403)
    if row.expires_at <= now:
        raise AuthError('reset token expired', status=403)
    user = db.session.get(User, row.user_id)
    if user is None or not user.is_active:
        raise AuthError('invalid reset token', status=403)
    password_hash = generate_password_hash(new_password)
    claimed = db.session.execute(
        db.update(PasswordResetToken)
        .where(
            PasswordResetToken.id == row.id,
            PasswordResetToken.used_at.is_(None),
            PasswordResetToken.expires_at > now,
        )
        .values(used_at=now)
    ).rowcount
    if claimed != 1:
        db.session.rollback()
        raise AuthError('invalid reset token', status=403)
    user.password_hash = password_hash
    user.token_version = (user.token_version or 0) + 1
    _revoke_api_keys(user)
    db.session.commit()
    return user


def create_invite(admin: User, expires_in_days=None):
    """Return (invite, plaintext_code). The code is shown only here.

    Invites expire by default (#94): 7 days unless the admin asks
    for a different positive lifetime.
    """
    if expires_in_days is None:
        expires_in_days = DEFAULT_INVITE_EXPIRY_DAYS
    # Bounded (#162): an unbounded value overflowed timedelta into
    # a 500, and a near-permanent invite defeats expiry anyway.
    if isinstance(expires_in_days, bool) \
            or not isinstance(expires_in_days, int) \
            or expires_in_days <= 0 or expires_in_days > 365:
        raise AuthError(
            'expires_in_days must be a positive integer (max 365)')
    code = 'inv_' + secrets.token_urlsafe(24)
    invite = InviteCode(
        code_hash=_hash_secret(code),
        created_by=admin.id,
        expires_at=_utcnow() + timedelta(days=expires_in_days),
    )
    db.session.add(invite)
    db.session.commit()
    return invite, code


def create_api_key(user: User, name, scopes=None, expires_in_days=None):
    """Return (api_key, plaintext_key). The key is shown only here.

    Scoped and expirable (#94): defaults to robots:read+write for
    365 days; expires_in_days=0 is rejected rather than meaning
    "never" so a key cannot silently become permanent.
    """
    if not isinstance(name, str) or not name.strip() or len(name) > 64:
        raise AuthError('api key name is required (max 64 characters)')
    if scopes is None:
        scopes = list(DEFAULT_API_KEY_SCOPES)
    if not isinstance(scopes, list) or not scopes \
            or any(scope not in API_KEY_SCOPES for scope in scopes):
        raise AuthError(
            'scopes must be a non-empty subset of %s'
            % (', '.join(API_KEY_SCOPES)))
    scopes = sorted(set(scopes))
    if expires_in_days is None:
        expires_in_days = DEFAULT_API_KEY_EXPIRY_DAYS
    if isinstance(expires_in_days, bool) \
            or not isinstance(expires_in_days, int) \
            or expires_in_days <= 0 or expires_in_days > 3650:
        raise AuthError(
            'expires_in_days must be a positive integer (max 3650)')
    # Count-then-insert must be atomic against concurrent key
    # creation for the same user: lock the user row in a fresh
    # transaction (see infra.db.touch_lock); the commit below
    # persists the key and releases it.
    user_id = user.id
    db.session.rollback()
    if not touch_lock(User, user_id, 'token_version'):
        db.session.rollback()
        raise AuthError('user not found', status=404)
    active = db.session.execute(
        db.select(db.func.count()).select_from(ApiKey).where(
            ApiKey.user_id == user_id,
            ApiKey.revoked_at.is_(None))
    ).scalar_one()
    if active >= MAX_API_KEYS_PER_USER:
        db.session.rollback()
        raise AuthError(
            'too many active api keys (max %d); revoke one first'
            % MAX_API_KEYS_PER_USER, status=403)
    plaintext = 'rck_' + secrets.token_urlsafe(32)
    api_key = ApiKey(
        user_id=user_id,
        name=name.strip(),
        key_prefix=plaintext[:12],
        key_hash=_hash_secret(plaintext),
        scopes=','.join(scopes),
        expires_at=_utcnow() + timedelta(days=expires_in_days),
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
    g.api_key_scopes = None
    api_key_value = request.headers.get('X-Api-Key')
    if api_key_value:
        api_key = db.session.execute(
            db.select(ApiKey).where(
                ApiKey.key_hash == _hash_secret(api_key_value.strip()))
        ).scalar_one_or_none()
        now = _utcnow()
        if api_key is None or api_key.revoked_at is not None \
                or (api_key.expires_at is not None
                    and api_key.expires_at <= now):
            # Throttle invalid-key probing per client IP (#94),
            # then fall through (#162): a stale X-Api-Key header
            # must not mask an otherwise valid JWT session.
            _rate_limit(
                'api-key-invalid', _client_ip(),
                _env_int('API_KEY_INVALID_RATE_LIMIT_PER_MINUTE', 60), 60)
            api_key = None
        if api_key is not None:
            user = db.session.get(User, api_key.user_id)
            if user is None or not user.is_active:
                return None, None
            _rate_limit(
                'api-key', str(api_key.id),
                _env_int('API_KEY_RATE_LIMIT_PER_MINUTE', 600), 60)
            # Batch last_used_at writes (#94): at most one per
            # 5 minutes.
            if api_key.last_used_at is None \
                    or api_key.last_used_at < now - timedelta(minutes=5):
                api_key.last_used_at = now
                db.session.commit()
            g.api_key_scopes = api_key.scope_list()
            return user, 'api_key'

    header = request.headers.get('Authorization', '')
    if header.startswith('Bearer '):
        try:
            claims = verify_token(
                header[len('Bearer '):].strip(),
                _signing_key().public_key())
        except (TokenError, AuthError):
            return None, None
        user = db.session.get(User, claims.get('sub'))
        if user is None or not user.is_active:
            return None, None
        # Password change/reset bumps token_version, killing every
        # JWT issued before it (#94).
        if claims.get('tv', 0) != (user.token_version or 0):
            return None, None
        return user, 'jwt'
    return None, None


def require_auth(jwt_only=False, scope=None):
    """Decorator: 401 unless authenticated. Sets g.current_user and
    g.auth_method. jwt_only=True for credential management, so a leaked
    API key cannot mint or revoke keys/invites. scope=... additionally
    requires that scope when authenticating with an API key (#94);
    JWT sessions are unscoped."""
    def decorator(view):
        @wraps(view)
        def wrapped(*args, **kwargs):
            try:
                user, method = authenticate()
            except AuthError as error:
                response = jsonify(error=error.message,
                                   code=error.code)
                if error.retry_after:
                    response.headers['Retry-After'] = str(error.retry_after)
                return response, error.status
            if user is None or (jwt_only and method != 'jwt'):
                return jsonify(error='authentication required',
                           code='unauthorized'), 401
            if scope is not None and method == 'api_key' \
                    and scope not in (g.api_key_scopes or []):
                return jsonify(
                    error='api key lacks required scope: %s' % scope,
                    code='forbidden'), 403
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
            return jsonify(error='admin role required',
                           code='forbidden'), 403
        return view(*args, **kwargs)
    return wrapped


# --- GitHub OAuth (#270) -------------------------------------------
# Public-launch auth: GitHub OAuth first (owner decision
# 2026-12-09; non-developer audience is not a concern because
# standings/recordings are guest-readable). Disabled unless
# GITHUB_OAUTH_CLIENT_ID, GITHUB_OAUTH_CLIENT_SECRET and
# GITHUB_OAUTH_CALLBACK_URL are all set, so the invite-era
# username/password flow is unchanged during the soak. The web
# tier owns the browser redirect + CSRF state cookie and posts
# the code here server-side; the client secret never leaves this
# service. No OAuth scopes are requested: the token only reads
# the public profile (numeric id + login) from GET /user, and is
# discarded after the exchange (never stored).

GITHUB_TOKEN_URL = 'https://github.com/login/oauth/access_token'
GITHUB_USER_URL = 'https://api.github.com/user'


def github_oauth_config():
    client_id = os.environ.get('GITHUB_OAUTH_CLIENT_ID', '').strip()
    client_secret = os.environ.get(
        'GITHUB_OAUTH_CLIENT_SECRET', '').strip()
    callback = os.environ.get(
        'GITHUB_OAUTH_CALLBACK_URL', '').strip()
    if not (client_id and client_secret and callback):
        return None
    parsed = urllib.parse.urlparse(callback)
    if parsed.scheme != 'https' and parsed.hostname not in (
            'localhost', '127.0.0.1'):
        logger.warning(
            'GITHUB_OAUTH_CALLBACK_URL must be https; OAuth disabled')
        return None
    return {'client_id': client_id, 'client_secret': client_secret,
            'callback_url': callback}


def github_oauth_enabled() -> bool:
    return github_oauth_config() is not None


def _github_http_json(url, form=None, access_token=None):
    """One GitHub API call; isolated so tests can stub it."""
    data = urllib.parse.urlencode(form).encode() if form else None
    request = urllib.request.Request(url, data=data, headers={
        'Accept': 'application/json',
        'User-Agent': 'robocode-championship',
        **({'Authorization': 'Bearer ' + access_token}
           if access_token else {}),
    })
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.loads(response.read().decode('utf-8'))
    except (urllib.error.URLError, ValueError, UnicodeDecodeError) \
            as error:
        raise AuthError(
            'GitHub sign-in failed, try again', status=502,
            code='github_oauth_failed') from error


def _github_username(login, github_id):
    """Ladder username for a new GitHub account.

    GitHub login lowercased/truncated; collisions (including a
    pre-existing password account with the same name -- never
    auto-linked, that would be an account-takeover path) and
    reserved names get a numeric suffix.
    """
    base = re.sub(r'[^a-z0-9_.-]', '-', login.lower()).strip('.-_')
    base = base[:32] or 'github-user'
    if len(base) < 3:
        base = (base + '-gh')[:32]
    candidate = base
    suffix = 1
    while candidate in RESERVED_USERNAMES or candidate.startswith(
            RESERVED_USERNAME_PREFIXES) or \
            get_user_by_username(candidate) is not None:
        suffix += 1
        tail = '-%d' % suffix
        candidate = base[:32 - len(tail)] + tail
        if suffix > 100:  # pathological; fall back to the id
            tail = '-%d' % github_id
            candidate = base[:32 - len(tail)] + tail
            break
    return candidate


def _claim_invite(invite_code, user):
    """Validate + atomically consume an invite for `user` (#94
    claim semantics, shared with register()). Caller commits;
    on failure the caller rolls back the pending user."""
    now = _utcnow()
    if not invite_code or not isinstance(invite_code, str):
        raise AuthError(
            'an invite code is required', status=403,
            code='invite_required')
    invite = db.session.execute(
        db.select(InviteCode).where(
            InviteCode.code_hash == _hash_secret(invite_code.strip()))
    ).scalar_one_or_none()
    if invite is None or invite.used_at is not None:
        raise AuthError('invalid invite code', status=403,
                        code='invite_required')
    if invite.expires_at is not None and invite.expires_at <= now:
        raise AuthError('invite code expired', status=403,
                        code='invite_required')
    claimed = db.session.execute(
        db.update(InviteCode)
        .where(
            InviteCode.id == invite.id,
            InviteCode.used_at.is_(None),
            db.or_(InviteCode.expires_at.is_(None),
                   InviteCode.expires_at > now),
        )
        .values(used_by=user.id, used_at=now)
    ).rowcount
    if claimed != 1:
        raise AuthError('invalid invite code', status=403,
                        code='invite_required')


def exchange_github_code(code, redirect_uri, invite_code=None,
                         link_user=None):
    """Exchange an OAuth code for a session.

    Returns (user, created, linked). Identity is the GitHub
    numeric id: a known id logs its account in (login name
    refreshed); an unknown id creates an account -- still
    invite-gated while REGISTRATION_INVITE_REQUIRED is on, so
    enabling OAuth during the soak does not bypass invites --
    unless link_user (an authenticated session) is linking it
    to their existing account.
    """
    config = github_oauth_config()
    if config is None:
        raise AuthError(
            'GitHub sign-in is not configured', status=503,
            code='github_oauth_unavailable')
    _rate_limit(
        'github-oauth', _client_ip(),
        _env_int('GITHUB_OAUTH_RATE_LIMIT_PER_HOUR', 60), 3600)
    if not code or not isinstance(code, str) or len(code) > 512:
        raise AuthError('GitHub sign-in failed, try again',
                        status=400, code='github_oauth_failed')
    if redirect_uri != config['callback_url']:
        raise AuthError('GitHub sign-in failed, try again',
                        status=400, code='github_oauth_failed')
    token_body = _github_http_json(GITHUB_TOKEN_URL, form={
        'client_id': config['client_id'],
        'client_secret': config['client_secret'],
        'code': code,
        'redirect_uri': redirect_uri,
    })
    access_token = token_body.get('access_token') \
        if isinstance(token_body, dict) else None
    if not access_token:
        raise AuthError('GitHub sign-in failed, try again',
                        status=401, code='github_oauth_failed')
    profile = _github_http_json(
        GITHUB_USER_URL, access_token=access_token)
    github_id = profile.get('id') if isinstance(profile, dict) else None
    github_login = profile.get('login') \
        if isinstance(profile, dict) else None
    if not isinstance(github_id, int) or isinstance(github_id, bool) \
            or not isinstance(github_login, str) or not github_login:
        raise AuthError('GitHub sign-in failed, try again',
                        status=502, code='github_oauth_failed')
    github_login = github_login[:64]

    existing = db.session.execute(
        db.select(User).where(User.github_id == github_id)
    ).scalar_one_or_none()
    if link_user is not None:
        if existing is not None and existing.id != link_user.id:
            raise AuthError(
                'that GitHub account is already linked to another '
                'account', status=409, code='github_already_linked')
        if not link_user.is_active:
            raise AuthError('account is deactivated', status=403)
        linked = link_user.github_id != github_id
        link_user.github_id = github_id
        link_user.github_login = github_login
        try:
            db.session.commit()
        except IntegrityError as error:
            db.session.rollback()
            raise AuthError(
                'that GitHub account is already linked to another '
                'account', status=409,
                code='github_already_linked') from error
        return link_user, False, linked
    if existing is not None:
        if not existing.is_active:
            raise AuthError('account is deactivated', status=403)
        if existing.github_login != github_login:
            existing.github_login = github_login
            db.session.commit()
        return existing, False, False

    user = User(
        username=_github_username(github_login, github_id),
        password_hash=None,
        role=ROLE_PLAYER,
        github_id=github_id,
        github_login=github_login,
    )
    db.session.add(user)
    try:
        db.session.flush()
        if registration_invite_required():
            _claim_invite(invite_code, user)
        db.session.commit()
    except AuthError:
        db.session.rollback()
        raise
    except IntegrityError as error:
        # Username/github-id race: unique constraints are the
        # authority; the loser retries and lands on the winner.
        db.session.rollback()
        raise AuthError(
            'GitHub sign-in failed, try again', status=409,
            code='github_oauth_failed') from error
    return user, True, False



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
