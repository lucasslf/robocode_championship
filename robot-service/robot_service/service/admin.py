"""Admin janitor operations (app slice 8).

Removing a user is a deactivation, not a hard delete: the account row
and battle history stay, login/API-key/JWT access stops immediately
(robot-service checks is_active in the DB on every request), all API
keys are revoked, and the user's live robots are soft-deleted with
ladder participation switched off so public-ladder sync drops them.
Reactivating restores login only; revoked keys and deleted robots are
not resurrected.

Hard purge (docs/unclaimed-legacy.md) is the takedown follow-through:
admin-session only, only for an already soft-deleted robot, and only
with the exact robot name re-typed plus a reason. It removes the
robot row, its version rows, and its stored jars from this service.
It does not purge championship-service standings/results or
battle-service recordings; those remain a separate launch gate.
"""

import logging
from datetime import datetime, timezone
from uuid import UUID

from robot_service.domain.account import ROLE_ADMIN, ApiKey, InviteCode, User
from robot_service.domain.robot import Robot, RobotVersion
from robot_service.infra.db import db
from robot_service.infra.upload import delete_robot_file
from robot_service.service.auth import AuthError

logger = logging.getLogger(__name__)


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


def _get_user(user_id):
    try:
        user_id = UUID(str(user_id))
    except (ValueError, AttributeError):
        raise AuthError('user not found', status=404)
    user = db.session.get(User, user_id)
    if user is None:
        raise AuthError('user not found', status=404)
    return user


def _serialize_user(user):
    robot_count = db.session.execute(
        db.select(db.func.count()).select_from(Robot).where(
            Robot.owner_id == user.id, Robot.deleted_at.is_(None))
    ).scalar_one()
    active_keys = db.session.execute(
        db.select(db.func.count()).select_from(ApiKey).where(
            ApiKey.user_id == user.id, ApiKey.revoked_at.is_(None))
    ).scalar_one()
    return {
        **user.serialize(),
        'is_active': bool(user.is_active),
        'created_at': user.created_at.isoformat() if user.created_at else None,
        'robot_count': robot_count,
        'active_api_key_count': active_keys,
    }


def list_users():
    users = db.session.execute(
        db.select(User).order_by(User.created_at, User.username)
    ).scalars().all()
    return [_serialize_user(user) for user in users]


def _soft_delete_robot(robot, now):
    if robot.deleted_at is None:
        robot.deleted_at = now
    robot.ladder_participation = False
    robot.private_ladder_allowed = False


def deactivate_user(admin, user_id):
    user = _get_user(user_id)
    if user.id == admin.id:
        raise AuthError('you cannot deactivate your own account', status=400)
    if user.role == ROLE_ADMIN and user.is_active:
        active_admins = db.session.execute(
            db.select(db.func.count()).select_from(User).where(
                User.role == ROLE_ADMIN, User.is_active.is_(True))
        ).scalar_one()
        if active_admins <= 1:
            raise AuthError(
                'cannot deactivate the last active admin', status=400)
    now = _utcnow()
    user.is_active = False
    # Bump token_version (#162): without it, reactivating within
    # the JWT lifetime resurrects the pre-deactivation token.
    user.token_version = (user.token_version or 0) + 1
    keys = db.session.execute(
        db.select(ApiKey).where(
            ApiKey.user_id == user.id, ApiKey.revoked_at.is_(None))
    ).scalars().all()
    for key in keys:
        key.revoked_at = now
    robots = db.session.execute(
        db.select(Robot).where(
            Robot.owner_id == user.id, Robot.deleted_at.is_(None))
    ).scalars().all()
    for robot in robots:
        _soft_delete_robot(robot, now)
    db.session.commit()
    return {
        **_serialize_user(user),
        'revoked_api_keys': len(keys),
        'deleted_robots': len(robots),
    }


def reactivate_user(user_id):
    user = _get_user(user_id)
    user.is_active = True
    db.session.commit()
    return _serialize_user(user)


def list_robots(include_deleted=False):
    query = db.select(Robot).order_by(Robot.created_at)
    if not include_deleted:
        query = query.where(Robot.deleted_at.is_(None))
    robots = db.session.execute(query).scalars().all()
    return [robot.serialize() for robot in robots]


def _get_robot(robot_id):
    try:
        robot_id = UUID(str(robot_id))
    except (ValueError, AttributeError):
        raise AuthError('robot not found', status=404)
    robot = db.session.get(Robot, robot_id)
    if robot is None:
        raise AuthError('robot not found', status=404)
    return robot


def delete_robot(robot_id):
    robot = _get_robot(robot_id)
    _soft_delete_robot(robot, _utcnow())
    db.session.commit()
    logger.warning(
        'admin soft-deleted robot %s (%s, author %s, owner %s)',
        robot.id, robot.name, robot.author_name, robot.owner_id)
    return robot.serialize()


def purge_robot(admin, robot_id, confirm_robot_name, reason):
    """Hard-purge a soft-deleted robot from robot-service.

    Takedown order matters (docs/unclaimed-legacy.md): freeze first
    with soft delete, then purge. A live robot is refused (409) so
    purge can never be the first step, and the admin must re-type
    the exact robot name and give a reason, both checked before
    anything is removed. Stored jars still referenced by another
    robot/version row are retained. The DB rows go first; jar files
    are removed after commit, so a failed commit never strands a
    live row without its jar, and a failed file removal leaves an
    orphan the startup sweep reclaims.
    """
    robot = _get_robot(robot_id)
    if robot.deleted_at is None:
        raise AuthError(
            'robot must be soft-deleted before hard purge', status=409)
    if confirm_robot_name != robot.name:
        raise AuthError(
            'confirm_robot_name must match the robot name exactly',
            status=400)
    if not isinstance(reason, str) or not reason.strip():
        raise AuthError('a purge reason is required', status=400)
    reason = ' '.join(reason.split())
    if len(reason) > 200:
        raise AuthError(
            'purge reason must be at most 200 characters', status=400)

    versions = list(robot.versions)
    file_names = {robot.file_name} | {v.file_name for v in versions}
    file_names.discard(None)
    file_names.discard('')
    # A jar shared with another robot/version row (manual legacy
    # rows can share a stored name) must survive this purge.
    shared = set()
    if file_names:
        shared.update(db.session.execute(
            db.select(Robot.file_name).where(
                Robot.id != robot.id,
                Robot.file_name.in_(file_names))).scalars())
        shared.update(db.session.execute(
            db.select(RobotVersion.file_name).where(
                RobotVersion.robot_id != robot.id,
                RobotVersion.file_name.in_(file_names))).scalars())
    report = {
        'purged': True,
        'robot_id': str(robot.id),
        'name': robot.name,
        'author_name': robot.author_name,
        'owner_id': str(robot.owner_id) if robot.owner_id else None,
        'unclaimed': robot.owner_id is None,
        'versions_removed': len(versions),
        'jar_files_removed': len(file_names - shared),
        'jar_files_retained_shared': len(file_names & shared),
        # Honest scope: other services keep their own records.
        'scope': 'robot-service only; championship standings/results '
                 'and battle recordings are not purged by this '
                 'endpoint',
    }
    for version in versions:
        db.session.delete(version)
    db.session.delete(robot)
    db.session.commit()
    for file_name in sorted(file_names - shared):
        delete_robot_file(file_name)
    logger.warning(
        'admin %s (%s) hard-purged robot %s (%s, author %s, '
        'owner %s, %d versions, %d jar files): %s',
        admin.id, admin.username, report['robot_id'], report['name'],
        report['author_name'], report['owner_id'],
        report['versions_removed'], report['jar_files_removed'],
        reason)
    return report


def _username(user_id):
    if not user_id:
        return None
    user = db.session.get(User, user_id)
    return user.username if user else None


def _serialize_invite(invite):
    now = _utcnow()
    if invite.used_at is not None:
        status = 'used'
    elif invite.expires_at is not None and invite.expires_at <= now:
        status = 'expired'
    else:
        status = 'pending'
    return {
        'id': str(invite.id),
        'status': status,
        'created_by': _username(invite.created_by),
        'used_by': _username(invite.used_by),
        'created_at': invite.created_at.isoformat() if invite.created_at else None,
        'expires_at': invite.expires_at.isoformat() if invite.expires_at else None,
        'used_at': invite.used_at.isoformat() if invite.used_at else None,
    }


def list_invites():
    invites = db.session.execute(
        db.select(InviteCode).order_by(InviteCode.created_at.desc())
    ).scalars().all()
    return [_serialize_invite(invite) for invite in invites]


def revoke_invite(invite_id):
    """Delete an unused invite. Used invites stay as the audit trail
    of who registered with them."""
    try:
        invite_id = UUID(str(invite_id))
    except (ValueError, AttributeError):
        raise AuthError('invite not found', status=404)
    # Conditional delete, atomic against a registration claiming
    # the invite concurrently (register's claim is the mirror
    # conditional UPDATE): exactly one of claim/revoke wins, and
    # a used invite can never be deleted out from under the
    # audit trail by a revoke that read it as unused first.
    deleted = db.session.execute(
        db.delete(InviteCode).where(
            InviteCode.id == invite_id,
            InviteCode.used_at.is_(None))).rowcount
    if deleted == 1:
        db.session.commit()
        return
    db.session.rollback()
    invite = db.session.get(InviteCode, invite_id)
    if invite is None:
        raise AuthError('invite not found', status=404)
    raise AuthError('a used invite cannot be revoked', status=409)


def create_password_reset(admin, user_id):
    """Admin-issued one-time reset token (#94); plaintext shown once."""
    from robot_service.service import auth as auth_service

    user = _get_user(user_id)
    if not user.is_active:
        raise AuthError('user is deactivated', status=400)
    row, plaintext = auth_service.create_password_reset(admin, user)
    return {
        'reset_token': plaintext,
        'expires_at': row.expires_at.isoformat(),
        'user': user.serialize(),
    }
