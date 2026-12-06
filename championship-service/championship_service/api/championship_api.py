import logging
import os
from datetime import datetime, timezone
from itertools import combinations
from uuid import uuid4, UUID

from flask import Blueprint, g, jsonify, request, Response, current_app
from werkzeug.exceptions import HTTPException

from championship_service.data.events import (
    ChampionshipEvent, private_ladder_battle_id)
from championship_service.domain import agent_battles, public_ladders, results
from championship_service.domain.championship import Championship
from championship_service.infra import robot_client
from championship_service.infra.auth import (
    optional_claims, optional_scoped_claims, require_admin,
    require_auth)
from championship_service.infra.db import db
from championship_service.infra.errors import (
    ApiError, ConflictError, ForbiddenError, ValidationError)
from championship_service.infra.kafka import championship_message_sender
from championship_service.infra.leader_lock import quota_anchor
from championship_service.infra.rate_limit import (
    RateLimitExceeded, check_rate_limit)
from championship_service.utils import serializer

bp = Blueprint('championship', __name__, url_prefix='/championship')
battle_bp = Blueprint('battle', __name__, url_prefix='/battle')

logger = logging.getLogger(__name__)

# Finite by design (private ladders run a defined number of battles,
# then stop): cap entries, battles per pairing, and total battles
# so one ladder cannot monopolize battle compute (security review
# #4). All env-tunable; quota caps accept 0 = disabled where noted.
MAX_ENTRIES = 32
MAX_BATTLES_PER_PAIRING = 10
MAX_BATTLES_PER_LADDER = 500
# Private battles carry no round count, so battle-service runs the
# engine default. Budget math must charge that, not 1 round (#155).
PRIVATE_LADDER_ROUNDS = 50


def _env_int(name, default):
    try:
        return int(os.environ.get(name, default))
    except (TypeError, ValueError):
        return default


def _max_entries():
    return max(2, _env_int('PRIVATE_LADDER_MAX_ENTRIES', MAX_ENTRIES))


def _max_battles_per_pairing():
    return max(1, _env_int(
        'PRIVATE_LADDER_MAX_BATTLES_PER_PAIRING',
        MAX_BATTLES_PER_PAIRING))


def _check_ladder_quotas(entry_count, battles_per_pairing):
    total_battles = (entry_count * (entry_count - 1) // 2
                     * battles_per_pairing)
    limit = _env_int(
        'PRIVATE_LADDER_MAX_BATTLES', MAX_BATTLES_PER_LADDER)
    if limit > 0 and total_battles > limit:
        raise ValidationError(
            f'private ladder would run {total_battles} battles, '
            f'over the {limit} battle limit; reduce entries or '
            'battles_per_pairing.')
    per_user = _env_int('MAX_ACTIVE_PRIVATE_LADDERS_PER_USER', 10)
    if per_user > 0:
        active = db.session.execute(
            db.select(db.func.count(results.ChampionshipProjection.id))
            .where(
                results.ChampionshipProjection.owner_id
                == str(g.current_user_id),
                results.ChampionshipProjection.visibility
                == results.VISIBILITY_PRIVATE,
                results.ChampionshipProjection.status.notin_(
                    ('deleted', 'finished', 'failed', 'invalid')),
            )).scalar_one()
        if active >= per_user:
            raise ValidationError(
                f'private ladder quota reached ({per_user} active '
                'ladders per user); delete or finish one first.')


def _check_creation_rate_limit():
    limit = _env_int('PRIVATE_LADDER_CREATE_RATE_LIMIT_PER_HOUR', 20)
    try:
        check_rate_limit(
            'private-ladder-create', str(g.current_user_id),
            limit, 3600)
    except RateLimitExceeded as error:
        raise HTTPException(
            description='too many private ladders created, '
                        'try again later',
            response=Response(
                status=429,
                response='too many private ladders created, '
                         'try again later',
                headers={'Retry-After': str(
                    error.retry_after_seconds)}),
        ) from error


def _private_rounds_today(owner_id=None):
    """Private-ladder battle-rounds recorded since UTC midnight.

    The start endpoint pre-creates the pending battle records as
    its budget reservation (under the quota anchor), so a burst
    of starts cannot overshoot inside the async window before
    ChampionshipStarted is consumed (#155).
    """
    midnight = datetime.now(timezone.utc).replace(
        hour=0, minute=0, second=0, microsecond=0, tzinfo=None)
    query = (
        db.select(db.func.coalesce(db.func.sum(db.func.coalesce(
            results.BattleResultRecord.rounds, PRIVATE_LADDER_ROUNDS)), 0))
        .join(results.ChampionshipProjection,
              results.BattleResultRecord.championship_id
              == results.ChampionshipProjection.id)
        .where(
            results.ChampionshipProjection.visibility
            == results.VISIBILITY_PRIVATE,
            results.BattleResultRecord.created_at >= midnight))
    if owner_id is not None:
        query = query.where(
            results.ChampionshipProjection.owner_id == str(owner_id))
    return db.session.execute(query).scalar_one()


def _check_start_budgets(owner_id, total_battles):
    """Global + daily compute budgets for starting a private ladder
    (#155). Per-ladder/per-user caps alone let one user queue
    10 ladders x 500 battles x 50 rounds and starve the public
    ladder for days; finished ladders freed quota, so it repeated.
    All knobs env-tunable, 0 disables. Excess starts get 429."""
    pending_cap = _env_int('PRIVATE_LADDER_MAX_PENDING_GLOBAL', 512)
    if pending_cap > 0:
        pending = db.session.execute(
            db.select(db.func.count(results.BattleResultRecord.battle_id))
            # Retrying battles will consume compute again, so
            # they count against the queue bound too.
            .where(results.BattleResultRecord.status.in_(
                ('pending', 'retrying')))
        ).scalar_one()
        if pending + total_battles > pending_cap:
            raise ApiError(
                f'compute queue is full ({pending} battles pending, '
                f'cap {pending_cap}); try starting this ladder later',
                status=429, code='compute_budget_exceeded')
    rounds = total_battles * PRIVATE_LADDER_ROUNDS
    per_user = _env_int(
        'PRIVATE_LADDER_DAILY_ROUND_BUDGET_PER_USER', 25_000)
    if per_user > 0 and owner_id is not None:
        used = _private_rounds_today(owner_id)
        if used + rounds > per_user:
            raise ApiError(
                f'daily private-ladder compute budget reached '
                f'({used} of {per_user} battle-rounds used today); '
                'try again tomorrow',
                status=429, code='compute_budget_exceeded')
    global_budget = _env_int(
        'PRIVATE_LADDER_DAILY_ROUND_BUDGET_GLOBAL', 100_000)
    if global_budget > 0:
        used = _private_rounds_today()
        if used + rounds > global_budget:
            raise ApiError(
                f'daily private-ladder compute budget reached '
                f'({used} of {global_budget} battle-rounds used '
                'today across all users); try again tomorrow',
                status=429, code='compute_budget_exceeded')


def _visible(championship, claims=None):
    """Private ladders only (tournaments and public championships
    were removed 2026-12-04; legacy rows are unreachable): creator,
    owners of participating robots, and admins. Everyone else gets
    a 404 so private ladders are indistinguishable from missing."""
    if championship is None:
        return False
    if championship.get('visibility') != results.VISIBILITY_PRIVATE or \
            championship.get('kind', results.KIND_CHAMPIONSHIP) != \
            results.KIND_CHAMPIONSHIP:
        return False
    if not claims:
        return False
    if claims.get('role') == 'admin':
        return True
    user_id = str(claims.get('sub'))
    if championship.get('owner_id') == user_id:
        return True
    return user_id in (championship.get('participant_owner_ids') or [])


@bp.route('/admin', methods=['GET'])
@require_admin
def admin_championships():
    """Janitor list: private ladders.
    ?include_deleted=true also shows deleted rows."""
    include_deleted = request.args.get('include_deleted', '').lower() \
        in ('true', '1', 'yes')
    return jsonify(results.list_all_championships(
        include_deleted=include_deleted))


@bp.route('/mine', methods=['GET'])
@require_auth
def my_championships():
    """Private ladders the caller created or participates in."""
    return jsonify(results.list_championships_for_user(
        g.current_user_id))


@bp.route('/', methods=['POST'])
@require_auth
def root():
    _check_creation_rate_limit()
    data = request.get_json(silent=True) or {}
    try:
        _validate_new_data(data)
        visibility = results.VISIBILITY_PRIVATE
        battles_per_pairing = _battles_per_pairing(data)
        entries = _resolve_entries(data)
        robots = sorted({UUID(entry['robot_id']) for entry in entries},
                        key=str)
        championship_id = uuid4()
        c = Championship.create(
            championship_id=championship_id,
            championship_name=data['name'],
            robots=robots,
            entries=entries,
            battles_per_pairing=battles_per_pairing,
            visibility=visibility,
            owner_id=g.current_user_id,
        )
        # Active-ladder quota check and the projection insert must
        # be atomic against concurrent creates: under the quota
        # anchor, check then record (its commit releases the
        # anchor and makes the ladder count). The event send
        # follows outside the lock; on failure the still-pending
        # projection is removed so it does not consume quota for
        # a ladder that was never announced. (An ambiguously
        # delivered event re-creates it via the listener, with
        # owner/entries carried on the event.)
        with quota_anchor():
            _check_ladder_quotas(len(entries), battles_per_pairing)
            results.record_championship_event(
                c.events[0],
                owner_id=getattr(g, 'current_user_id', None),
                visibility=visibility,
                entries=entries,
                battles_per_pairing=battles_per_pairing,
            )
        try:
            championship_message_sender.send(c.events[0])
        except Exception:
            db.session.execute(
                db.delete(results.ChampionshipProjection).where(
                    results.ChampionshipProjection.id
                    == str(championship_id),
                    results.ChampionshipProjection.status
                    == 'pending'))
            db.session.commit()
            raise
        return json_response(c.current_state)
    except robot_client.RobotServiceError as e:
        return jsonify(error=e.message, code='robot_service_error'), e.status



def _battles_per_pairing(data):
    value = data.get('battles_per_pairing', 1)
    if isinstance(value, bool) or not isinstance(value, int) or \
            not 1 <= value <= _max_battles_per_pairing():
        raise ValidationError(
            f'battles_per_pairing must be between 1 and '
            f'{_max_battles_per_pairing()}.')
    return value


def _uuid_or_validation(value):
    try:
        return str(UUID(str(value)))
    except ValueError:
        raise ValidationError('invalid id in request data')


def _requested_entries(data):
    """Normalize entries/robots input to [{robot_id, version_id}]."""
    if data.get('entries') is not None:
        requested = []
        for item in data['entries']:
            if not isinstance(item, dict) or not item.get('robot_id'):
                raise ValidationError('each entry needs a robot_id.')
            requested.append({
                'robot_id': _uuid_or_validation(item['robot_id']),
                'version_id': (_uuid_or_validation(item['version_id'])
                               if item.get('version_id') else None),
            })
        return requested
    # Private ladders always snapshot versions, even when the
    # caller only named robots.
    return [{'robot_id': _uuid_or_validation(robot_id),
             'version_id': None}
            for robot_id in data['robots']]


def _resolve_entries(data):
    """Validate entries against robot-service and snapshot versions.

    Own robots: any version. Other people's robots: only when the
    owner allows it (private_ladder_allowed, opt-out default).
    Unspecified version resolves to the robot's active version at
    creation time.
    """
    requested = _requested_entries(data)
    if len(requested) < 2:
        raise ValidationError('A private ladder needs at least two robots.')
    if len(requested) > _max_entries():
        raise ValidationError(
            f'At most {_max_entries()} entries per private ladder.')

    robot_ids = sorted({item['robot_id'] for item in requested})
    robots = {str(robot['id']): robot
              for robot in robot_client.get_robots(robot_ids)}

    entries = []
    seen = set()
    for item in requested:
        robot = robots.get(item['robot_id'])
        if robot is None:
            raise ValidationError(f"robot {item['robot_id']} not found.")
        owner_id = robot.get('owner_id')
        if owner_id != str(g.current_user_id) and \
                not robot.get('private_ladder_allowed', True):
            raise ForbiddenError(
                f"robot {robot.get('name') or item['robot_id']} does not "
                'allow private ladder participation.')
        version = _resolve_version(robot, item['version_id'])
        entry_id = str(version['id'])
        if entry_id in seen:
            raise ValidationError('duplicate entry: same robot version twice.')
        seen.add(entry_id)
        entries.append({
            'entry_id': entry_id,
            'robot_id': item['robot_id'],
            'version_id': entry_id,
            'robot_name': robot.get('name'),
            'version_label': version.get('version_label'),
            # Snapshot the declaration with the entry so mixed
            # private-ladder standings/battle rows can tag
            # AI-built robots even if the robot later leaves the
            # public ladders or is deleted.
            'ai_built': bool(robot.get('ai_built')),
            'owner_id': owner_id,
            'url': version.get('url'),
            'jar_sha256': version.get('jar_sha256'),
        })
    return entries


def _resolve_version(robot, version_id):
    if version_id is None:
        active = robot.get('active_version')
        if not active:
            raise ValidationError(
                f"robot {robot.get('name') or robot['id']} has no "
                'active version.')
        return active
    if robot.get('active_version_id') == version_id and \
            robot.get('active_version'):
        return robot['active_version']
    for version in robot_client.get_versions(robot['id']):
        if str(version['id']) == version_id:
            return version
    raise ValidationError(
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
    if projection is None or not _visible(projection, claims):
        return None, (jsonify(error='private ladder not found',
                              code='not_found'), 404)
    if projection.get('owner_id') and \
            projection['owner_id'] != str(g.current_user_id) and \
            g.current_role != 'admin':
        return None, (jsonify(
            error='only the creator or an admin can do that',
            code='forbidden'), 403)
    return projection, None


def _reserve_private_battles(projection):
    """Pre-create the ladder's pending battle records.

    This is the start budget reservation: pending/daily counts
    include these rows from the reserving commit, instead of
    only once ChampionshipStarted is consumed and the handler
    emits BattleCreated. Ids are the deterministic ones the
    handler derives, so its recorder dedupes onto these rows.
    Returns the battle ids (for send-failure compensation).
    Caller holds the quota anchor and commits.
    """
    entries = projection.get('entries') or [
        {'entry_id': str(robot_id)}
        for robot_id in projection.get('robots') or []]
    per_pairing = projection.get('battles_per_pairing') or 1
    now = datetime.now(timezone.utc).replace(tzinfo=None)
    battle_ids = []
    for first, second in combinations(entries, 2):
        for index in range(per_pairing):
            battle_id = str(private_ladder_battle_id(
                projection['id'], first['entry_id'],
                second['entry_id'], index))
            battle_ids.append(battle_id)
            if db.session.get(
                    results.BattleResultRecord, battle_id) is None:
                db.session.add(results.BattleResultRecord(
                    battle_id=battle_id,
                    championship_id=str(projection['id']),
                    robot_1=str(first['entry_id']),
                    robot_2=str(second['entry_id']),
                    status='pending',
                    robot_1_name=first.get('robot_name'),
                    robot_2_name=second.get('robot_name'),
                    rounds=PRIVATE_LADDER_ROUNDS,
                    created_at=now,
                ))
    return battle_ids


def _release_start_reservation(championship_id, battle_ids):
    """Undo a start whose ChampionshipStarted send failed: drop
    the still-pending reservation records (budget refunded, no
    battles were announced) and return the ladder to ready."""
    if battle_ids:
        db.session.execute(
            db.delete(results.BattleResultRecord).where(
                results.BattleResultRecord.battle_id.in_(battle_ids),
                results.BattleResultRecord.status == 'pending'))
    db.session.execute(
        db.update(results.ChampionshipProjection)
        .where(results.ChampionshipProjection.id
               == str(championship_id),
               results.ChampionshipProjection.status == 'started')
        .values(status='ready'))
    db.session.commit()


@bp.route('/<championship_id>/start', methods=['POST'])
@require_auth
def start_championship(championship_id):
    # Projection-driven (#157): the SQL projection holds monotonic
    # status/entries, so start no longer replays the whole Kafka
    # topic through a leaked one-time consumer (whose bounded poll
    # could also miss ChampionshipValidated and 409 a valid start).
    projection, error = _can_manage(championship_id)
    if error:
        return error
    if projection.get('status') != 'ready':
        raise ConflictError('Invalid action')
    # Compute budgets (#155) gate the start, the moment battles
    # are emitted; a non-ready ladder raised above instead of a
    # misleading 429. Budget check, the ready->started claim,
    # and the pending-record reservation are one atomic section
    # under the quota anchor, so concurrent starts (same ladder
    # or different ladders/users) cannot both pass a budget or
    # double-start. The send follows the reserving commit,
    # outside the lock.
    with quota_anchor():
        projection, error = _can_manage(championship_id)
        if error:
            return error
        if projection.get('status') != 'ready':
            raise ConflictError('Invalid action')
        entry_count = len(projection.get('entries')
                          or projection.get('robots') or [])
        total_battles = (entry_count * (entry_count - 1) // 2
                         * (projection.get('battles_per_pairing')
                            or 1))
        _check_start_budgets(
            projection.get('owner_id') or g.current_user_id,
            total_battles)
        claimed = db.session.execute(
            db.update(results.ChampionshipProjection)
            .where(results.ChampionshipProjection.id
                   == str(projection['id']),
                   results.ChampionshipProjection.status == 'ready')
            .values(status='started')).rowcount
        if claimed != 1:
            raise ConflictError('Invalid action')
        battle_ids = _reserve_private_battles(projection)
        event = ChampionshipEvent.championship_started(
            UUID(projection['id']),
            [UUID(str(robot_id))
             for robot_id in projection.get('robots') or []],
            entries=projection.get('entries'),
            battles_per_pairing=projection.get('battles_per_pairing'),
            kind=projection.get('kind'),
            format=projection.get('format'),
        )
        db.session.commit()
    try:
        championship_message_sender.send(event)
    except Exception:
        _release_start_reservation(championship_id, battle_ids)
        raise
    results.record_event(event)
    return jsonify(results.get_championship(championship_id))


@bp.route('/<championship_id>', methods=['GET'])
def championship_by_id(championship_id):
    # Projection only (#157): the pre-projection Kafka replay
    # fallback leaked a consumer per miss and legacy rows are
    # unreachable through the API anyway.
    projection = results.get_championship(championship_id)
    if projection is None or not _visible(projection, optional_claims()):
        return jsonify(error='private ladder not found',
                       code='not_found'), 404
    return jsonify(projection)


@bp.route('/<championship_id>', methods=['DELETE'])
@require_auth
def delete_championship(championship_id):
    try:
        deleted_id = UUID(str(championship_id))
    except ValueError:
        return jsonify(error='private ladder not found',
                       code='not_found'), 404
    projection, error = _can_manage(championship_id)
    if error:
        return error
    if projection.get('status') == 'deleted':
        return '', 204  # already deleted; janitor delete is idempotent
    event = ChampionshipEvent.championship_deleted(deleted_id)
    championship_message_sender.send(event)
    results.record_event(event)
    return '', 204


@bp.route('/<championship_id>/results', methods=['GET'])
def championship_results(championship_id):
    """Championship + battle results + standings (issue #2)."""
    payload = results.championship_results(championship_id)
    if payload is None or not _visible(payload['championship'],
                                        optional_claims()):
        return jsonify(error='private ladder not found', code='not_found'), 404
    return jsonify(payload)


@bp.route('/<championship_id>/standings', methods=['GET'])
def championship_standings(championship_id):
    payload = results.championship_results(championship_id)
    if payload is None or not _visible(payload['championship'],
                                        optional_claims()):
        return jsonify(error='private ladder not found', code='not_found'), 404
    return jsonify(payload['standings'])


def _battle_ai_built(record, championship, live_fallback=False):
    """robot_1/robot_2 ai_built flags for tagging mixed battle
    surfaces. Private-ladder entry snapshots win; public-ladder
    membership next; live robot-service last, only where
    membership cannot answer (private/agent battles with
    private-only robots) so a guest replay read never gains a
    robot-service dependency just for a marker. Unknown stays
    None, never assumed human, and a robot-service outage only
    loses the marker."""
    flags = {}
    fallback_ids = {}
    entries = (championship or {}).get('entries') or []
    entry_flags = results.entry_ai_built_by_id(championship)
    for side in ('robot_1', 'robot_2'):
        battle_robot_id = str(record[side])
        fallback_ids[side] = battle_robot_id
        if battle_robot_id in entry_flags:
            flags[side] = entry_flags[battle_robot_id]
        for entry in entries:
            if isinstance(entry, dict) and battle_robot_id in (
                    str(entry.get('entry_id')),
                    str(entry.get('robot_id'))) \
                    and entry.get('robot_id'):
                fallback_ids[side] = str(entry['robot_id'])
                if side not in flags \
                        and str(entry['robot_id']) in entry_flags:
                    flags[side] = entry_flags[str(entry['robot_id'])]
                break
    unresolved = [side for side in ('robot_1', 'robot_2')
                  if side not in flags]
    if unresolved:
        wanted = {fallback_ids[side] for side in unresolved}
        memberships = public_ladders.PublicLadderEntry.query.filter(
            public_ladders.PublicLadderEntry.robot_id.in_(wanted)).all()
        # Mega membership is synced for every public robot and is
        # the freshest after an ai_built correction; an inactive
        # specific-ladder row can carry the pre-correction flag.
        memberships.sort(key=lambda entry: (
            entry.ladder != public_ladders.LADDER_MEGA,
            not entry.active))
        for entry in memberships:
            for side in unresolved:
                if side not in flags \
                        and fallback_ids[side] == entry.robot_id:
                    flags[side] = bool(entry.ai_built)
    unresolved = [side for side in ('robot_1', 'robot_2')
                  if side not in flags]
    if unresolved and live_fallback:
        try:
            robots = robot_client.get_robots(sorted({
                fallback_ids[side] for side in unresolved}))
        except robot_client.RobotServiceError:
            robots = []
        live_flags = {
            str(robot['id']): bool(robot['ai_built'])
            for robot in robots or []
            if isinstance(robot, dict) and robot.get('id')
            and 'ai_built' in robot
        }
        for side in unresolved:
            if fallback_ids[side] in live_flags:
                flags[side] = live_flags[fallback_ids[side]]
    return {
        'robot_1_ai_built': flags.get('robot_1'),
        'robot_2_ai_built': flags.get('robot_2'),
    }


def _capture_access(record, championship, claims):
    """Which robots' capture data (console/paint/debug/stack
    traces) the viewer may see (issue #153): each robot's owner,
    and admins for both. Everyone else — guests, the opponent,
    the private-ladder creator who does not own the robot — gets
    none. Owner snapshots win (private-ladder entries, then
    public-ladder membership); live robot-service ownership is
    only a fallback for legacy battles with no snapshot. Any
    lookup failure fails closed."""
    access = {'robot_1': False, 'robot_2': False}
    if not claims:
        return access
    if claims.get('role') == 'admin':
        return {'robot_1': True, 'robot_2': True}
    user_id = str(claims.get('sub'))
    owners = {}
    # Robot id to ask robot-service about if no snapshot owner:
    # the entry's robot for private ladders (battle robot_1/2 are
    # version/entry ids there), else the battle's robot id.
    fallback_ids = {}
    entries = (championship or {}).get('entries') or []
    for side in ('robot_1', 'robot_2'):
        battle_robot_id = str(record[side])
        fallback_ids[side] = battle_robot_id
        for entry in entries:
            if not isinstance(entry, dict):
                continue
            if battle_robot_id in (str(entry.get('entry_id')),
                                   str(entry.get('robot_id'))):
                if entry.get('owner_id'):
                    owners[side] = str(entry['owner_id'])
                if entry.get('robot_id'):
                    fallback_ids[side] = str(entry['robot_id'])
                break
    unresolved = [side for side in access if side not in owners]
    if unresolved:
        wanted = {fallback_ids[side] for side in unresolved}
        for entry in public_ladders.PublicLadderEntry.query.filter(
                public_ladders.PublicLadderEntry.robot_id.in_(
                    wanted)).all():
            if not entry.owner_id:
                continue
            for side in unresolved:
                if fallback_ids[side] == entry.robot_id:
                    owners[side] = str(entry.owner_id)
    unresolved = [side for side in access if side not in owners]
    if unresolved:
        try:
            robots = robot_client.get_robots(
                sorted({fallback_ids[side] for side in unresolved}))
        except robot_client.RobotServiceError:
            robots = []
        live_owners = {
            str(robot['id']): str(robot['owner_id'])
            for robot in robots or []
            if isinstance(robot, dict) and robot.get('id')
            and robot.get('owner_id')
        }
        for side in unresolved:
            owner = live_owners.get(fallback_ids[side])
            if owner:
                owners[side] = owner
    for side in access:
        access[side] = owners.get(side) == user_id
    return access


@bp.route('/battles/<battle_id>', methods=['GET'])
@battle_bp.route('/<battle_id>', methods=['GET'])
def battle_result(battle_id):
    """Single battle result query (issue #10)."""
    record = results.get_battle_result(battle_id)
    if record is None:
        return jsonify(error='battle not found', code='not_found'), 404
    # Agent-requested battles are owner-only (agentic CLI slice):
    # they belong to no championship, so without this check the
    # legacy public-battle readability below would leak them to
    # anyone who learns a battle id.
    agent_battle = agent_battles.get_agent_battle(battle_id)
    if agent_battle is not None:
        claims = optional_scoped_claims('battles:read')
        if not claims or (claims.get('role') != 'admin'
                          and agent_battle.owner_id
                          != str(claims.get('sub'))):
            return jsonify(error='battle not found', code='not_found'), 404
        record = dict(record)
        record.update(_battle_ai_built(
            record, None, live_fallback=True))
        return jsonify(record)
    championship = results.get_championship(record['championship_id'])
    claims = optional_claims()
    # Private-ladder battles are participant-only. Public-ladder
    # battles have no projection; legacy public battles stay readable.
    if championship is not None and \
            championship.get('visibility') == results.VISIBILITY_PRIVATE \
            and not _visible(championship, claims):
        return jsonify(error='battle not found', code='not_found'), 404
    record = dict(record)
    record.update(_battle_ai_built(
        record, championship,
        live_fallback=bool(
            championship and championship.get('visibility')
            == results.VISIBILITY_PRIVATE)))
    record['capture_access'] = _capture_access(
        record, championship, claims)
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
        errors.append('A private ladder needs at least two robots.')
    visibility = data.get('visibility', results.VISIBILITY_PRIVATE)
    if visibility != results.VISIBILITY_PRIVATE:
        errors.append(
            'only private ladders can be created; public '
            'championships were removed.')
    if data.get('kind') not in (None, results.KIND_CHAMPIONSHIP) or \
            data.get('format') is not None:
        errors.append(
            'tournaments were removed; create a private ladder.')

    if errors:
        raise ValidationError(''.join(errors))


def json_response(data):
    return current_app.response_class(
        serializer.dumps(data) + "\n",
        mimetype=current_app.json.mimetype,
    )
