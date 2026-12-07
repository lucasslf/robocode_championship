from datetime import datetime, timezone
from uuid import uuid4

from robot_service.infra.db import db, UUID
from robot_service.infra.upload import robot_file_url


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


class Robot(db.Model):
    __tablename__ = 'robot'

    id = db.Column(UUID, primary_key=True, default=uuid4)
    name = db.Column(db.VARCHAR(64), nullable=False)
    # Mirror of the active version's stored jar, kept for the existing
    # RobotCreated payload / battle-service download flow.
    file_name = db.Column(db.VARCHAR(128), nullable=False)
    # Nullable: a null owner means unclaimed (docs/unclaimed-legacy.md).
    # Unclaimed robots are admin-managed; no placeholder/fake user is
    # ever created to stand in for the original author.
    owner_id = db.Column(UUID, db.ForeignKey('user.id'), nullable=True)
    # Original author display name for legacy imports, recorded at
    # import time so attribution is always clear even while the robot
    # is unclaimed. Null for ordinary uploads (the owner is the
    # author) and for robots imported before this column existed.
    author_name = db.Column(db.VARCHAR(128), nullable=True)
    # Author-written markdown page (#224), owner-edited, rendered
    # sanitized by the web tier (raw HTML never rendered).
    author_markdown = db.Column(db.Text, nullable=True)
    ai_built = db.Column(db.Boolean, nullable=False, default=False)
    ladder_participation = db.Column(db.Boolean, nullable=False, default=True)
    # Opt-out default: other players may include this robot in private
    # ladders unless the owner disables it.
    private_ladder_allowed = db.Column(db.Boolean, nullable=False, default=True)
    created_at = db.Column(db.DateTime, nullable=False, default=_utcnow)
    deleted_at = db.Column(db.DateTime, nullable=True)

    versions = db.relationship(
        'RobotVersion', back_populates='robot',
        order_by='RobotVersion.created_at')

    def _owner_username(self):
        if not self.owner_id:
            return None
        from robot_service.domain.account import User
        owner = db.session.get(User, self.owner_id)
        return owner.username if owner else None

    @property
    def active_version(self):
        for version in self.versions:
            if version.is_active:
                return version
        return None

    def serialize(self):
        active = self.active_version
        return {
            'id': str(self.id),
            'name': self.name,
            'file_name': self.file_name,
            'url': robot_file_url(self.file_name),
            'owner_id': str(self.owner_id) if self.owner_id else None,
            'owner_username': self._owner_username(),
            'author_name': self.author_name,
            'author_markdown': self.author_markdown,
            'unclaimed': self.owner_id is None,
            'ai_built': bool(self.ai_built),
            # Phase 1.5 runtime declaration of the active version
            # (docs/phase-1.5-agentic.md); additive, defaults are
            # the Phase 1 java/jvm/no-protocol robot.
            'language': active.language if active else 'java',
            'runtime': active.runtime if active else 'jvm',
            'protocol_version': (active.protocol_version
                                 if active else None),
            'ladder_participation': bool(self.ladder_participation),
            'private_ladder_allowed': bool(self.private_ladder_allowed),
            'active_version_id': str(active.id) if active else None,
            'active_version': active.serialize() if active else None,
            'created_at': self.created_at.isoformat() if self.created_at else None,
            'deleted_at': self.deleted_at.isoformat() if self.deleted_at else None,
        }


class RobotVersion(db.Model):
    __tablename__ = 'robot_version'

    id = db.Column(UUID, primary_key=True, default=uuid4)
    robot_id = db.Column(UUID, db.ForeignKey('robot.id'), nullable=False, index=True)
    version_label = db.Column(db.VARCHAR(64), nullable=True)
    classname = db.Column(db.VARCHAR(255), nullable=True)
    file_name = db.Column(db.VARCHAR(128), nullable=False)
    # SHA-256 of the stored jar, recorded at upload (battle-runner
    # slice 3). Nullable: versions uploaded before this column
    # existed are backfilled from the stored jar on startup.
    jar_sha256 = db.Column(db.VARCHAR(64), nullable=True)
    # Phase 1.5 extensible runtime declaration
    # (docs/phase-1.5-agentic.md), per version so a robot can
    # change language/runtime in Phase 2 without a schema change.
    # Defaults are the only Phase 1 robot: a Java jar on the JVM
    # speaking no per-turn protocol (protocol_version null).
    # Anything else is a Phase 2 declaration and is rejected at
    # upload while PHASE2_ROBOTS_ENABLED is off (service layer).
    language = db.Column(
        db.VARCHAR(32), nullable=False, default='java')
    runtime = db.Column(
        db.VARCHAR(32), nullable=False, default='jvm')
    protocol_version = db.Column(db.VARCHAR(16), nullable=True)
    # Upload idempotency (docs/agentic-cli.md): when the uploader
    # sends an Idempotency-Key, (upload_actor_id, key) identifies
    # the request and the fingerprint pins its payload, so an agent
    # retry returns this version instead of creating a duplicate
    # robot/version. All three null for uploads without a key
    # (e.g. the web UI). The actor is the authenticated uploader,
    # which may differ from the robot owner only for admin legacy
    # imports.
    upload_actor_id = db.Column(UUID, nullable=True)
    upload_idempotency_key = db.Column(db.VARCHAR(128), nullable=True)
    upload_fingerprint = db.Column(db.VARCHAR(64), nullable=True)
    __table_args__ = (
        db.UniqueConstraint(
            'upload_actor_id', 'upload_idempotency_key',
            name='uq_robot_version_upload_idempotency'),
    )
    # Exactly one active version per robot (enforced in the service).
    is_active = db.Column(db.Boolean, nullable=False, default=False)
    created_at = db.Column(db.DateTime, nullable=False, default=_utcnow)

    robot = db.relationship('Robot', back_populates='versions')

    def serialize(self):
        return {
            'id': str(self.id),
            'robot_id': str(self.robot_id),
            'version_label': self.version_label,
            'classname': self.classname,
            'file_name': self.file_name,
            'jar_sha256': self.jar_sha256,
            'language': self.language or 'java',
            'runtime': self.runtime or 'jvm',
            'protocol_version': self.protocol_version,
            'url': robot_file_url(self.file_name),
            'is_active': bool(self.is_active),
            'created_at': self.created_at.isoformat() if self.created_at else None,
        }

