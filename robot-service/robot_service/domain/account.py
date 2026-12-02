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
    password_hash = db.Column(db.VARCHAR(255), nullable=False)
    role = db.Column(db.VARCHAR(16), nullable=False, default=ROLE_PLAYER)
    is_active = db.Column(db.Boolean, nullable=False, default=True)
    created_at = db.Column(db.DateTime, nullable=False, default=_utcnow)

    def serialize(self):
        return {
            'id': str(self.id),
            'username': self.username,
            'role': self.role,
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
    created_at = db.Column(db.DateTime, nullable=False, default=_utcnow)
    last_used_at = db.Column(db.DateTime, nullable=True)
    revoked_at = db.Column(db.DateTime, nullable=True)

    def serialize(self):
        return {
            'id': str(self.id),
            'name': self.name,
            'key_prefix': self.key_prefix,
            'created_at': self.created_at.isoformat() if self.created_at else None,
            'last_used_at': (
                self.last_used_at.isoformat() if self.last_used_at else None
            ),
            'revoked': self.revoked_at is not None,
        }
