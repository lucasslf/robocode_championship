import logging
import os
import re
from uuid import UUID

from flask import Blueprint, g, jsonify, request

from robot_service.domain.account import User
from robot_service.infra.db import db
from robot_service.infra.rate_limit import (
    RateLimitExceeded, check_rate_limit)
from robot_service.infra.scanner import (
    RejectedJarError, ScanBusyError, ScanTimeoutError, scan_robot_jar)
from robot_service.service import auth as auth_service
from robot_service.service.robot import (
    RobotError,
    activate_version,
    add_robot,
    add_version,
    delete_robot,
    find_upload_replay,
    get_robots,
    get_robots_by_id,
    list_versions,
    list_versions_for_robots,
    parse_bool,
    parse_runtime_declaration,
    update_robot,
    upload_fingerprint,
    validate_ai_built_declaration,
)
from robot_service.utils import serializer

bp = Blueprint('robots', __name__, url_prefix='/robots')

logger = logging.getLogger(__name__)

# Same key shape as POST /battles (championship-service agent API).
_IDEMPOTENCY_KEY_RE = re.compile(r'^[A-Za-z0-9._:-]{8,128}$')

# Bounded pagination for the guest-readable robot catalog. The
# default page (100) covers the current catalog in one response,
# so existing callers see the same bare JSON array as before;
# larger catalogs page with ?limit=&offset= and read the total
# from X-Total-Count. No request can pull an unbounded list:
# limit is clamped to MAX_PAGE_LIMIT. Batch id reads share the
# same bound (MAX_BATCH_IDS).
DEFAULT_PAGE_LIMIT = 100
MAX_PAGE_LIMIT = 200
MAX_BATCH_IDS = 200


def _pagination():
    """(limit, offset) for a catalog list request.

    Absent limit defaults to DEFAULT_PAGE_LIMIT (previously the
    full list); an over-large limit is clamped, not rejected, so
    a caller asking for "everything" still gets a bounded page.
    Negative values keep the historical clamp to 0; non-integers
    are a 400."""
    try:
        offset = max(0, int(request.args.get('offset', 0)))
        raw_limit = request.args.get('limit')
        limit = (DEFAULT_PAGE_LIMIT if raw_limit is None
                 else max(0, int(raw_limit)))
    except ValueError:
        raise RobotError('limit/offset must be integers')
    return min(limit, MAX_PAGE_LIMIT), offset


def _paginated_response(data, total, limit, offset):
    """Bare JSON array (backwards compatible) plus pagination
    headers: X-Total-Count is the filtered total across all
    pages; X-Limit/X-Offset echo the effective page."""
    response = json_response(data)
    response.headers['X-Total-Count'] = str(total)
    response.headers['X-Limit'] = str(limit)
    response.headers['X-Offset'] = str(offset)
    return response


def _upload_idempotency(kind, target_robot_id=None):
    """(key, fingerprint, replay_version) for an upload request.

    The Idempotency-Key header is optional on uploads (the web UI
    does not send one; agents/CLI do). When present it must be
    well-formed, and a retry of an accepted upload replays the
    original robot/version before rate limiting, scanning, or
    quotas spend anything. Same key, different payload: 409
    idempotency_conflict from find_upload_replay.
    """
    key = request.headers.get('Idempotency-Key', '').strip()
    if not key:
        return None, None, None
    if not _IDEMPOTENCY_KEY_RE.match(key):
        raise RobotError(
            'Idempotency-Key must be 8-128 chars: letters, digits, '
            '. _ : -', status=400, code='idempotency_key_invalid')
    if not request.files or 'file' not in request.files:
        raise RobotError('Robot jar file is required')
    fingerprint = upload_fingerprint(
        kind, target_robot_id, request.form, request.files['file'])
    replay = find_upload_replay(g.current_user.id, key, fingerprint)
    return key, fingerprint, replay


def _upload_response(payload, key, replayed, status):
    body = dict(payload)
    if key:
        body['idempotency_key'] = key
        body['idempotent_replay'] = replayed
    return json_response(body), status


@bp.errorhandler(RobotError)
def handle_robot_error(error):
    body = {'error': error.message, 'code': error.code}
    if error.retry_after:
        body['retry_after'] = error.retry_after
    response = jsonify(body)
    if error.retry_after:
        response.headers['Retry-After'] = str(error.retry_after)
    return response, error.status


@bp.route('/', methods=['GET'])
def list_robots():
    # Guest-readable: public catalog/standings need robot names/owners.
    # Bounded pagination: ?limit= (default 100, max 200) and
    # ?offset=, applied in SQL; X-Total-Count carries the filtered
    # total. Internal callers that need every robot (membership
    # sync, web ladder picker, CLI) page through explicitly.
    limit, offset = _pagination()
    ai_built = request.args.get('ai_built')
    robots, total = get_robots(
        owner_id=request.args.get('owner_id'),
        ai_built=parse_bool(ai_built, 'ai_built')
        if ai_built is not None else None,
        limit=limit, offset=offset,
    )
    return _paginated_response(robots, total, limit, offset)


@bp.route('/', methods=['POST'])
@auth_service.require_auth(scope='robots:write')
def create_robot():
    # Owner rule, enforced before idempotency/rate-limit/scan
    # spend anything: API-key (CLI/agent) creation is AI-built
    # only; a human declaration (ai_built=false) requires a
    # web/session (JWT) login. add_robot re-checks server-side.
    validate_ai_built_declaration(request.form, g.auth_method)
    key, fingerprint, replay = _upload_idempotency('create_robot')
    if replay is not None:
        return _upload_response(
            replay.robot.serialize(), key, True, 200)
    _check_upload_rate_limit()
    try:
        _validate_new_robot_data(request.form, request.files)
        # Phase 1.5 runtime declaration: reject a Phase 2
        # declaration (gate off) before scanning/saving anything.
        parse_runtime_declaration(request.form)
        # Resolve the owner first: owner assignment is an admin
        # operation and is refused for API-key auth before the jar
        # is even scanned (#147).
        owner, author_name = _robot_owner_and_author()
        # Security gate: scan the jar before anything is saved or
        # announced. A rejection raises here, so no row is created
        # and no RobotCreated event is emitted.
        _scan_robot_jar(request.files['file'])
        robot = add_robot(
            owner, request.form, request.files['file'],
            author_name=author_name,
            upload_actor_id=g.current_user.id,
            idempotency_key=key, fingerprint=fingerprint,
            auth_method=g.auth_method)
    except RobotError:
        raise
    except RejectedJarError:
        # Scanner/metadata rejection of the submitted jar: a client
        # error. Other ValueErrors are bugs and fall through to the
        # generic 500 below instead of masquerading as bad input.
        logger.exception('invalid robot upload')
        raise RobotError(
            'invalid robot jar or request data', status=400,
            code='robot_jar_rejected')
    except Exception:
        logger.exception('robot upload failed')
        raise RobotError('internal server error', status=500)
    return _upload_response(robot.serialize(), key, False, 201)


@bp.route('/<robot_id>', methods=['GET'])
def robot_by_id(robot_id):
    if ',' in robot_id:
        robot_id = list(map(str.strip, robot_id.split(',')))
        if len(robot_id) > MAX_BATCH_IDS:
            raise RobotError(
                f'at most {MAX_BATCH_IDS} robot ids per request')
    return json_response(get_robots_by_id(robot_id))


@bp.route('/<robot_id>', methods=['PATCH'])
@auth_service.require_auth(scope='robots:write')
def patch_robot(robot_id):
    robot = update_robot(
        g.current_user, robot_id, request.get_json(silent=True),
        auth_method=g.auth_method)
    return json_response(robot)


@bp.route('/<robot_id>', methods=['DELETE'])
@auth_service.require_auth(scope='robots:write')
def remove_robot(robot_id):
    delete_robot(g.current_user, robot_id, auth_method=g.auth_method)
    return '', 204


@bp.route('/versions', methods=['GET'])
def versions_batch():
    # ?ids=<uuid>,<uuid> - one query for the new-ladder page
    # instead of one request per robot (#163). Bounded batch:
    # over MAX_BATCH_IDS ids is a 400, never a silently truncated
    # result; callers chunk (the web tier does).
    ids = [value for value in
           request.args.get('ids', '').split(',') if value]
    if len(ids) > MAX_BATCH_IDS:
        raise RobotError(
            f'at most {MAX_BATCH_IDS} robot ids per request')
    grouped = list_versions_for_robots(ids)
    return jsonify({robot_id: [version.serialize()
                                for version in versions]
                    for robot_id, versions in grouped.items()})


@bp.route('/<robot_id>/versions', methods=['GET'])
def versions(robot_id):
    # Same bounded pagination as the catalog list.
    limit, offset = _pagination()
    robot_versions, total = list_versions(
        robot_id, limit=limit, offset=offset)
    return _paginated_response(robot_versions, total, limit, offset)


@bp.route('/<robot_id>/versions', methods=['POST'])
@auth_service.require_auth(scope='robots:write')
def create_version(robot_id):
    key, fingerprint, replay = _upload_idempotency(
        'create_version', target_robot_id=robot_id)
    if replay is not None:
        return _upload_response(replay.serialize(), key, True, 200)
    _check_upload_rate_limit()
    try:
        if not request.files or 'file' not in request.files:
            raise RobotError('Robot jar file is required')
        parse_runtime_declaration(request.form)
        _scan_robot_jar(request.files['file'])
        activate = parse_bool(
            request.form.get('activate', 'true'), 'activate')
        version = add_version(
            g.current_user, robot_id, request.files['file'],
            activate=activate, auth_method=g.auth_method,
            idempotency_key=key, fingerprint=fingerprint,
            data=request.form)
    except RobotError:
        raise
    except RejectedJarError:
        # Scanner/metadata rejection of the submitted jar: a client
        # error. Other ValueErrors are bugs and fall through to the
        # generic 500 below instead of masquerading as bad input.
        logger.exception('invalid robot upload')
        raise RobotError(
            'invalid robot jar or request data', status=400,
            code='robot_jar_rejected')
    except Exception:
        logger.exception('robot upload failed')
        raise RobotError('internal server error', status=500)
    return _upload_response(version.serialize(), key, False, 201)


@bp.route('/<robot_id>/versions/<version_id>/activate', methods=['POST'])
@auth_service.require_auth(scope='robots:write')
def activate(robot_id, version_id):
    version = activate_version(
        g.current_user, robot_id, version_id,
        auth_method=g.auth_method)
    return json_response(version)


def _validate_new_robot_data(data, files):
    # Creating a robot requires the jar; name is inferred from it and
    # ai_built must be declared (enforced in the service).
    if not files or 'file' not in files:
        raise RobotError('Robot jar file is required')


def json_response(data):
    from flask import current_app
    return current_app.response_class(
        serializer.dumps(data) + "\n",
        mimetype=current_app.json.mimetype,
    )


def _is_admin_session():
    return getattr(g.current_user, 'role', None) == 'admin' \
        and getattr(g, 'auth_method', None) == 'jwt'


def _require_admin_session():
    # Admin robot powers (legacy-import waiver, owner assignment)
    # require a session login; a leaked admin API key keeps only
    # ordinary owner powers over the admin's own robots (#147).
    if not _is_admin_session():
        raise RobotError(
            'admin robot operations require a session login',
            status=403)


def _robot_owner_and_author():
    """Resolve (owner, author_name) for a robot creation.

    Ordinary upload: the uploader owns the robot and is its author;
    author_name is not accepted, so attribution cannot be spoofed.

    Admin legacy import (docs/unclaimed-legacy.md): author_name (the
    original author) is required. With owner_id the robot is
    assigned to that real account; without it the robot is unclaimed
    (owner None) — never assigned to the importing admin or to a
    placeholder user. Legacy import is an admin power, so it
    requires a session login, not an API key (#147).
    """
    legacy_import = parse_bool(
        request.form.get('legacy_import', 'false'), 'legacy_import')
    if not legacy_import:
        if request.form.get('owner_id') and \
                getattr(g.current_user, 'role', None) == 'admin':
            # Owner assignment is an admin power: an admin API key
            # gets the session-required 403, not the generic 400
            # below (#147).
            _require_admin_session()
        if request.form.get('owner_id') or \
                request.form.get('author_name'):
            raise RobotError(
                "We couldn't accept this robot jar. "
                'Please contact support for help.', status=400)
        return g.current_user, None
    if getattr(g.current_user, 'role', None) != 'admin':
        raise RobotError(
            "We couldn't accept this robot jar. "
            'Please contact support for help.', status=400)
    _require_admin_session()
    author_name = request.form.get('author_name')
    if not author_name or not author_name.strip():
        raise RobotError(
            'author_name is required for a legacy import: the '
            'original author must always be clear', status=400)
    owner_id = request.form.get('owner_id')
    if not owner_id:
        logger.warning(
            'admin legacy import of unclaimed robot by author %s',
            author_name.strip())
        return None, author_name
    try:
        owner = db.session.get(User, UUID(str(owner_id)))
    except (ValueError, AttributeError):
        owner = None
    if owner is None or not owner.is_active:
        raise RobotError('owner_id does not name an active user', status=400)
    logger.warning(
        'admin legacy import assigning robot to user %s (%s), '
        'author %s', owner.id, owner.username, author_name.strip())
    return owner, author_name


def _scan_robot_jar(file):
    legacy_import = False
    if 'legacy_import' in request.form:
        legacy_import = parse_bool(
            request.form.get('legacy_import'), 'legacy_import')
    if legacy_import and getattr(g.current_user, 'role', None) != 'admin':
        logger.warning(
            'non-admin user %s attempted legacy import of %s',
            getattr(g.current_user, 'id', None), file.filename)
        raise RobotError(
            "We couldn't accept this robot jar. "
            'Please contact support for help.', status=400)
    if legacy_import:
        # The scanner waiver is an admin power: session only (#147).
        _require_admin_session()
        logger.warning(
            'admin legacy import by user %s (%s)',
            getattr(g.current_user, 'id', None), file.filename)
    try:
        scan_robot_jar(file, legacy_import=legacy_import)
    except ScanBusyError:
        # Bounded scan queue full (#247): retryable, not a verdict
        # on the jar.
        raise RobotError(
            'too many uploads being scanned, try again later',
            status=429, code='rate_limited', retry_after=5)
    except ScanTimeoutError:
        # Not cleared by the scanner, so the upload fails closed,
        # but as a retryable server condition (#247).
        raise RobotError(
            'jar scan timed out, try again later',
            status=503, code='scanner_unavailable', retry_after=5)
    except RejectedJarError as e:
        logger.warning(
            'rejected robot jar upload by user %s (%s): %s',
            getattr(g.current_user, 'id', None), file.filename, e)
        if _is_admin_session():
            raise RobotError(str(e), status=400,
                             code='robot_jar_rejected')
        raise RobotError(
            "We couldn't accept this robot jar. "
            'Please contact support for help.', status=400,
            code='robot_jar_rejected')


def _check_upload_rate_limit():
    """Per-user upload rate limit (security review #4/#11);
    ROBOT_UPLOAD_RATE_LIMIT_PER_HOUR, 0 disables."""
    try:
        limit = int(os.environ.get(
            'ROBOT_UPLOAD_RATE_LIMIT_PER_HOUR', 120))
    except ValueError:
        limit = 120
    try:
        check_rate_limit(
            'robot-upload', str(g.current_user.id), limit, 3600)
    except RateLimitExceeded as error:
        raise RobotError(
            'too many uploads, try again later', status=429,
            code='rate_limited',
            retry_after=error.retry_after_seconds) from error
