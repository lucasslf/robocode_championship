from datetime import datetime, timezone
from uuid import uuid4

from robot_service.infra.db import db, UUID

ROLE_ADMIN = 'admin'
ROLE_PLAYER = 'player'


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


class User(db.Model):
    __tablename__ = 'user'

    id = db.Column(UUID, primary_key=True, default=uuid4)
    # Stored lowercased; usernames are case-insensitive.
    username = db.Column(db.VARCHAR(32), nullable=False, unique=True)
    # Null for GitHub-OAuth-only accounts (#270): no password login
    # until the user sets one via an admin-issued reset token.
    password_hash = db.Column(db.VARCHAR(255), nullable=True)
    # GitHub numeric id is the stable identity (#270); login is
    # display/link state only and may change on GitHub's side.
    github_id = db.Column(db.BigInteger, nullable=True, unique=True)
    github_login = db.Column(db.VARCHAR(64), nullable=True)
    role = db.Column(db.VARCHAR(16), nullable=False, default=ROLE_PLAYER)
    is_active = db.Column(db.Boolean, nullable=False, default=True)
    # Bumped on password change/reset; JWTs carry it as `tv` and are
    # rejected once it moves, so old sessions die immediately (#94).
    token_version = db.Column(
        db.Integer, nullable=False, default=0, server_default='0')
    created_at = db.Column(db.DateTime, nullable=False, default=_utcnow)

    def serialize(self):
        return {
            'id': str(self.id),
            'username': self.username,
            'role': self.role,
            'github_login': self.github_login,
        }


class InviteCode(db.Model):
    """Single-use registration invite. Only the SHA-256 hash is stored;
    the plaintext code is shown once, when the admin creates it."""

    __tablename__ = 'invite_code'

    id = db.Column(UUID, primary_key=True, default=uuid4)
    code_hash = db.Column(db.VARCHAR(64), nullable=False, unique=True)
    created_by = db.Column(UUID, db.ForeignKey('user.id'), nullable=False)
    used_by = db.Column(UUID, db.ForeignKey('user.id'), nullable=True)
    created_at = db.Column(db.DateTime, nullable=False, default=_utcnow)
    expires_at = db.Column(db.DateTime, nullable=True)
    used_at = db.Column(db.DateTime, nullable=True)


class ApiKey(db.Model):
    """Per-user API key for programmatic access. Only the SHA-256 hash
    is stored; the plaintext key is shown once, at creation."""

    __tablename__ = 'api_key'

    id = db.Column(UUID, primary_key=True, default=uuid4)
    user_id = db.Column(UUID, db.ForeignKey('user.id'), nullable=False)
    name = db.Column(db.VARCHAR(64), nullable=False)
    # Leading characters of the key, for identification in listings.
    key_prefix = db.Column(db.VARCHAR(16), nullable=False)
    key_hash = db.Column(db.VARCHAR(64), nullable=False, unique=True)
    # Comma-separated scopes (#94); legacy rows are null and treated
    # as the default robot read/write scope until they expire/revoke.
    scopes = db.Column(db.VARCHAR(255), nullable=True)
    expires_at = db.Column(db.DateTime, nullable=True)
    created_at = db.Column(db.DateTime, nullable=False, default=_utcnow)
    last_used_at = db.Column(db.DateTime, nullable=True)
    revoked_at = db.Column(db.DateTime, nullable=True)

    def scope_list(self):
        if not self.scopes:
            return ['robots:read', 'robots:write']
        return [scope for scope in self.scopes.split(',') if scope]

    def serialize(self):
        return {
            'id': str(self.id),
            'name': self.name,
            'key_prefix': self.key_prefix,
            'scopes': self.scope_list(),
            'expires_at': (
                self.expires_at.isoformat() if self.expires_at else None),
            'created_at': self.created_at.isoformat() if self.created_at else None,
            'last_used_at': (
                self.last_used_at.isoformat() if self.last_used_at else None
            ),
            'revoked': self.revoked_at is not None,
        }


class PasswordResetToken(db.Model):
    """Admin-issued, single-use password reset token (#94).

    There is no email delivery, so an admin creates one and hands it
    to the user out of band. Only the SHA-256 hash is stored; the
    plaintext is shown once. Short-lived by default (1 hour).
    """

    __tablename__ = 'password_reset_token'

    id = db.Column(UUID, primary_key=True, default=uuid4)
    user_id = db.Column(UUID, db.ForeignKey('user.id'), nullable=False)
    token_hash = db.Column(db.VARCHAR(64), nullable=False, unique=True)
    created_by = db.Column(UUID, db.ForeignKey('user.id'), nullable=False)
    created_at = db.Column(db.DateTime, nullable=False, default=_utcnow)
    expires_at = db.Column(db.DateTime, nullable=False)
    used_at = db.Column(db.DateTime, nullable=True)
