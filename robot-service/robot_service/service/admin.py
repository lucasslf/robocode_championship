"""Admin janitor operations (app slice 8).

Removing a user is a deactivation, not a hard delete: the account row
and battle history stay, login/API-key/JWT access stops immediately
(robot-service checks is_active in the DB on every request), all API
keys are revoked, and the user's live robots are soft-deleted with
ladder participation switched off so public-ladder sync drops them.
Reactivating restores login only; revoked keys and deleted robots are
not resurrected.
"""

from datetime import datetime, timezone
from uuid import UUID

from robot_service.domain.account import ROLE_ADMIN, ApiKey, InviteCode, User
from robot_service.domain.robot import Robot
from robot_service.infra.db import db
from robot_service.service.auth import AuthError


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


def delete_robot(robot_id):
    try:
        robot_id = UUID(str(robot_id))
    except (ValueError, AttributeError):
        raise AuthError('robot not found', status=404)
    robot = db.session.get(Robot, robot_id)
    if robot is None:
        raise AuthError('robot not found', status=404)
    _soft_delete_robot(robot, _utcnow())
    db.session.commit()
    return robot.serialize()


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
    invite = db.session.get(InviteCode, invite_id)
    if invite is None:
        raise AuthError('invite not found', status=404)
    if invite.used_at is not None:
        raise AuthError('a used invite cannot be revoked', status=409)
    db.session.delete(invite)
    db.session.commit()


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
