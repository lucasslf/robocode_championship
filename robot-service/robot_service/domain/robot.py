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
    # Nullable for robots created before ownership existed; those are
    # admin-managed until claimed/assigned in a later slice.
    owner_id = db.Column(UUID, db.ForeignKey('user.id'), nullable=True)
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
            'ai_built': bool(self.ai_built),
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
            'url': robot_file_url(self.file_name),
            'is_active': bool(self.is_active),
            'created_at': self.created_at.isoformat() if self.created_at else None,
        }


class RobotDomain:
    """Compatibility wrapper kept for existing callers/tests."""

    def __init__(self, robot: Robot = None, robot_id=None, name: str = None):
        if robot:
            self._robot = robot
        elif robot_id and name:
            self._robot = Robot(id=robot_id, name=name)
        else:
            self._robot = None

    @property
    def robot(self):
        return self._robot

    def add_file(self, file):
        from robot_service.infra.upload import save_robot_file
        self._robot.file_name = save_robot_file(file)

    def serialize(self):
        if not self._robot:
            return {}
        return self._robot.serialize()
