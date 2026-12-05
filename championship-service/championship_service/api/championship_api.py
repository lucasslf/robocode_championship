import logging
from uuid import uuid4, UUID

from flask import Blueprint, g, jsonify, request, Response, current_app
from werkzeug.exceptions import HTTPException

from championship_service.data.events import ChampionshipEvent
from championship_service.domain import results
from championship_service.domain.championship import Championship, ChampionshipEventRepository
from championship_service.infra import robot_client
from championship_service.infra.auth import (
    optional_claims, require_admin, require_auth)
from championship_service.infra.kafka import (
    championship_event_one_time_consumer_factory,
    championship_message_sender,
)
from championship_service.utils import serializer

bp = Blueprint('championship', __name__, url_prefix='/championship')
battle_bp = Blueprint('battle', __name__, url_prefix='/battle')

logger = logging.getLogger(__name__)

# Finite by design (private ladders run a defined number of battles,
# then stop): cap entries and battles per pairing so one ladder cannot
# monopolize battle compute.
MAX_ENTRIES = 32
MAX_BATTLES_PER_PAIRING = 10


def _repo():
    return ChampionshipEventRepository(
        championship_event_one_time_consumer_factory(),
        championship_message_sender,
    )


def _bad_request(e):
    logger.error(str(e))
    raise HTTPException(
        description=str(e),
        response=Response(status=400, response=str(e)),
    )


def _visible(championship, claims=None):
    """Public: anyone. Private: creator, owners of participating
    robots, and admins (janitor work). Everyone else gets a 404 so
    private ladders are indistinguishable from missing ones."""
    if championship is None:
        return False
    if championship.get('visibility', results.VISIBILITY_PUBLIC) == \
            results.VISIBILITY_PUBLIC:
        return True
    if not claims:
        return False
    if claims.get('role') == 'admin':
        return True
    user_id = str(claims.get('sub'))
    if championship.get('owner_id') == user_id:
        return True
    return user_id in (championship.get('participant_owner_ids') or [])


@bp.route('/', methods=['GET'])
def list_championships():
    """Public championships, newest activity first (guest-readable).
    ?kind=tournament lists public tournaments (slice 7)."""
    return jsonify(results.list_championships(
        kind=_kind_filter()))


@bp.route('/admin', methods=['GET'])
@require_admin
def admin_championships():
    """Janitor list (slice 8): championships, private ladders, and
    tournaments of every visibility. ?kind= filters;
    ?include_deleted=true also shows deleted rows."""
    include_deleted = request.args.get('include_deleted', '').lower() \
        in ('true', '1', 'yes')
    return jsonify(results.list_all_championships(
        kind=_kind_filter(), include_deleted=include_deleted))


@bp.route('/mine', methods=['GET'])
@require_auth
def my_championships():
    """Championships the caller created or participates in — their
    private ladders list. ?kind=tournament for their tournaments."""
    return jsonify(results.list_championships_for_user(
        g.current_user_id, kind=_kind_filter()))


def _kind_filter():
    kind = request.args.get('kind')
    if kind not in (None, results.KIND_CHAMPIONSHIP,
                    results.KIND_TOURNAMENT):
        raise HTTPException(
            description='kind must be championship or tournament',
            response=Response(status=400,
                              response='kind must be championship or '
                                       'tournament'))
    return kind


@bp.route('/', methods=['POST'])
@require_auth
def root():
    data = request.get_json(silent=True) or {}
    try:
        _validate_new_data(data)
        visibility = data.get('visibility', results.VISIBILITY_PUBLIC)
        kind = data.get('kind', results.KIND_CHAMPIONSHIP)
        format = data.get('format')
        if kind == results.KIND_TOURNAMENT and format is None:
            format = results.FORMAT_ROUND_ROBIN
        battles_per_pairing = _battles_per_pairing(data)
        entries = _resolve_entries(data, visibility, kind)
        if entries is not None:
            robots = sorted({UUID(entry['robot_id']) for entry in entries},
                            key=str)
        else:
            robots = list(map(UUID, data['robots']))
        championship_id = uuid4()
        c = Championship.create(
            championship_id=championship_id,
            championship_name=data['name'],
            robots=robots,
            entries=entries,
            battles_per_pairing=battles_per_pairing,
            visibility=visibility,
            owner_id=g.current_user_id,
            kind=kind,
            format=format,
        )
        _repo().save(c)
        # Project immediately so list/detail work before the listener
        # consumes our own ChampionshipCreated event.
        results.record_championship_event(
            c.events[0],
            owner_id=getattr(g, 'current_user_id', None),
            visibility=visibility,
            entries=entries,
            battles_per_pairing=battles_per_pairing,
            kind=kind,
            format=format,
        )
        return json_response(c.current_state)
    except HTTPException:
        raise
    except robot_client.RobotServiceError as e:
        return jsonify(error=e.message), e.status
    except _Forbidden as e:
        return jsonify(error=str(e)), 403
    except Exception as e:
        _bad_request(e)


class _Forbidden(Exception):
    pass


def _battles_per_pairing(data):
    value = data.get('battles_per_pairing', 1)
    if isinstance(value, bool) or not isinstance(value, int) or \
            not 1 <= value <= MAX_BATTLES_PER_PAIRING:
        raise Exception(
            f'battles_per_pairing must be between 1 and '
            f'{MAX_BATTLES_PER_PAIRING}.')
    return value


def _requested_entries(data, kind=results.KIND_CHAMPIONSHIP):
    """Normalize entries/robots input to [{robot_id, version_id}]."""
    if data.get('entries') is not None:
        requested = []
        for item in data['entries']:
            if not isinstance(item, dict) or not item.get('robot_id'):
                raise Exception('each entry needs a robot_id.')
            requested.append({
                'robot_id': str(UUID(str(item['robot_id']))),
                'version_id': (str(UUID(str(item['version_id'])))
                               if item.get('version_id') else None),
            })
        return requested
    if data.get('visibility') == results.VISIBILITY_PRIVATE or \
            kind == results.KIND_TOURNAMENT:
        # Private ladders and tournaments always snapshot versions,
        # even when the caller only named robots.
        return [{'robot_id': str(UUID(str(robot_id))), 'version_id': None}
                for robot_id in data['robots']]
    return None  # legacy public flow: no robot-service round trip


def _resolve_entries(data, visibility, kind=results.KIND_CHAMPIONSHIP):
    """Validate entries against robot-service and snapshot versions.

    Own robots: any version. Other people's robots in a private
    ladder or a tournament (public or private): only when the owner
    allows it (private_ladder_allowed, opt-out default). Unspecified
    version resolves to the robot's active version at creation time.
    """
    requested = _requested_entries(data, kind)
    if requested is None:
        return None
    if len(requested) < 2:
        raise Exception('A championship needs at least two robots to start.')
    if len(requested) > MAX_ENTRIES:
        raise Exception(f'At most {MAX_ENTRIES} entries per championship.')

    robot_ids = sorted({item['robot_id'] for item in requested})
    robots = {str(robot['id']): robot
              for robot in robot_client.get_robots(robot_ids)}

    entries = []
    seen = set()
    for item in requested:
        robot = robots.get(item['robot_id'])
        if robot is None:
            raise Exception(f"robot {item['robot_id']} not found.")
        owner_id = robot.get('owner_id')
        if (visibility == results.VISIBILITY_PRIVATE or
                kind == results.KIND_TOURNAMENT) and \
                owner_id != str(g.current_user_id) and \
                not robot.get('private_ladder_allowed', True):
            raise _Forbidden(
                f"robot {robot.get('name') or item['robot_id']} does not "
                'allow private ladder/tournament participation.')
        version = _resolve_version(robot, item['version_id'])
        entry_id = str(version['id'])
        if entry_id in seen:
            raise Exception('duplicate entry: same robot version twice.')
        seen.add(entry_id)
        entries.append({
            'entry_id': entry_id,
            'robot_id': item['robot_id'],
            'version_id': entry_id,
            'robot_name': robot.get('name'),
            'version_label': version.get('version_label'),
            'owner_id': owner_id,
            'url': version.get('url'),
            'jar_sha256': version.get('jar_sha256'),
        })
    return entries


def _resolve_version(robot, version_id):
    if version_id is None:
        active = robot.get('active_version')
        if not active:
            raise Exception(
                f"robot {robot.get('name') or robot['id']} has no "
                'active version.')
        return active
    if robot.get('active_version_id') == version_id and \
            robot.get('active_version'):
        return robot['active_version']
    for version in robot_client.get_versions(robot['id']):
        if str(version['id']) == version_id:
            return version
    raise Exception(
        f"version {version_id} not found for robot "
        f"{robot.get('name') or robot['id']}.")


def _can_manage(championship_id):
    """Start/delete guard: creator or admin; private ladders are 404
    for non-participants. Returns (projection, error_response)."""
    projection = results.get_championship(championship_id)
    claims = {
        'sub': getattr(g, 'current_user_id', None),
        'role': getattr(g, 'current_role', None),
    }
    if projection is not None and not _visible(projection, claims):
        return None, (jsonify(error='championship not found'), 404)
    if projection is not None and projection.get('owner_id') and \
            projection['owner_id'] != str(g.current_user_id) and \
            g.current_role != 'admin':
        return None, (jsonify(
            error='only the creator or an admin can do that'), 403)
    return projection, None


@bp.route('/<championship_id>/start', methods=['POST'])
@require_auth
def start_championship(championship_id):
    _, error = _can_manage(championship_id)
    if error:
        return error
    try:
        repo = _repo()
        championship = repo.get(championship_id)
        championship.start()
        repo.save(championship)
        results.record_event(championship.events[-1])
        return json_response(championship.current_state)
    except HTTPException:
        raise
    except Exception as e:
        _bad_request(e)


@bp.route('/<championship_id>', methods=['GET'])
def championship_by_id(championship_id):
    claims = optional_claims()
    projection = results.get_championship(championship_id)
    if projection is not None:
        if not _visible(projection, claims):
            return jsonify(error='championship not found'), 404
        return jsonify(projection)
    # Fall back to the Kafka event store for championships that predate
    # the results projection.
    championship = _repo().get(championship_id)
    if championship.current_state.status == 'transient':
        return jsonify(error='championship not found'), 404
    state = championship.current_state
    fallback = {
        'visibility': state.visibility,
        'kind': state.kind,
        'format': state.format,
        'owner_id': state.owner_id,
        'participant_owner_ids': sorted({
            entry['owner_id'] for entry in state.entries or []
            if isinstance(entry, dict) and entry.get('owner_id')
        }),
    }
    if not _visible(fallback, claims):
        return jsonify(error='championship not found'), 404
    return json_response(state)


@bp.route('/<championship_id>', methods=['DELETE'])
@require_auth
def delete_championship(championship_id):
    try:
        deleted_id = UUID(str(championship_id))
    except ValueError:
        return jsonify(error='championship not found'), 404
    projection, error = _can_manage(championship_id)
    if error:
        return error
    if projection is not None and projection.get('status') == 'deleted':
        return '', 204  # already deleted; janitor delete is idempotent
    repo = _repo()
    championship = repo.get(championship_id)
    if projection is None and \
            championship.current_state.status == 'transient':
        return jsonify(error='championship not found'), 404
    championship.delete()
    repo.save(championship)
    results.record_event(
        ChampionshipEvent.championship_deleted(deleted_id)
    )
    return '', 204


@bp.route('/<championship_id>/results', methods=['GET'])
def championship_results(championship_id):
    """Championship + battle results + standings (issue #2)."""
    payload = results.championship_results(championship_id)
    if payload is None or not _visible(payload['championship'],
                                        optional_claims()):
        return jsonify(error='championship not found'), 404
    return jsonify(payload)


@bp.route('/<championship_id>/standings', methods=['GET'])
def championship_standings(championship_id):
    payload = results.championship_results(championship_id)
    if payload is None or not _visible(payload['championship'],
                                        optional_claims()):
        return jsonify(error='championship not found'), 404
    return jsonify(payload['standings'])


@bp.route('/battles/<battle_id>', methods=['GET'])
@battle_bp.route('/<battle_id>', methods=['GET'])
def battle_result(battle_id):
    """Single battle result query (issue #10)."""
    record = results.get_battle_result(battle_id)
    if record is None:
        return jsonify(error='battle not found'), 404
    championship = results.get_championship(record['championship_id'])
    if championship is not None and not _visible(championship,
                                                  optional_claims()):
        return jsonify(error='battle not found'), 404
    return jsonify(record)


def _validate_new_data(data):
    errors = []
    if not data.get('name'):
        logger.info('name was not passed.')
        errors.append('name is required.\n')
    if data.get('entries') is None and 'robots' not in data:
        logger.info('robots was not passed.')
        errors.append('robots is required.\n')
    if data.get('entries') is not None and \
            not isinstance(data['entries'], list):
        errors.append('entries must be a list.\n')
    if 'robots' in data and isinstance(data['robots'], list) and \
            len(data['robots']) < 2 and data.get('entries') is None:
        logger.info('Only one Robot was passed.')
        errors.append('A championship needs at least two robots to start.')
    visibility = data.get('visibility', results.VISIBILITY_PUBLIC)
    if visibility not in (results.VISIBILITY_PUBLIC,
                          results.VISIBILITY_PRIVATE):
        errors.append('visibility must be public or private.')
    kind = data.get('kind', results.KIND_CHAMPIONSHIP)
    if kind not in (results.KIND_CHAMPIONSHIP, results.KIND_TOURNAMENT):
        errors.append('kind must be championship or tournament.')
    format = data.get('format')
    if kind == results.KIND_TOURNAMENT:
        # Extensible format field; round-robin is the only v1 format
        # (playoff bracket next).
        if format not in (None, results.FORMAT_ROUND_ROBIN):
            errors.append(
                f'format must be {results.FORMAT_ROUND_ROBIN} for now.')
    elif format is not None:
        errors.append('format only applies to tournaments.')

    if errors:
        raise Exception(''.join(errors))


def json_response(data):
    return current_app.response_class(
        serializer.dumps(data) + "\n",
        mimetype=current_app.json.mimetype,
    )
