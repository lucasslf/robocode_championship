"""Robot ownership and versions (app slice 2)."""

import hashlib
import json
import logging
import os
import re
import threading
from datetime import datetime, time, timedelta, timezone
from uuid import UUID

from robot_service.domain.account import ROLE_ADMIN, User
from robot_service.domain.repository import Repository
from robot_service.domain.robot import Robot, RobotVersion
from robot_service.infra.db import db, touch_lock
from robot_service.infra.errors import ApiError
from robot_service.infra.scanner import extract_robot_metadata
from robot_service.infra.upload import (
    delete_robot_file, robot_file_sha256, save_robot_file,
    stored_robot_file_size, sweep_orphan_files, uploaded_file_size)


class RobotError(ApiError):
    code = 'robot_error'


logger = logging.getLogger(__name__)


def _env_int(name, default):
    try:
        return int(os.environ.get(name, default))
    except (TypeError, ValueError):
        return default


# Per-user quotas (security review #4/#11). 0 disables a cap.
# Defaults are generous for friends/family use but stop one
# account looping uploads into disk/compute exhaustion.
def _quota(name, default):
    return _env_int(name, default)


# Unclaimed legacy imports have no owner row to anchor a DB lock
# on, and their shared name namespace is the only check-then-act
# left; serialize them in-process (admin-only, upload-rate-limited,
# single gunicorn worker -- the same assumption as infra.rate_limit).
_unclaimed_upload_lock = threading.Lock()


def _lock_owner_row(owner_id):
    """Serialize quota checks for one owner until commit.

    Must be the transaction's first statement (caller rolls back
    first) so the counts that follow see every upload that
    committed while this request waited for the lock; see
    infra.db.touch_lock.
    """
    if not touch_lock(User, owner_id, 'token_version'):
        db.session.rollback()
        raise RobotError('robot owner not found', status=404)


def _lock_robot_row(robot_id):
    if not touch_lock(Robot, robot_id, 'name'):
        db.session.rollback()
        raise RobotError('robot not found', status=404)


def _check_robot_quota(owner_id):
    # Unclaimed legacy imports have no owner account to quota; they
    # are admin-only and bounded by the upload rate limit instead.
    if owner_id is None:
        return
    limit = _quota('MAX_ROBOTS_PER_USER', 20)
    if limit <= 0:
        return
    count = db.session.execute(
        db.select(db.func.count(Robot.id)).where(
            Robot.owner_id == owner_id,
            Robot.deleted_at.is_(None))).scalar_one()
    if count >= limit:
        raise RobotError(
            f'robot quota reached ({limit} robots per user); '
            'delete a robot or contact support', status=403)


def _check_daily_new_robot_quota(owner_id, author_name):
    """Anti-abuse cap on new robots per owner per UTC day.

    Soft-deleted robots still count: create/delete churn must
    not reset the allowance. Legacy imports are exempt (the
    author_name marker only an admin legacy import can set),
    matching the unclaimed-import quota exemption; an admin's
    ordinary robots count like anyone else's. Caller holds the
    owner-row lock, so concurrent creates cannot both pass.
    """
    if owner_id is None or author_name is not None:
        return
    limit = _quota('MAX_NEW_ROBOTS_PER_USER_PER_DAY', 5)
    if limit <= 0:
        return
    now = datetime.now(timezone.utc).replace(tzinfo=None)
    day_start = datetime.combine(now.date(), time.min)
    count = db.session.execute(
        db.select(db.func.count(Robot.id)).where(
            Robot.owner_id == owner_id,
            Robot.created_at >= day_start,
            Robot.created_at < day_start + timedelta(days=1),
        )).scalar_one()
    if count >= limit:
        retry_after = max(
            1, int((day_start + timedelta(days=1) - now)
                   .total_seconds()))
        raise RobotError(
            f'daily new-robot quota reached ({limit} new robots '
            'per user per UTC day); try again tomorrow or '
            'upload a new version of an existing robot',
            status=429, code='daily_robot_quota_reached',
            retry_after=retry_after)


def _check_version_quota(robot):
    limit = _quota('MAX_VERSIONS_PER_ROBOT', 100)
    if limit <= 0:
        return
    count = db.session.execute(
        db.select(db.func.count(RobotVersion.id)).where(
            RobotVersion.robot_id == robot.id)).scalar_one()
    if count >= limit:
        raise RobotError(
            f'version quota reached ({limit} versions per robot)',
            status=403)


def _check_storage_quota(owner_id, incoming_bytes):
    limit = _quota('MAX_ROBOT_STORAGE_BYTES_PER_USER', 100 * 1024 * 1024)
    if limit <= 0 or owner_id is None:
        return
    file_names = db.session.execute(
        db.select(RobotVersion.file_name)
        .join(Robot, RobotVersion.robot_id == Robot.id)
        .where(Robot.owner_id == owner_id)).scalars()
    used = sum(stored_robot_file_size(name) for name in file_names)
    if used + incoming_bytes > limit:
        raise RobotError(
            f'storage quota reached ({limit} bytes of robot jars '
            'per user)', status=403)


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


def upload_fingerprint(kind, target_robot_id, form, file):
    """SHA-256 pinning one upload request for idempotency.

    Covers the endpoint kind, the target robot (version uploads),
    every form field, and the exact jar bytes, so reusing a key
    with any of those changed is a conflict, not a replay. The
    file stream is rewound for the scanner/save that follow.
    """
    jar = hashlib.sha256()
    stream = getattr(file, 'stream', file)
    try:
        position = stream.tell()
    except (OSError, ValueError, AttributeError):
        position = 0
    try:
        stream.seek(0)
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            jar.update(chunk)
    finally:
        try:
            stream.seek(position)
        except (OSError, ValueError, AttributeError):
            pass
    payload = {
        'kind': kind,
        'target_robot_id': str(target_robot_id)
        if target_robot_id else None,
        'form': {key: form.get(key) for key in sorted(form)},
        'jar_sha256': jar.hexdigest(),
        'filename': getattr(file, 'filename', None),
    }
    return hashlib.sha256(json.dumps(
        payload, sort_keys=True, separators=(',', ':')
    ).encode('utf-8')).hexdigest()


def find_upload_replay(actor_id, idempotency_key, fingerprint):
    """The RobotVersion an earlier upload with this key created,
    or None. Same key with a different payload is a 409
    idempotency_conflict (mirrors POST /battles)."""
    if not idempotency_key:
        return None
    version = db.session.execute(
        db.select(RobotVersion).where(
            RobotVersion.upload_actor_id == actor_id,
            RobotVersion.upload_idempotency_key == idempotency_key,
        )).scalar_one_or_none()
    if version is None:
        return None
    if version.upload_fingerprint != fingerprint:
        raise RobotError(
            'Idempotency-Key was already used for a different '
            'upload', status=409, code='idempotency_conflict')
    return version


# --- Phase 1.5 runtime declaration (docs/phase-1.5-agentic.md) ---
#
# Uploads may declare language/runtime/protocol_version so the
# CLI/API shape does not change when Phase 2 adds runtimes.
# Absent fields mean the Phase 1 robot (java/jvm, no per-turn
# protocol), so existing clients are unchanged. A declaration
# beyond that is a Phase 2 declaration: rejected while
# PHASE2_ROBOTS_ENABLED is off, and even when it is on only the
# declarations this service can actually ingest are accepted
# (today: a Java jar, optionally declaring the current protocol
# version) -- never a robot no runner can execute.
DEFAULT_LANGUAGE = 'java'
DEFAULT_RUNTIME = 'jvm'
# Mirrors ProtocolVersion.CURRENT (battle-engine protocol pkg).
SUPPORTED_PROTOCOL_VERSIONS = frozenset({'1.0'})
_RUNTIME_TOKEN_RE = re.compile(r'^[a-z][a-z0-9+._-]{0,31}$')
_PROTOCOL_VERSION_RE = re.compile(
    r'^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$')


def phase2_robots_enabled():
    """Same parsing as battle-engine's Phase2Gate: only
    true/1/yes/on enable; unset/invalid fails closed (off)."""
    return os.environ.get(
        'PHASE2_ROBOTS_ENABLED', '').strip().lower() in (
            'true', '1', 'yes', 'on')


def _runtime_token(data, field, default):
    raw = data.get(field) if data is not None else None
    if raw is None or (isinstance(raw, str) and not raw.strip()):
        return default
    if not isinstance(raw, str) \
            or not _RUNTIME_TOKEN_RE.match(raw.strip().lower()):
        raise RobotError(
            f'{field} must be a short lowercase token '
            '(letters, digits, + . _ -)',
            status=400, code='invalid_robot_runtime')
    return raw.strip().lower()


def parse_runtime_declaration(data):
    """(language, runtime, protocol_version) for an upload form.

    Raises RobotError with a stable code: invalid_robot_runtime
    (malformed), phase2_robots_disabled (Phase 2 declaration
    while the kill-switch is off), or unsupported_robot_language
    / unsupported_robot_runtime / unsupported_protocol_version
    (well-formed and the gate is on, but not ingestible yet).
    """
    language = _runtime_token(data, 'language', DEFAULT_LANGUAGE)
    runtime = _runtime_token(data, 'runtime', DEFAULT_RUNTIME)
    raw_protocol = data.get('protocol_version') \
        if data is not None else None
    protocol_version = None
    if raw_protocol is not None and not (
            isinstance(raw_protocol, str)
            and not raw_protocol.strip()):
        if not isinstance(raw_protocol, str) \
                or len(raw_protocol.strip()) > 16 \
                or not _PROTOCOL_VERSION_RE.match(
                    raw_protocol.strip()):
            raise RobotError(
                'protocol_version must be "<major>.<minor>", '
                'e.g. "1.0"',
                status=400, code='invalid_robot_runtime')
        protocol_version = raw_protocol.strip()
    if language == DEFAULT_LANGUAGE \
            and runtime == DEFAULT_RUNTIME \
            and protocol_version is None:
        return language, runtime, protocol_version
    if not phase2_robots_enabled():
        raise RobotError(
            'Phase 2 robots are disabled '
            '(PHASE2_ROBOTS_ENABLED is not true); only '
            'language=java, runtime=jvm uploads without a '
            'protocol_version are accepted',
            status=403, code='phase2_robots_disabled')
    if language != DEFAULT_LANGUAGE:
        raise RobotError(
            f'language {language!r} uploads are not supported '
            'yet; only java jars can be ingested',
            status=400, code='unsupported_robot_language')
    if runtime != DEFAULT_RUNTIME:
        raise RobotError(
            f'runtime {runtime!r} uploads are not supported '
            'yet; only jvm jars can be ingested',
            status=400, code='unsupported_robot_runtime')
    if protocol_version not in SUPPORTED_PROTOCOL_VERSIONS:
        raise RobotError(
            f'protocol_version {protocol_version!r} is not '
            'supported; supported: '
            + ', '.join(sorted(SUPPORTED_PROTOCOL_VERSIONS)),
            status=400, code='unsupported_protocol_version')
    return language, runtime, protocol_version


def parse_bool(value, field):
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        lowered = value.strip().lower()
        if lowered in ('true', '1', 'yes'):
            return True
        if lowered in ('false', '0', 'no'):
            return False
    raise RobotError(f'{field} must be true or false')


def _validate_name(name):
    if not isinstance(name, str) or not name.strip():
        raise RobotError('robot name is required')
    name = name.strip()
    if len(name) > 64:
        raise RobotError('robot name must be at most 64 characters')
    return name


MAX_AUTHOR_MARKDOWN_CHARS = 20000


def validate_author_markdown(value):
    """Author markdown page (#224): plain text stored as-is;
    rendering sanitization is the web tier's job. Null/blank
    clears the page."""
    if value is None:
        return None
    if not isinstance(value, str):
        raise RobotError('author_markdown must be a string or null')
    markdown = value.replace('\r\n', '\n').replace('\r', '\n')
    if len(markdown) > MAX_AUTHOR_MARKDOWN_CHARS:
        raise RobotError(
            f'author_markdown must be at most '
            f'{MAX_AUTHOR_MARKDOWN_CHARS} characters')
    return markdown if markdown.strip() else None


def validate_author_name(value):
    """Original-author display name for a legacy import
    (docs/unclaimed-legacy.md): attribution must be recorded, so a
    blank author is never accepted."""
    if not isinstance(value, str) or not value.strip():
        raise RobotError(
            'author_name is required for a legacy import: the '
            'original author must always be clear')
    author_name = value.strip()
    if len(author_name) > 128:
        raise RobotError(
            'author_name must be at most 128 characters')
    return author_name


def _check_name_available(owner_id, name, exclude_robot_id=None):
    # Names are unique per owner among live robots, not globally.
    # Unclaimed robots (owner_id null) form one shared namespace, so
    # two unclaimed robots cannot share a name either.
    owner_match = (Robot.owner_id.is_(None) if owner_id is None
                   else Robot.owner_id == owner_id)
    query = db.select(Robot).where(
        owner_match,
        Robot.name == name,
        Robot.deleted_at.is_(None),
    )
    if exclude_robot_id is not None:
        query = query.where(Robot.id != exclude_robot_id)
    if db.session.execute(query).scalar_one_or_none() is not None:
        raise RobotError(
            'you already have a robot with that name', status=409)


def _validate_metadata(metadata):
    """Column-width checks before the jar is saved (#162): an
    overlong version_label/classname used to fail at commit, after
    save_robot_file, leaving an uncounted orphan jar."""
    version_label = metadata.get('version_label')
    if version_label is not None and len(version_label) > 64:
        raise RobotError(
            'robot version label must be at most 64 characters')
    classname = metadata.get('classname')
    if classname is not None and len(classname) > 255:
        raise RobotError(
            'robot classname must be at most 255 characters')


def _discard_if_orphan(file_name):
    """After a failed upload commit, remove the saved jar unless a
    DB row references it (#162). Repository.save emits Kafka after
    commit, so an emit failure must not delete a live jar."""
    db.session.rollback()
    referenced = db.session.execute(
        db.select(db.func.count(RobotVersion.id)).where(
            RobotVersion.file_name == file_name)).scalar_one()
    if not referenced:
        delete_robot_file(file_name)


def sweep_orphan_robot_files():
    """Startup orphan sweep (#162): stored jars no robot/version
    row references, past a grace period, are removed so they
    cannot accumulate outside the storage quota."""
    known = set(db.session.execute(
        db.select(RobotVersion.file_name)).scalars())
    known.update(db.session.execute(
        db.select(Robot.file_name)).scalars())
    return sweep_orphan_files(known)


def _require_session_for_human_robot(ai_built, auth_method, message):
    # Owner rule: human-built robots are web/session only. An
    # API key (the CLI/agent channel) may only create AI-built
    # robots and upload versions of AI-built robots, so agent
    # code cannot enter the human ladder through a human shell.
    # auth_method=None (caller did not state how the user
    # authenticated) fails closed for human robots, like the
    # admin-session gate below; only an explicit session (JWT)
    # login may declare ai_built=false.
    if not ai_built and auth_method != 'jwt':
        raise RobotError(
            message, status=403,
            code='human_built_requires_session')


def validate_ai_built_declaration(data, auth_method):
    """Parse the required ai_built declaration for a new robot
    and enforce the API-key rule (see
    _require_session_for_human_robot). Returns the bool."""
    if 'ai_built' not in data:
        raise RobotError(
            'ai_built declaration is required (true or false)')
    ai_built = parse_bool(data.get('ai_built'), 'ai_built')
    _require_session_for_human_robot(
        ai_built, auth_method,
        'human-built robots can only be created with a '
        'web/session login; API-key (CLI/agent) robot creation '
        'is AI-built only (ai_built=true)')
    return ai_built


def add_robot(owner, data, file, author_name=None,
              upload_actor_id=None, idempotency_key=None,
              fingerprint=None, auth_method=None):
    """Create a robot from an uploaded jar. The jar is required and
    has already passed the malicious-code scan in the API layer.
    Name is inferred from the jar unless explicitly provided;
    ai_built must be declared explicitly, and ai_built=false
    requires a session (JWT) login -- API-key creation is
    AI-built only. owner is None only for an unclaimed legacy
    import, which must carry author_name
    (docs/unclaimed-legacy.md); the API layer enforces who may do
    that."""
    ai_built = validate_ai_built_declaration(data, auth_method)
    language, runtime, protocol_version = \
        parse_runtime_declaration(data)
    if author_name is not None:
        author_name = validate_author_name(author_name)
    if owner is None and author_name is None:
        raise RobotError(
            'author_name is required for an unclaimed robot: the '
            'original author must always be clear')
    owner_id = owner.id if owner is not None else None
    metadata = extract_robot_metadata(file)
    _validate_metadata(metadata)
    name = _validate_name(data.get('name') or metadata['name'])
    # Parse every fallible field before saving the jar (#162).
    ladder_participation = (
        parse_bool(data['ladder_participation'], 'ladder_participation')
        if 'ladder_participation' in data else True)
    private_ladder_allowed = (
        parse_bool(data['private_ladder_allowed'],
                   'private_ladder_allowed')
        if 'private_ladder_allowed' in data else True)
    if owner_id is None:
        with _unclaimed_upload_lock:
            return _insert_robot(
                owner_id, name, file, metadata, author_name,
                ai_built, language, runtime, protocol_version,
                ladder_participation, private_ladder_allowed,
                upload_actor_id, idempotency_key, fingerprint)
    return _insert_robot(
        owner_id, name, file, metadata, author_name, ai_built,
        language, runtime, protocol_version,
        ladder_participation, private_ladder_allowed,
        upload_actor_id, idempotency_key, fingerprint)


def _insert_robot(owner_id, name, file, metadata, author_name,
                  ai_built, language, runtime, protocol_version,
                  ladder_participation, private_ladder_allowed,
                  upload_actor_id, idempotency_key, fingerprint):
    # Name/quota checks and the insert must be atomic against
    # concurrent uploads by the same owner: lock the owner row
    # first (fresh transaction, so the counts see uploads that
    # committed while waiting), and the commit inside
    # Repository.save both persists the robot and releases it.
    # The Kafka emit after that commit needs no lock: the row is
    # already counted.
    db.session.rollback()
    if owner_id is not None:
        _lock_owner_row(owner_id)
    try:
        _check_name_available(owner_id, name)
        _check_daily_new_robot_quota(owner_id, author_name)
        _check_robot_quota(owner_id)
        _check_storage_quota(owner_id, uploaded_file_size(file))
    except Exception:
        db.session.rollback()  # release the owner lock promptly
        raise

    file_name = save_robot_file(file)
    try:
        robot = Robot(
            name=name,
            file_name=file_name,
            owner_id=owner_id,
            author_name=author_name,
            ai_built=ai_built,
            ladder_participation=ladder_participation,
            private_ladder_allowed=private_ladder_allowed,
        )
        version = RobotVersion(
            robot=robot,
            version_label=metadata['version_label'],
            classname=metadata['classname'],
            file_name=file_name,
            jar_sha256=robot_file_sha256(file_name),
            language=language,
            runtime=runtime,
            protocol_version=protocol_version,
            is_active=True,
            upload_actor_id=upload_actor_id,
            upload_idempotency_key=idempotency_key,
            upload_fingerprint=fingerprint,
        )
        db.session.add(version)
        Repository.save(robot)
    except Exception:
        _discard_if_orphan(file_name)
        # Lost a race with a concurrent retry of the same request:
        # the unique (actor, key) row now exists, so replay it
        # instead of failing the retry.
        replay = find_upload_replay(
            upload_actor_id, idempotency_key, fingerprint)
        if replay is not None:
            return replay.robot
        raise
    return robot


def get_robots(owner_id=None, ai_built=None, limit=None, offset=0):
    """One page of the guest robot catalog plus the filtered total.

    Returns (robots, total). limit=None means unbounded and is
    only for internal callers; the HTTP layer always passes a
    bounded limit. An offset past the end short-circuits instead
    of handing an arbitrarily large OFFSET to the database."""
    if owner_id is not None:
        try:
            owner_id = UUID(str(owner_id))
        except ValueError:
            return [], 0  # no robot has a malformed owner id
    total = Repository.count(owner_id=owner_id, ai_built=ai_built)
    if offset >= total:
        return [], total
    robots = Repository.list(
        owner_id=owner_id, ai_built=ai_built,
        limit=limit, offset=offset)
    return robots, total


def get_robot(robot_id):
    try:
        robot_id = UUID(str(robot_id))
    except (ValueError, AttributeError):
        raise RobotError('robot not found', status=404)
    robot = Repository.get(robot_id)
    if robot is None:
        raise RobotError('robot not found', status=404)
    return robot


def get_robots_by_id(robot_id):
    if isinstance(robot_id, list):
        ids = []
        for value in robot_id:
            try:
                ids.append(UUID(str(value)))
            except ValueError:
                continue
        return Repository.get(ids)
    return get_robot(robot_id)


def _require_admin_session(auth_method):
    # A leaked API key must not carry admin powers (#147): admin
    # robot operations require a session (JWT) login, mirroring the
    # JWT-only credential/admin endpoints. auth_method=None (a
    # caller that does not state how the user authenticated) fails
    # closed.
    if auth_method != 'jwt':
        raise RobotError(
            'admin robot operations require a session login',
            status=403)


def _require_owner_or_admin(user, robot, auth_method=None):
    if robot.owner_id is not None and robot.owner_id == user.id:
        return
    if user.role == ROLE_ADMIN:
        _require_admin_session(auth_method)
        return
    raise RobotError(
        'only the robot owner or an admin can do that', status=403)


def update_robot(user, robot_id, data, auth_method=None):
    robot = get_robot(robot_id)
    _require_owner_or_admin(user, robot, auth_method)
    if not isinstance(data, dict) or not data:
        raise RobotError('JSON body with fields to update is required')
    # Validate admin-managed fields before mutating anything, so a
    # rejected claim/attribution change cannot leave earlier fields
    # dirty in the session for a later commit to persist.
    if 'ai_built' in data:
        # Declared at registration; only an admin session may correct
        # it (#147), so a robot cannot quietly switch human/AI
        # pipelines and a leaked admin API key cannot flip it either.
        if user.role != ROLE_ADMIN:
            raise RobotError(
                'ai_built is declared at registration and can only be '
                'corrected by an admin', status=403)
        _require_admin_session(auth_method)
    new_author_name = None
    if 'author_name' in data:
        # Attribution is admin-managed: an owner cannot rewrite who
        # originally authored a legacy robot, and a claimant cannot
        # erase it (docs/unclaimed-legacy.md).
        if user.role != ROLE_ADMIN:
            raise RobotError(
                'author_name can only be corrected by an admin',
                status=403)
        _require_admin_session(auth_method)
        new_author_name = validate_author_name(data['author_name'])
    new_owner_id = robot.owner_id
    if 'owner_id' in data:
        # Manual claim / unclaim, admin only until a self-service
        # claim flow exists: owner_id null unclaims the robot, a
        # user id assigns it to that (real, active) account. Never
        # assign to a placeholder account.
        if user.role != ROLE_ADMIN:
            raise RobotError(
                'only an admin can assign or unclaim a robot',
                status=403)
        _require_admin_session(auth_method)
        new_owner_id = _validated_owner_id(data['owner_id'])
        effective_author = (new_author_name
                            if 'author_name' in data
                            else robot.author_name)
        if new_owner_id is None and not effective_author:
            raise RobotError(
                'author_name must be recorded before a robot can '
                'be unclaimed: the original author must always '
                'be clear')
    # Parse/validate the remaining fields before mutation too.
    new_name = (_validate_name(data['name']) if 'name' in data
                else robot.name)
    if 'name' in data or 'owner_id' in data:
        _check_name_available(new_owner_id, new_name,
                              exclude_robot_id=robot.id)
    ladder_participation = (
        parse_bool(data['ladder_participation'],
                   'ladder_participation')
        if 'ladder_participation' in data
        else robot.ladder_participation)
    private_ladder_allowed = (
        parse_bool(data['private_ladder_allowed'],
                   'private_ladder_allowed')
        if 'private_ladder_allowed' in data
        else robot.private_ladder_allowed)
    ai_built = (parse_bool(data['ai_built'], 'ai_built')
                if 'ai_built' in data else robot.ai_built)
    author_markdown = (validate_author_markdown(data['author_markdown'])
                       if 'author_markdown' in data
                       else robot.author_markdown)

    old_author_name = robot.author_name
    old_owner_id = robot.owner_id
    robot.name = new_name
    robot.ladder_participation = ladder_participation
    robot.private_ladder_allowed = private_ladder_allowed
    robot.ai_built = ai_built
    robot.author_markdown = author_markdown
    if 'author_name' in data:
        robot.author_name = new_author_name
    if 'owner_id' in data:
        robot.owner_id = new_owner_id
    Repository.commit()
    if 'author_name' in data or 'owner_id' in data:
        # Audit trail for manual claim/correction until a
        # self-service claim flow with its own log exists.
        logger.warning(
            'admin %s (%s) updated robot %s (%s) attribution/claim: '
            'author %r -> %r, owner %s -> %s',
            user.id, user.username, robot.id, robot.name,
            old_author_name, robot.author_name,
            old_owner_id, robot.owner_id)
    return robot


def _validated_owner_id(value):
    if value is None:
        return None
    try:
        owner_id = UUID(str(value))
    except (ValueError, AttributeError):
        raise RobotError('owner_id does not name an active user',
                         status=400)
    owner = db.session.get(User, owner_id)
    if owner is None or not owner.is_active:
        raise RobotError('owner_id does not name an active user',
                         status=400)
    return owner.id


def add_version(user, robot_id, file, activate=True, auth_method=None,
                idempotency_key=None, fingerprint=None, data=None):
    # data is the upload form (Phase 1.5 runtime declaration);
    # absent means the Phase 1 java/jvm default, as before.
    language, runtime, protocol_version = \
        parse_runtime_declaration(data or {})
    robot = get_robot(robot_id)
    _require_owner_or_admin(user, robot, auth_method)
    user_id, robot_id, owner_id = user.id, robot.id, robot.owner_id
    # Version/storage quota checks and the insert must be atomic
    # against concurrent uploads: lock the owner row (storage and
    # robot quotas are per owner; an admin uploading to someone
    # else's robot serializes with that owner's uploads), then the
    # robot row (version quota, and the is_active flip below).
    # Fresh transaction first so the counts see uploads that
    # committed while waiting; ownership is re-checked on the
    # fresh rows in case it changed in the meantime.
    db.session.rollback()
    if owner_id is not None:
        _lock_owner_row(owner_id)
    _lock_robot_row(robot_id)
    robot = get_robot(robot_id)
    user = db.session.get(User, user_id)
    if user is None:
        db.session.rollback()
        raise RobotError('robot not found', status=404)
    try:
        _require_owner_or_admin(user, robot, auth_method)
        # Same owner rule as creation, on the fresh locked row:
        # an API key cannot upload a new version into a
        # human-built robot (that would put agent-written code
        # on the human ladder); human robot versions are
        # web/session only.
        _require_session_for_human_robot(
            bool(robot.ai_built), auth_method,
            'new versions of a human-built robot can only be '
            'uploaded with a web/session login; API-key '
            '(CLI/agent) uploads are for AI-built robots only')
        _check_version_quota(robot)
        _check_storage_quota(robot.owner_id, uploaded_file_size(file))
        metadata = extract_robot_metadata(file)
        _validate_metadata(metadata)
    except Exception:
        db.session.rollback()  # release the locks promptly
        raise
    file_name = save_robot_file(file)
    try:
        version = RobotVersion(
            robot=robot,
            version_label=metadata['version_label'],
            classname=metadata['classname'],
            file_name=file_name,
            jar_sha256=robot_file_sha256(file_name),
            language=language,
            runtime=runtime,
            protocol_version=protocol_version,
            is_active=False,
            upload_actor_id=user.id,
            upload_idempotency_key=idempotency_key,
            upload_fingerprint=fingerprint,
        )
        db.session.add(version)
        if activate:
            _activate(robot, version)
            Repository.save(robot)  # re-emits RobotCreated with new jar
        else:
            Repository.commit()
    except Exception:
        _discard_if_orphan(file_name)
        replay = find_upload_replay(
            user.id, idempotency_key, fingerprint)
        if replay is not None:
            return replay
        raise
    return version


def activate_version(user, robot_id, version_id, auth_method=None):
    robot = get_robot(robot_id)
    _require_owner_or_admin(user, robot, auth_method)
    try:
        version_id = UUID(str(version_id))
    except ValueError:
        raise RobotError('version not found', status=404)
    user_id, robot_id = user.id, robot.id
    # The is_active flip must not interleave with a concurrent
    # version upload/activation leaving two active versions:
    # same robot-row lock add_version takes.
    db.session.rollback()
    _lock_robot_row(robot_id)
    robot = get_robot(robot_id)
    user = db.session.get(User, user_id)
    version = db.session.get(RobotVersion, version_id)
    if user is None or version is None \
            or version.robot_id != robot.id:
        db.session.rollback()
        raise RobotError('version not found', status=404)
    try:
        _require_owner_or_admin(user, robot, auth_method)
    except Exception:
        db.session.rollback()
        raise
    _activate(robot, version)
    Repository.save(robot)
    return version


def backfill_missing_jar_hashes():
    """Record jar_sha256 for versions uploaded before slice 3,
    recomputed from the stored jar. Idempotent; a version whose jar
    file is gone keeps a null hash (battle-service warns and
    proceeds for those). Returns how many were filled."""
    filled = 0
    versions = db.session.execute(
        db.select(RobotVersion).where(
            RobotVersion.jar_sha256.is_(None))).scalars()
    for version in versions:
        try:
            version.jar_sha256 = robot_file_sha256(version.file_name)
        except OSError:
            continue
        filled += 1
    if filled:
        db.session.commit()
    return filled


def _activate(robot, version):
    if version.jar_sha256 is None:
        # Pre-slice-3 version: record its hash before re-announcing
        # it, so RobotCreated always carries one when the jar exists.
        try:
            version.jar_sha256 = robot_file_sha256(version.file_name)
        except OSError:
            pass
    for other in robot.versions:
        other.is_active = other.id == version.id
    version.is_active = True
    robot.file_name = version.file_name


def list_versions(robot_id, limit=None, offset=0):
    """One page of a robot's versions plus the total.

    Returns (versions, total), ordered (created_at, id) so page
    boundaries are stable. limit=None is internal-only; the HTTP
    layer always passes a bounded limit."""
    robot = get_robot(robot_id)
    total = db.session.execute(
        db.select(db.func.count(RobotVersion.id)).where(
            RobotVersion.robot_id == robot.id)).scalar_one()
    if offset >= total:
        return [], total
    query = (
        db.select(RobotVersion)
        .where(RobotVersion.robot_id == robot.id)
        .order_by(RobotVersion.created_at, RobotVersion.id))
    if limit is not None:
        query = query.limit(limit).offset(offset)
    elif offset:
        query = query.offset(offset)
    versions = db.session.execute(query).scalars().all()
    return versions, total


def list_versions_for_robots(robot_ids):
    """Versions for many robots in one query (#163: the new-ladder
    page used to fetch versions per robot, N+1). Returns
    {robot_id: [versions]}; unknown/deleted robots are absent."""
    ids = []
    for value in robot_ids or []:
        try:
            ids.append(UUID(str(value)))
        except ValueError:
            continue
    if not ids:
        return {}
    live = {robot.id for robot in Repository.get(ids)}
    grouped = {}
    versions = db.session.execute(
        db.select(RobotVersion)
        .where(RobotVersion.robot_id.in_(live))
        .order_by(RobotVersion.created_at, RobotVersion.id)
    ).scalars().all()
    for version in versions:
        grouped.setdefault(str(version.robot_id), []).append(version)
    return grouped


def delete_robot(user, robot_id, auth_method=None):
    robot = get_robot(robot_id)
    _require_owner_or_admin(user, robot, auth_method)
    # Soft delete: history/standings stay intact, reads hide it.
    robot.deleted_at = _utcnow()
    Repository.commit()


def check_robots_existence(robot_ids):
    robots = Repository.get(robot_ids)
    return len(robots) == len(robot_ids)
