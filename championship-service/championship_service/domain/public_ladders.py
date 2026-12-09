"""Public ladders (app slice 6): human / AI / mega, divisions, APS.

Membership is synced from robot-service (the source of truth for
ownership, the ai_built declaration, ladder_participation, and the
active version). A robot with ladder participation on and an active
version enters its specific ladder (human or AI) plus the mega rumble,
starting in the access division. Activating a new version vacates any
main-division spot: the membership drops back to access and only
battles fought by the current version count.

Battles are tagged with every ladder they count for at schedule time:
human-vs-human counts for human + mega, AI-vs-AI for AI + mega, cross
battles for mega only. The scheduler therefore never needs to run the
same pairing twice for two ladders.

Same-owner pairings never count (GHSA-3r25-xw3r-mr49): an owner's
feeder robots could recognise their main robot and throw those games,
inflating its APS. The scheduler does not plan same-owner pairings,
and already-fought same-owner battles are excluded from APS,
standings, promotion, robot details and pairing coverage, so
historical feeder results do not keep counting. Unclaimed robots
(owner null) are not same-owner with anyone, including each other.
"""

import copy
import logging
import math
import os
import threading
import time
from datetime import timedelta
from itertools import combinations
from uuid import UUID, uuid4, uuid5, NAMESPACE_URL

from sqlalchemy import case, func
from sqlalchemy.orm import load_only

from championship_service.data.events import BattleEvent
from championship_service.domain import aps as aps_module
from championship_service.domain.common import iso as _iso
from championship_service.domain.common import utcnow as _utcnow
from championship_service.domain.ladder_config import LadderConfig  # noqa: F401  (re-exported)
from championship_service.domain.results import BattleResultRecord
from championship_service.infra import robot_client
from championship_service.infra.db import db
from championship_service.infra.leader_lock import quota_anchor

logger = logging.getLogger(__name__)

LADDER_HUMAN = 'human'
LADDER_AI = 'ai'
LADDER_MEGA = 'mega'
LADDERS = (LADDER_HUMAN, LADDER_AI, LADDER_MEGA)
LADDER_NAMES = {
    LADDER_HUMAN: 'Human ladder',
    LADDER_AI: 'AI ladder',
    LADDER_MEGA: 'Mega rumble',
}
DIVISION_MAIN = 'main'
DIVISION_ACCESS = 'access'
DIVISIONS = (DIVISION_MAIN, DIVISION_ACCESS)

# --- standings cache (#255) -------------------------------------------
# all_standings/ladder_standings used to load every finished battle
# and recompute APS in Python on each call. Cache the built payload
# in-process, keyed by config, guarded by a cheap SQL fingerprint
# (aggregate counts/sums/max timestamps -- no row materialisation)
# so any battle finish, membership change or promotion that slips
# past explicit invalidation still busts the cache, plus a TTL
# backstop. Explicit invalidation fires on battle finish (results),
# promotion and membership sync below.
_standings_cache = {}
_standings_cache_lock = threading.Lock()
_standings_generation = 0


def _standings_cache_ttl():
    try:
        return max(0, int(os.environ.get(
            'DOMAIN_STANDINGS_CACHE_TTL_SECONDS', 60)))
    except (TypeError, ValueError):
        return 60


def invalidate_standings_cache():
    """Drop cached standings (battle finish / promotion / sync)."""
    global _standings_generation
    with _standings_cache_lock:
        _standings_generation += 1
        _standings_cache.clear()


def _standings_fingerprint():
    battles = db.session.query(
        func.count(BattleResultRecord.battle_id),
        func.coalesce(func.sum(BattleResultRecord.score_1), 0),
        func.coalesce(func.sum(BattleResultRecord.score_2), 0),
        func.max(BattleResultRecord.finished_at),
    ).filter(
        BattleResultRecord.status == 'finished',
        BattleResultRecord.ladder_contexts.isnot(None)).one()
    entries = db.session.query(
        func.count(PublicLadderEntry.robot_id),
        func.max(PublicLadderEntry.updated_at),
        func.coalesce(func.sum(case(
            (PublicLadderEntry.division == DIVISION_MAIN, 1),
            else_=0)), 0),
        func.coalesce(func.sum(case(
            (PublicLadderEntry.active.is_(True), 1), else_=0)), 0),
    ).one()
    state = db.session.get(PublicLadderState, 1)
    return (
        tuple(str(value) for value in battles),
        tuple(str(value) for value in entries),
        str(state.last_promotion_at) if state else 'None',
        str(state.last_schedule_at) if state else 'None',
    )


def _cached_standings(key, build):
    ttl = _standings_cache_ttl()
    if ttl <= 0:
        return build()
    try:
        fingerprint = _standings_fingerprint()
    except Exception:
        logger.exception('standings fingerprint failed; uncached')
        db.session.rollback()
        return build()
    with _standings_cache_lock:
        generation = _standings_generation
        hit = _standings_cache.get(key)
        if hit is not None and hit[0] > time.monotonic() \
                and hit[1] == fingerprint \
                and hit[2] == generation:
            return copy.deepcopy(hit[3])
    payload = build()
    with _standings_cache_lock:
        # A finish/promotion during the build bumped the
        # generation: do not store a possibly-stale payload.
        if generation == _standings_generation:
            _standings_cache[key] = (
                time.monotonic() + ttl, fingerprint, generation,
                copy.deepcopy(payload))
    return payload




class PublicLadderEntry(db.Model):
    """One robot's membership in one ladder pipeline."""

    __tablename__ = 'public_ladder_entry'

    ladder = db.Column(db.String(16), primary_key=True)
    robot_id = db.Column(db.String(36), primary_key=True)
    division = db.Column(
        db.String(16), nullable=False, default=DIVISION_ACCESS)
    active = db.Column(db.Boolean, nullable=False, default=True)
    ai_built = db.Column(db.Boolean, nullable=False, default=False)
    owner_id = db.Column(db.String(36), nullable=True)
    owner_username = db.Column(db.String(64), nullable=True)
    # Original author for legacy imports, synced from robot-service
    # so unclaimed robots (owner null) still show clear attribution
    # in standings. See docs/unclaimed-legacy.md.
    author_name = db.Column(db.String(128), nullable=True)
    robot_name = db.Column(db.String(255), nullable=True)
    version_id = db.Column(db.String(36), nullable=True)
    version_label = db.Column(db.String(64), nullable=True)
    url = db.Column(db.String(512), nullable=True)
    # Slice 3: recorded jar SHA-256 for the active version, synced
    # from robot-service and carried on BattleCreated.
    jar_sha256 = db.Column(db.String(64), nullable=True)
    entered_at = db.Column(db.DateTime, nullable=False, default=_utcnow)
    version_since = db.Column(db.DateTime, nullable=True)
    updated_at = db.Column(db.DateTime, nullable=False, default=_utcnow)


class PublicLadderState(db.Model):
    __tablename__ = 'public_ladder_state'

    id = db.Column(db.Integer, primary_key=True)
    last_promotion_at = db.Column(db.DateTime, nullable=True)
    last_schedule_at = db.Column(db.DateTime, nullable=True)


def _state():
    state = db.session.get(PublicLadderState, 1)
    if state is None:
        state = PublicLadderState(id=1)
        db.session.add(state)
        db.session.flush()
    return state


def next_promotion_at(state, config):
    """When the next automatic promotion becomes due.

    Anchored on the persisted last_promotion_at (the moment the
    last cycle ran, or the first scheduler check started the
    clock) plus the configured interval -- the same due time
    run_promotion gates on. None until that clock exists. May
    be in the past if the scheduler has not ticked since it
    came due (or membership sync is failing); it then runs on
    the next successful tick.
    """
    if state.last_promotion_at is None:
        return None
    return state.last_promotion_at + timedelta(
        days=config.promotion_interval_days)


def ladders_for_robot(ai_built):
    return (LADDER_AI if ai_built else LADDER_HUMAN, LADDER_MEGA)


def _same_owner(entry_1, entry_2):
    """Both robots belong to the same account. Unclaimed robots
    (owner null/empty) share no owner, so they still pair and
    count against everyone, including other unclaimed robots."""
    owner_1 = getattr(entry_1, 'owner_id', None)
    owner_2 = getattr(entry_2, 'owner_id', None)
    return bool(owner_1) and bool(owner_2) and \
        str(owner_1) == str(owner_2)


def battle_contexts(primary_ladder, robot_1_ai, robot_2_ai):
    """Every ladder a battle counts for (dual counting)."""
    contexts = [primary_ladder]
    if primary_ladder in (LADDER_HUMAN, LADDER_AI):
        contexts.append(LADDER_MEGA)
    elif robot_1_ai == robot_2_ai:
        contexts.append(LADDER_AI if robot_1_ai else LADDER_HUMAN)
    return contexts


# --- membership sync ---------------------------------------------------

def sync_memberships(robots=None):
    """Reconcile memberships with robot-service. Returns a summary.

    New robots enter access; a version change drops the robot back to
    access in every ladder (spot vacated, must requalify); opting out
    of ladder participation (or soft delete, which hides the robot
    upstream) deactivates the membership but keeps its history.
    """
    if robots is None:
        robots = robot_client.list_robots()
    # Validate the whole payload before touching memberships: a
    # malformed reply must keep the stored ladder, not deactivate
    # everyone (or half-sync then raise on a missing id).
    if not isinstance(robots, list) or any(
            not isinstance(robot, dict) or not robot.get('id')
            or (robot.get('active_version') is not None
                and not isinstance(robot.get('active_version'), dict))
            for robot in robots):
        raise robot_client.RobotServiceError(
            'robot-service returned a malformed robot list')
    now = _utcnow()
    eligible = {}
    for robot in robots or []:
        active_version = robot.get('active_version') or {}
        if not robot.get('ladder_participation', True):
            continue
        if not active_version.get('id'):
            continue
        eligible[str(robot['id'])] = robot

    entries = PublicLadderEntry.query.all()
    by_key = {(entry.ladder, entry.robot_id): entry for entry in entries}
    summary = {'entered': 0, 'requalified': 0, 'deactivated': 0,
               'active_robots': len(eligible)}

    wanted = set()
    changed = False
    for robot_id, robot in eligible.items():
        ai_built = bool(robot.get('ai_built'))
        version = robot['active_version']
        for ladder in ladders_for_robot(ai_built):
            wanted.add((ladder, robot_id))
            entry = by_key.get((ladder, robot_id))
            if entry is None:
                entry = PublicLadderEntry(
                    ladder=ladder, robot_id=robot_id,
                    division=DIVISION_ACCESS, entered_at=now,
                    version_since=now)
                db.session.add(entry)
                by_key[(ladder, robot_id)] = entry
                summary['entered'] += 1
                changed = True
            elif entry.version_id != str(version['id']):
                # New version: vacate the main spot, requalify from
                # access. Old-version battles stop counting because
                # standings/scheduler match on version ids.
                entry.division = DIVISION_ACCESS
                entry.version_since = now
                summary['requalified'] += 1
                changed = True
            # Write-on-read fix (#157): standings GETs sync, so only
            # touch fields (and updated_at) that actually changed;
            # an unchanged membership must not rewrite the row or
            # force a commit on every cache window / scheduler tick.
            fields = {
                'active': True,
                'ai_built': ai_built,
                'owner_id': robot.get('owner_id'),
                'owner_username': robot.get('owner_username'),
                'author_name': robot.get('author_name'),
                'robot_name': robot.get('name'),
                'version_id': str(version['id']),
                'version_label': version.get('version_label'),
                'url': version.get('url'),
                'jar_sha256': version.get('jar_sha256'),
            }
            dirty = any(getattr(entry, name) != value
                        for name, value in fields.items())
            if dirty:
                for name, value in fields.items():
                    setattr(entry, name, value)
                entry.updated_at = now
                changed = True
            elif entry in db.session.new:
                entry.updated_at = now

    for entry in entries:
        if (entry.ladder, entry.robot_id) not in wanted and entry.active:
            entry.active = False
            entry.updated_at = now
            changed = True
            # An ai_built correction moves pipelines: the old specific
            # membership must not keep a main spot if it ever returns.
            robot = eligible.get(entry.robot_id)
            if robot is not None and entry.ladder != LADDER_MEGA and \
                    bool(robot.get('ai_built')) != entry.ai_built:
                entry.division = DIVISION_ACCESS
            summary['deactivated'] += 1

    if changed:
        db.session.commit()
        invalidate_standings_cache()
    else:
        # Nothing to persist: end the read transaction without a
        # write so a guest GET stays read-only (#157).
        db.session.rollback()
    return summary


def try_sync_memberships():
    """Sync if robot-service answers; standings stay readable from the
    stored memberships when it does not."""
    try:
        return sync_memberships()
    except Exception:
        # Robot-service down or a DB error during sync: standings
        # stay readable from stored memberships either way (#157;
        # previously only RobotServiceError was caught and a DB
        # error 500'd the guest-readable standings).
        logger.exception('Public ladder sync skipped')
        db.session.rollback()
        return None


# --- standings ---------------------------------------------------------

def _entries(ladder, active_only=True):
    query = PublicLadderEntry.query.filter_by(ladder=ladder)
    if active_only:
        query = query.filter_by(active=True)
    return query.all()


def member_robot_ids(ladder, exclude_robot_id):
    """All active member robot ids from a ladder (agent battles).

    Membership only: the caller resolves each robot against
    robot-service (active version, private_ladder_allowed opt-out)
    and samples from the eligible ones. Sampling before that
    eligibility filter could return fewer opponents than asked
    for — or none at all — even when eligible members exist
    (seen live 2026-12-07: `--vs-ladder human` found no
    opponents in a 59-robot ladder).
    """
    return [entry.robot_id for entry in _entries(ladder)
            if entry.robot_id != str(exclude_robot_id)]


# Columns standings/scheduler actually read. result_1/result_2 are
# the full BattleResult JSON payloads; loading them for every
# finished battle on every standings read dominated the query cost
# (issue #98). Only robot_details needs them, for one robot.
_LIGHT_COLUMNS = (
    'battle_id', 'robot_1', 'robot_2', 'score_1', 'score_2',
    'ladder_contexts', 'robot_1_version_id', 'robot_2_version_id',
    'created_at', 'finished_at',
)


def _ladder_battle_query(statuses, with_results=False):
    """Public-ladder battles only (ladder_contexts set), light
    columns, current versions only. Private-ladder/legacy and
    stale-version battles never enter the scan: a battle counts
    only when both version ids still match a membership, so
    filtering to the set of current version ids in SQL is exact
    (the per-ladder membership check still runs in Python)."""
    columns = [getattr(BattleResultRecord, name)
               for name in _LIGHT_COLUMNS]
    if with_results:
        columns += [BattleResultRecord.result_1,
                    BattleResultRecord.result_2]
    version_ids = [row[0] for row in db.session.query(
        PublicLadderEntry.version_id).distinct()
        if row[0] is not None]
    return BattleResultRecord.query.options(load_only(*columns)).filter(
        BattleResultRecord.status.in_(statuses),
        BattleResultRecord.ladder_contexts.isnot(None),
        BattleResultRecord.robot_1_version_id.in_(version_ids),
        BattleResultRecord.robot_2_version_id.in_(version_ids))


def _counted_battles(ladder, entries_by_robot, records=None,
                     robot_id=None):
    """Finished battles counting for this ladder with current versions.

    A battle counts only when both sides' version ids still match the
    memberships, so a new version starts with a clean record.
    Same-owner battles never count (see module docstring): this is
    the single filter behind standings/APS, promotion, robot
    details and linked recordings, so historical feeder results
    stop counting everywhere at once. Ownership is the memberships'
    current owner, the same snapshot the scheduler plans from.
    Callers computing several ladders pass one shared records list
    instead of re-querying/re-scanning every finished battle per
    ladder (all_standings, promotion). Without shared records the
    query is bounded in SQL to this ladder's members (and to one
    robot, with result payloads, for robot_details).
    """
    battles = []
    if records is None:
        member_ids = list(entries_by_robot)
        query = _ladder_battle_query(
            ('finished',), with_results=robot_id is not None).filter(
                BattleResultRecord.robot_1.in_(member_ids),
                BattleResultRecord.robot_2.in_(member_ids))
        if robot_id is not None:
            query = query.filter(
                (BattleResultRecord.robot_1 == str(robot_id))
                | (BattleResultRecord.robot_2 == str(robot_id)))
        records = query.all()
    for record in records:
        if ladder not in (record.ladder_contexts or []):
            continue
        entry_1 = entries_by_robot.get(record.robot_1)
        entry_2 = entries_by_robot.get(record.robot_2)
        if entry_1 is None or entry_2 is None:
            continue
        if record.robot_1_version_id != entry_1.version_id or \
                record.robot_2_version_id != entry_2.version_id:
            continue
        if _same_owner(entry_1, entry_2):
            continue
        battles.append(record)
    return battles


def ladder_standings(ladder, records=None, entries=None, config=None):
    # Only the plain read is cached; callers passing shared
    # records/entries (promotion, robot details) compute directly.
    if records is None and entries is None:
        resolved = config or LadderConfig.from_env()
        key = ('ladder', ladder,
               tuple(sorted(resolved.to_dict().items())))
        return _cached_standings(
            key, lambda: _ladder_standings_uncached(
                ladder, config=resolved))
    return _ladder_standings_uncached(
        ladder, records=records, entries=entries, config=config)


def _ladder_standings_uncached(ladder, records=None, entries=None,
                               config=None):
    """Division standings with APS, pairings/battles, provisional flag.

    APS/ranking come from domain.aps: ranking uses coverage-adjusted
    APS, provisional means scored division pairings under half of
    pairings_possible or no scored pairing yet (all battles 0-0,
    e.g. double forfeits — see no_score_battles). Pairings,
    scored/no-score pairings, coverage and the provisional flag
    count only eligible opponents currently in the same division
    (of this ladder), excluding same-owner division mates from
    both the faced count and pairings_possible (they are never
    scheduled or counted, so they must not hold coverage down):
    scored_pairings + no_score_pairings == pairings <=
    pairings_possible and coverage == scored_pairings /
    pairings_possible. Cross-division counted battles (dual
    counting, promotion/relegation history, opponents no longer
    active in the division) still feed APS/battles but cannot
    inflate pairings past the eligible division size; they are
    reported as cross_division_pairings /
    scored_cross_division_pairings, and rows split `battles`
    into `division_battles` + `cross_division_battles` so the
    total lines up with pairings (scheduler cap: 10 battles per
    pairing by default, so 110 across 11 pairings is expected).
    """
    all_entries = (entries if entries is not None
                   else _entries(ladder, active_only=False))
    by_robot = {entry.robot_id: entry for entry in all_entries}
    active = [entry for entry in all_entries if entry.active]
    battles = _counted_battles(ladder, by_robot, records=records)

    division_by_robot = {entry.robot_id: entry.division
                         for entry in active}
    stats = {entry.robot_id: {'battles': 0, 'division_battles': 0,
                              'total_score': 0, 'vs': {},
                              'no_score_battles': 0}
             for entry in active}
    for battle in battles:
        for robot_id, opponent_id, own, opponent in (
            (battle.robot_1, battle.robot_2,
             battle.score_1, battle.score_2),
            (battle.robot_2, battle.robot_1,
             battle.score_2, battle.score_1),
        ):
            if robot_id not in stats:
                continue
            row = stats[robot_id]
            row['battles'] += 1
            if division_by_robot.get(opponent_id) == \
                    division_by_robot[robot_id]:
                row['division_battles'] += 1
            if not (own or 0) and not (opponent or 0):
                # Finished 0-0: a double forfeit (or, vanishingly
                # rarely, a fought shutout both ways). Counted so
                # an all-0-0 robot reads as no-score, not no-battles.
                row['no_score_battles'] += 1
            row['total_score'] += own or 0
            versus = row['vs'].setdefault(opponent_id, [0, 0])
            versus[0] += own or 0
            versus[1] += opponent or 0

    divisions = {}
    for division in DIVISIONS:
        members = [e for e in active if e.division == division]
        rows = []
        for entry in members:
            row = stats[entry.robot_id]
            division_pairings = sum(
                1 for opponent_id in row['vs']
                if division_by_robot.get(opponent_id) == division)
            scored_division_pairings = sum(
                1 for opponent_id, scores in row['vs'].items()
                if division_by_robot.get(opponent_id) == division
                and (scores[0] or 0) + (scores[1] or 0) > 0)
            # Denominator matches what can ever be faced/counted:
            # division mates owned by someone else (or unclaimed).
            possible = sum(
                1 for other in members
                if other.robot_id != entry.robot_id
                and not _same_owner(entry, other))
            rows.append({
                'robot_id': entry.robot_id,
                'robot_name': entry.robot_name,
                'owner_id': entry.owner_id,
                'owner_username': entry.owner_username,
                'author_name': entry.author_name,
                'unclaimed': entry.owner_id is None,
                'ai_built': bool(entry.ai_built),
                'version_id': entry.version_id,
                'version_label': entry.version_label,
                'division': division,
                **aps_module.standing_fields(
                    row['vs'], row['battles'], row['total_score'],
                    possible=possible,
                    pairings=division_pairings,
                    no_score_battles=row['no_score_battles'],
                    scored_division_pairings=(
                        scored_division_pairings),
                    division_battles=row['division_battles']),
            })
        rows.sort(key=aps_module.sort_key)
        # Unscored rows (aps/rank_score null) are unranked: rank
        # is null, not a position. Sort order already puts them
        # last; scored ranks stay 1..N contiguous.
        rank = 0
        for row in rows:
            if row['rank_score'] is None:
                row['rank'] = None
            else:
                rank += 1
                row['rank'] = rank
        divisions[division] = rows

    config = config or LadderConfig.from_env()
    state = _state()
    return {
        'ladder': ladder,
        'name': LADDER_NAMES[ladder],
        'last_promotion_at': _iso(state.last_promotion_at),
        'next_promotion_at': _iso(next_promotion_at(state, config)),
        'divisions': divisions,
    }


def all_standings(config=None):
    config = config or LadderConfig.from_env()
    key = ('all', tuple(sorted(config.to_dict().items())))
    return _cached_standings(
        key, lambda: _all_standings_uncached(config))


def _all_standings_uncached(config):
    config = config or LadderConfig.from_env()
    state = _state()
    # One finished-battles scan shared by all three ladders.
    records = _ladder_battle_query(('finished',)).all()
    return {
        'config': config.to_dict(),
        'last_promotion_at': _iso(state.last_promotion_at),
        'next_promotion_at': _iso(next_promotion_at(state, config)),
        'last_schedule_at': _iso(state.last_schedule_at),
        'ladders': [ladder_standings(ladder, records=records,
                                     config=config)
                    for ladder in LADDERS],
    }


def _result_number(result, *keys):
    for key in keys:
        try:
            return float((result or {}).get(key))
        except (TypeError, ValueError):
            continue
    return 0.0


def _share(own, opponent):
    percent = aps_module.pairing_percent(own, opponent)
    return round(percent, 2) if percent is not None else None


def robot_details(ladder, robot_id):
    """BotDetails-style breakdown for one robot in one public ladder.

    Summary metrics plus one row per opponent, computed from the same
    current-version counted battles as the standings. Survival and
    bullet-damage shares come from the stored BattleResult payloads.
    Returns None when the robot is not an active member of the ladder.
    """
    # Membership check before any battle scan (#157): arbitrary
    # robot ids used to trigger the full standings scan + sync.
    # Entries are loaded once and shared with the standings pass;
    # the per-robot battle query (with result payloads) stays
    # bounded to this robot instead of loading every payload.
    all_entries = _entries(ladder, active_only=False)
    by_robot = {entry.robot_id: entry for entry in all_entries}
    member = by_robot.get(str(robot_id))
    if member is None or not member.active:
        return None
    standings = ladder_standings(ladder, entries=all_entries)
    rows = {}
    for division_rows in standings['divisions'].values():
        for row in division_rows:
            rows[row['robot_id']] = row
    standing = rows.get(str(robot_id))
    if standing is None:
        return None

    battles = _counted_battles(ladder, by_robot, robot_id=robot_id)

    opponents = {}
    latest_battle_at = None
    latest_battle_id = None
    for battle in battles:
        if battle.robot_1 == str(robot_id):
            opponent_id, own_score, opponent_score = (
                battle.robot_2, battle.score_1, battle.score_2)
            own_result, opponent_result = battle.result_1, battle.result_2
        else:
            opponent_id, own_score, opponent_score = (
                battle.robot_1, battle.score_2, battle.score_1)
            own_result, opponent_result = battle.result_2, battle.result_1
        row = opponents.setdefault(opponent_id, {
            'battles': 0, 'own_score': 0, 'opponent_score': 0,
            'own_survival': 0.0, 'opponent_survival': 0.0,
            'own_bullet_damage': 0.0, 'opponent_bullet_damage': 0.0,
            'no_score_battles': 0, 'forfeits': 0,
            'opponent_forfeits': 0, 'forfeit_reasons': set(),
            'heap_exhaustion_battles': 0,
            'latest_battle_at': None, 'latest_battle_id': None,
        })
        row['battles'] += 1
        if not (own_score or 0) and not (opponent_score or 0):
            row['no_score_battles'] += 1
        row['own_score'] += own_score or 0
        row['opponent_score'] += opponent_score or 0
        # Shared-heap exhaustion involvement (F2 /
        # GHSA-569m-fg9g-3mh7), per current robot version
        # (counted battles are version-filtered): either side
        # carrying the heap_exhaustion forfeit reason marks the
        # battle, so a version repeatedly involved in heap
        # deaths is visible even when the loss was charged to
        # the robot behind on score-so-far. Standings stay on
        # light columns (issue #98); this detail view already
        # loads the result payloads.
        if any(isinstance(result, dict)
               and result.get('forfeit_reason') == 'heap_exhaustion'
               for result in (own_result, opponent_result)):
            row['heap_exhaustion_battles'] += 1
        for prefix, result in (('own', own_result),
                               ('opponent', opponent_result)):
            row[f'{prefix}_survival'] += (
                _result_number(result, 'survival')
                + _result_number(result, 'survival_bonus',
                                 'survivalBonus'))
            row[f'{prefix}_bullet_damage'] += _result_number(
                result, 'bullet_damage', 'bulletDamage')
            # Forfeit attribution lives only in the stored result
            # payloads; surface it so a 0-0 pairing explains itself
            # (double forfeit vs attributed forfeit vs fought 0-0)
            # instead of reading as a scoring bug.
            if isinstance(result, dict) and result.get('forfeit'):
                key = ('forfeits' if prefix == 'own'
                       else 'opponent_forfeits')
                row[key] += 1
                reason = result.get('forfeit_reason')
                if isinstance(reason, str) and reason:
                    row['forfeit_reasons'].add(reason)
        finished = battle.finished_at or battle.created_at
        if finished and (row['latest_battle_at'] is None
                         or finished > row['latest_battle_at']):
            row['latest_battle_at'] = finished
            row['latest_battle_id'] = battle.battle_id
        if finished and (latest_battle_at is None
                         or finished > latest_battle_at):
            latest_battle_at = finished
            latest_battle_id = battle.battle_id

    opponent_rows = []
    percents = []
    for opponent_id, row in opponents.items():
        opponent = rows.get(opponent_id, {})
        entry = by_robot.get(opponent_id)
        aps = _share(row['own_score'], row['opponent_score'])
        percent = aps_module.pairing_percent(
            row['own_score'], row['opponent_score'])
        if percent is not None:
            percents.append(percent)
        opponent_rows.append({
            'robot_id': opponent_id,
            'robot_name': opponent.get('robot_name')
                          or (entry.robot_name if entry else None),
            'version_label': opponent.get('version_label')
                             or (entry.version_label if entry else None),
            'owner_username': opponent.get('owner_username')
                              or (entry.owner_username if entry else None),
            'author_name': opponent.get('author_name')
                           or (entry.author_name if entry else None),
            # Lets mixed surfaces (mega) tag AI-built opponents
            # without a second catalog lookup; entry is the
            # membership snapshot for this ladder.
            'ai_built': bool(entry.ai_built) if entry else bool(
                opponent.get('ai_built')),
            'division': opponent.get('division'),
            'aps': aps,
            'survival': _share(row['own_survival'],
                               row['opponent_survival']),
            'bullet_damage': _share(row['own_bullet_damage'],
                                    row['opponent_bullet_damage']),
            'battles': row['battles'],
            'no_score_battles': row['no_score_battles'],
            'forfeits': row['forfeits'],
            'opponent_forfeits': row['opponent_forfeits'],
            'forfeit_reasons': sorted(row['forfeit_reasons']),
            'heap_exhaustion_battles': row['heap_exhaustion_battles'],
            'latest_battle_at': _iso(row['latest_battle_at']),
            'latest_battle_id': row['latest_battle_id'],
            'opponent_aps': opponent.get('aps'),
            'opponent_rank': opponent.get('rank'),
        })
    opponent_rows.sort(key=lambda r: (r['robot_name'] or '').lower())

    def mean_share(key):
        values = [row[key] for row in opponent_rows
                  if row[key] is not None]
        return round(sum(values) / len(values), 2) if values else None

    aps_ci = None
    if len(percents) > 1:
        mean = sum(percents) / len(percents)
        variance = sum((value - mean) ** 2 for value in percents) \
            / (len(percents) - 1)
        aps_ci = round(1.96 * math.sqrt(variance / len(percents)), 2)

    return {
        'ladder': ladder,
        'ladder_name': LADDER_NAMES[ladder],
        'robot': standing,
        'summary': {
            'aps_ci': aps_ci,
            'pwin': round(100.0 * sum(1 for value in percents
                                      if value > 50) / len(percents), 2)
                    if percents else None,
            'survival': mean_share('survival'),
            'bullet_damage': mean_share('bullet_damage'),
            'latest_battle_at': _iso(latest_battle_at),
            'latest_battle_id': latest_battle_id,
            'heap_exhaustion_battles': sum(
                row['heap_exhaustion_battles']
                for row in opponents.values()),
        },
        'opponents': opponent_rows,
    }


def linked_recording_battle_ids(limit=None):
    """Battle ids behind the ladder pages' active Watch links.

    Robot details link the latest counted battle per opponent
    (latest per pairing, per ladder; the summary link is one of
    those). Battle-service retention protects these recordings
    from pruning so a Watch link never points at a purged replay,
    so this mirrors exactly what robot_details can link: finished
    counted battles (current versions both sides) where at least
    one side is still an active member of that ladder — the page
    is only reachable for active members, but it still lists
    opponents who have since left.

    Newest first, so a bounded protection budget keeps the most
    recent links and lets the oldest expire (their links are then
    hidden by the details endpoint). Battles tied on finish time
    for a pairing are all included: robot_details picks one by
    scan order, and protecting only the other would leave the
    actual link purgeable.
    """
    records = _ladder_battle_query(('finished',)).all()
    latest = {}  # (ladder, pairing) -> (finished_at, {battle_id})
    for ladder in LADDERS:
        entries = _entries(ladder, active_only=False)
        by_robot = {entry.robot_id: entry for entry in entries}
        for battle in _counted_battles(
                ladder, by_robot, records=records):
            entry_1 = by_robot[battle.robot_1]
            entry_2 = by_robot[battle.robot_2]
            if not (entry_1.active or entry_2.active):
                continue
            finished = battle.finished_at or battle.created_at
            if not finished:
                continue
            pairing = tuple(sorted((battle.robot_1, battle.robot_2)))
            key = (ladder, pairing)
            current = latest.get(key)
            if current is None or finished > current[0]:
                latest[key] = (finished, {battle.battle_id})
            elif finished == current[0]:
                current[1].add(battle.battle_id)
    by_battle = {}
    for finished, battle_ids in latest.values():
        for battle_id in battle_ids:
            if finished > by_battle.get(battle_id, finished) or \
                    battle_id not in by_battle:
                by_battle[battle_id] = finished
    ordered = sorted(
        by_battle, key=lambda battle_id: (by_battle[battle_id],
                                          battle_id),
        reverse=True)
    if limit is not None:
        ordered = ordered[:max(0, int(limit))]
    return ordered


# --- scheduler ---------------------------------------------------------

def _pairing_counts_by_ladder(memberships):
    """Pending+finished battles per current-version pairing, all
    ladders from one records scan (was: one full scan per ladder
    on every scheduler tick)."""
    counts = {ladder: {} for ladder in LADDERS}
    no_score_seen = {ladder: set() for ladder in LADDERS}
    records = _ladder_battle_query(('pending', 'finished')).all()
    for record in records:
        pairing = tuple(sorted((record.robot_1, record.robot_2)))
        for ladder in set(record.ladder_contexts or []):
            entries_by_robot = memberships.get(ladder)
            if entries_by_robot is None:
                continue
            entry_1 = entries_by_robot.get(record.robot_1)
            entry_2 = entries_by_robot.get(record.robot_2)
            if entry_1 is None or entry_2 is None:
                continue
            if record.robot_1_version_id != entry_1.version_id or \
                    record.robot_2_version_id != entry_2.version_id:
                continue
            if _same_owner(entry_1, entry_2):
                # Never scheduled again and never counted; a
                # leftover same-owner battle must not inflate
                # pairing counts or per-robot scheduler load.
                continue
            # One finished 0-0 battle does not satisfy the pairing:
            # infra double-forfeits (e.g. invalid_recording) would
            # otherwise leave it permanently unscored at low
            # battles-per-pairing. Later no-score battles count, so
            # a pairing that keeps double-forfeiting is bounded.
            if record.status == 'finished' and \
                    not (record.score_1 or record.score_2):
                if pairing not in no_score_seen[ladder]:
                    no_score_seen[ladder].add(pairing)
                    continue
            ladder_counts = counts[ladder]
            ladder_counts[pairing] = ladder_counts.get(pairing, 0) + 1
    return counts


def plan_battles(config, limit):
    """Deterministic schedule plan: missing pairings first, then the
    lowest battle counts, across all ladders/divisions. Within a
    count, the pairing whose least-covered robot (division opponents
    faced / possible) is furthest behind goes first, then the
    division with the lowest mean pairing count. Coverage must
    outrank division load: a robot main in one ladder but access in
    another (Cyanide: human main, mega access) has its human
    pairings covered by no mega-main battle, and mega main's
    marginally lower mean load otherwise starves it behind every
    mega missing pairing, which dual-counts into human. Simulated
    dual counting means a planned human battle also fills the mega
    pairing, so it is not planned again there.

    Division members/pairings/loads are precomputed once and loads
    updated incrementally as battles are planned; the previous
    version re-sorted members and re-summed every pairing count for
    every planned battle (O(limit x pairings) load recomputation
    plus a full battle-records scan per ladder per tick)."""
    memberships = {}
    for ladder in LADDERS:
        entries = _entries(ladder, active_only=False)
        memberships[ladder] = {entry.robot_id: entry for entry in entries}
    counts = _pairing_counts_by_ladder(memberships)
    # Per-robot battle load in each ladder (pending+finished,
    # current versions). Tie-breaking on this spreads missing
    # pairings across the field; the old pairing-tuple tie-break
    # filled pairings row-by-row in robot-id order, so the first
    # robots reached full coverage while the last sat at zero.
    robot_loads = {ladder: {} for ladder in LADDERS}
    for ladder, ladder_counts in counts.items():
        for (id_1, id_2), count in ladder_counts.items():
            loads = robot_loads[ladder]
            loads[id_1] = loads.get(id_1, 0) + count
            loads[id_2] = loads.get(id_2, 0) + count

    # Per (ladder, division): sorted members, their pairings, and
    # the summed pairing counts behind the mean-load tie-break.
    divisions = []
    division_by_key = {}
    for ladder in LADDERS:
        active = [e for e in memberships[ladder].values() if e.active]
        for division_index, division in enumerate(DIVISIONS):
            members = sorted(
                (e for e in active if e.division == division),
                key=lambda e: e.robot_id)
            # Plain ids alongside entries: the scan below runs per
            # planned battle, and SQLAlchemy attribute access on
            # every pairing dominated the profile.
            # Same-owner pairings are never scheduled: feeder
            # robots must not get games against their owner's
            # main robot at all (and they would not count).
            pairings = [(entry_1.robot_id, entry_2.robot_id,
                         entry_1, entry_2)
                        for entry_1, entry_2 in combinations(members, 2)
                        if not _same_owner(entry_1, entry_2)]
            if not pairings:
                continue
            faced = {entry.robot_id: 0 for entry in members}
            # Per-robot denominator: division mates it can ever
            # face, i.e. excluding its owner's other robots.
            opponents_possible = {entry.robot_id: 0
                                  for entry in members}
            for id_1, id_2, _, _ in pairings:
                opponents_possible[id_1] += 1
                opponents_possible[id_2] += 1
                if counts[ladder].get((id_1, id_2), 0) > 0:
                    faced[id_1] += 1
                    faced[id_2] += 1
            data = {
                'ladder': ladder,
                'division': division,
                'division_index': division_index,
                'pairings': pairings,
                'possible': len(pairings),
                'opponents_possible': opponents_possible,
                'faced': faced,
                'load_sum': sum(
                    counts[ladder].get((id_1, id_2), 0)
                    for id_1, id_2, _, _ in pairings),
            }
            divisions.append(data)
            division_by_key[(ladder, division)] = data

    plan = []
    while len(plan) < limit:
        best = None
        for data in divisions:
            ladder = data['ladder']
            load = data['load_sum'] / data['possible']
            for id_1, id_2, entry_1, entry_2 in data['pairings']:
                pairing = (id_1, id_2)
                count = counts[ladder].get(pairing, 0)
                if count >= config.battles_per_pairing:
                    continue
                loads = robot_loads[ladder]
                degree = (loads.get(id_1, 0) + loads.get(id_2, 0),
                          max(loads.get(id_1, 0), loads.get(id_2, 0)))
                # Both robots appear in this pairing, so each
                # has at least one possible opponent.
                coverage = min(
                    data['faced'][id_1]
                    / data['opponents_possible'][id_1],
                    data['faced'][id_2]
                    / data['opponents_possible'][id_2])
                key = (count, coverage, load,
                       data['division_index'], degree, pairing)
                if best is None or key < best[0]:
                    best = (key, ladder, data['division'],
                            entry_1, entry_2)
        if best is None:
            break
        _, ladder, division, entry_1, entry_2 = best
        contexts = battle_contexts(
            ladder, bool(entry_1.ai_built), bool(entry_2.ai_built))
        pairing = tuple(sorted((entry_1.robot_id, entry_2.robot_id)))
        for context in contexts:
            was_missing = counts[context].get(pairing, 0) == 0
            counts[context][pairing] = counts[context].get(pairing, 0) + 1
            for robot_id in pairing:
                loads = robot_loads[context]
                loads[robot_id] = loads.get(robot_id, 0) + 1
            # Keep that ladder's division load in sync when both
            # robots share a division there (divisions can differ
            # per ladder; a cross-division pairing is in no
            # division's load sum).
            context_1 = memberships[context].get(pairing[0])
            context_2 = memberships[context].get(pairing[1])
            if context_1 is not None and context_2 is not None and \
                    context_1.active and context_2.active and \
                    context_1.division == context_2.division:
                data = division_by_key.get(
                    (context, context_1.division))
                if data is not None:
                    data['load_sum'] += 1
                    if was_missing:
                        data['faced'][pairing[0]] += 1
                        data['faced'][pairing[1]] += 1
        plan.append({
            'ladder': ladder,
            'division': division,
            'contexts': contexts,
            'rounds': config.rounds_for(division),
            'entry_1': entry_1,
            'entry_2': entry_2,
        })
    return plan


def schedule_battles(producer, config=None, limit=None, sync=True):
    """Sync memberships, plan, persist pending records, emit
    BattleCreated events. Returns a summary; a producer failure drops
    that battle's pending record instead of leaving a phantom."""
    config = config or LadderConfig.from_env()
    if sync and try_sync_memberships() is None:
        # Memberships may be stale (opt-outs, deletions, new
        # versions unseen): do not schedule from them. Standings
        # stay readable from stored memberships; scheduling is a
        # write and fails closed until robot-service answers.
        return {'scheduled': 0, 'errors': 1, 'battles': [],
                'reason': 'membership sync failed'}
    # Expire stale pending battles: a battle-service restart (e.g.
    # auto-deploy) can lose in-flight battles, leaving records
    # pending forever; with the max-pending cap a few deploys could
    # stall scheduling completely. The expiry must exceed worst
    # case queue+run (see scheduler_pending_expiry_minutes), or
    # legit queued 35-round battles expire before they finish.
    stale_before = _utcnow() - timedelta(
        minutes=config.scheduler_pending_expiry_minutes)
    if limit is None:
        limit = config.scheduler_batch_limit
    limit = max(0, min(int(limit), 1000))
    # Pending-cap check, planning, and the pending-record inserts
    # are one atomic section under the quota anchor: the admin
    # schedule endpoint racing the scheduler loop (or a private
    # start / agent request counting the same pending rows)
    # cannot both pass the cap. Emits follow the reserving
    # commit, outside the lock; a failed emit drops its record.
    with quota_anchor():
        # Expire stale pending battles: a battle-service restart
        # (e.g. auto-deploy) can lose in-flight battles, leaving
        # records pending forever; with the max-pending cap a few
        # deploys could stall scheduling completely. The expiry
        # must exceed worst case queue+run (see
        # scheduler_pending_expiry_minutes), or legit queued
        # 35-round battles expire before they finish.
        # Public-ladder battles only (ladder_contexts set, #155):
        # a private ladder's battles legitimately queue far
        # longer than the public expiry, and expiring their
        # records here failed private ladders whose battles were
        # still queued.
        expired = BattleResultRecord.query.filter(
            BattleResultRecord.status == 'pending',
            BattleResultRecord.ladder_contexts.isnot(None),
            BattleResultRecord.created_at.isnot(None),
            BattleResultRecord.created_at < stale_before).update(
                {'status': 'failed'}, synchronize_session=False)
        if expired:
            logger.info('Expired %s stale pending battles', expired)
        # Keep only a small queue ahead of the battle pool: with
        # the scheduler ticking every minute, topping up to
        # max_pending keeps workers busy back-to-back without
        # flooding Kafka/the executor queue (the overload mode
        # bounded in PR #59). Count public battles only (#155):
        # private/agent pendings are bounded by their own budgets
        # and must not starve public scheduling to zero while
        # their queue drains.
        pending = BattleResultRecord.query.filter(
            BattleResultRecord.status == 'pending',
            BattleResultRecord.ladder_contexts.isnot(None)).count()
        plan = plan_battles(
            config,
            min(limit, max(0, config.scheduler_max_pending - pending)))
        planned = []
        for item in plan:
            entry_1, entry_2 = item['entry_1'], item['entry_2']
            championship_id = uuid5(
                NAMESPACE_URL, f"public-ladder:{item['ladder']}")
            event = BattleEvent.battle_created(
                championship_id=championship_id,
                robot_1=UUID(entry_1.robot_id),
                robot_2=UUID(entry_2.robot_id),
                robot_1_url=entry_1.url,
                robot_2_url=entry_2.url,
                robot_1_name=entry_1.robot_name,
                robot_2_name=entry_2.robot_name,
                rounds=item['rounds'],
                ladder_contexts=item['contexts'],
                robot_1_version_id=entry_1.version_id,
                robot_2_version_id=entry_2.version_id,
                robot_1_jar_sha256=entry_1.jar_sha256,
                robot_2_jar_sha256=entry_2.jar_sha256,
            )
            record = BattleResultRecord(
                battle_id=str(event.battle_id),
                championship_id=str(championship_id),
                robot_1=entry_1.robot_id,
                robot_2=entry_2.robot_id,
                status='pending',
                robot_1_name=entry_1.robot_name,
                robot_2_name=entry_2.robot_name,
                ladder_contexts=item['contexts'],
                robot_1_version_id=entry_1.version_id,
                robot_2_version_id=entry_2.version_id,
                rounds=item['rounds'],
                created_at=_utcnow(),
            )
            db.session.add(record)
            planned.append((event, record, {
                'battle_id': str(event.battle_id),
                'ladder': item['ladder'],
                'division': item['division'],
                'contexts': item['contexts'],
                'rounds': item['rounds'],
                'robot_1': entry_1.robot_id,
                'robot_2': entry_2.robot_id,
            }))
        # Stamp last_schedule_at in the same locked section (and
        # commit) as the reservation: _state() creates the
        # singleton row on first use, so doing it after the emits,
        # outside the anchor, let two concurrent first schedulers
        # both insert id=1 and one died on the unique constraint.
        state = _state()
        state.last_schedule_at = _utcnow()
        db.session.commit()

    scheduled = []
    errors = 0
    for event, record, summary in planned:
        try:
            producer.send(event)
        except Exception:
            logger.exception('Failed to emit public ladder battle')
            db.session.delete(record)
            db.session.commit()
            errors += 1
            continue
        scheduled.append(summary)

    return {'scheduled': len(scheduled), 'errors': errors,
            'battles': scheduled}


# --- promotion / relegation --------------------------------------------

def run_promotion(config=None, force=False, now=None, sync=True):
    """Weekly cycle: top access robots swap with bottom main robots.

    Vacancies in main (below cap) are filled completely in one
    cycle, without relegation; only once main is full does the
    weekly promotion_count swap apply.
    Only access robots with at least one counted battle (APS known)
    can promote. Admin-triggerable with force=True; otherwise runs
    only when the configured interval has elapsed.
    """
    config = config or LadderConfig.from_env()
    now = now or _utcnow()
    if sync and try_sync_memberships() is None:
        # Do not promote/relegate from stale memberships, and do
        # not advance the weekly clock: the next tick retries.
        return {'ran': False, 'reason': 'membership sync failed',
                'changes': []}
    # Standings read, main-cap vacancy math, and the division
    # updates are one atomic section under the quota anchor:
    # an admin-triggered promotion racing the scheduler loop
    # cannot both fill the same vacancies past the main cap.
    with quota_anchor():
        state = _state()
        if not force:
            if state.last_promotion_at is None:
                # First automatic check starts the clock instead of
                # promoting an untested field immediately.
                state.last_promotion_at = now
                db.session.commit()
                invalidate_standings_cache()
                return {'ran': False, 'reason': 'interval not elapsed',
                        'changes': []}
            due = next_promotion_at(state, config)
            if now < due:
                return {'ran': False, 'reason': 'interval not elapsed',
                        'changes': []}

        changes = []
        records = _ladder_battle_query(('finished',)).all()
        for ladder in LADDERS:
            standings = ladder_standings(ladder, records=records)['divisions']
            main_rows = standings[DIVISION_MAIN]
            access_rows = [row for row in standings[DIVISION_ACCESS]
                           if row['aps'] is not None]
            vacancies = config.main_cap - len(main_rows)
            if vacancies > 0:
                promote = access_rows[:vacancies]
                relegate = []
            elif vacancies < 0:
                promote = []
                relegate = main_rows[vacancies:]  # excess over a lowered cap
            else:
                swap = min(config.promotion_count, len(access_rows),
                           len(main_rows))
                promote = access_rows[:swap]
                relegate = main_rows[len(main_rows) - swap:] if swap else []
            for row in promote:
                entry = db.session.get(
                    PublicLadderEntry, (ladder, row['robot_id']))
                entry.division = DIVISION_MAIN
                entry.updated_at = now
                changes.append({'ladder': ladder, 'robot_id': row['robot_id'],
                                'robot_name': row['robot_name'],
                                'from': DIVISION_ACCESS, 'to': DIVISION_MAIN})
            for row in relegate:
                entry = db.session.get(
                    PublicLadderEntry, (ladder, row['robot_id']))
                entry.division = DIVISION_ACCESS
                entry.updated_at = now
                changes.append({'ladder': ladder, 'robot_id': row['robot_id'],
                                'robot_name': row['robot_name'],
                                'from': DIVISION_MAIN, 'to': DIVISION_ACCESS})

        state.last_promotion_at = now
        db.session.commit()
        invalidate_standings_cache()
        return {'ran': True, 'changes': changes}


# --- optional scheduler loop -------------------------------------------

def init_scheduler_loop(app, producer):
    """Start the periodic scheduler when configured (env interval > 0).

    Off by default so tests/imports never spawn threads; compose sets
    PUBLIC_LADDER_SCHEDULER_INTERVAL_SECONDS for the running stack.
    Each tick: promotion if due, then top up missing/low pairings.
    """
    interval = LadderConfig.from_env().scheduler_interval_seconds
    if interval <= 0:
        return None
    # The interval itself is read once (changing it needs a
    # restart); every other knob is re-read per tick below so env
    # changes apply to the scheduler the same way they already
    # applied to API reads (#163).
    owner = uuid4().hex
    was_leader = False

    def loop():
        nonlocal was_leader
        while True:
            started = time.monotonic()
            try:
                with app.app_context():
                    # Exactly one instance ticks (#102): DB leader
                    # lock, renewed each tick, TTL covers a slow tick.
                    from championship_service.infra.leader_lock import (
                        acquire_or_renew)
                    leader = acquire_or_renew(
                        'public-ladder-scheduler', owner,
                        ttl_seconds=max(180, interval * 3))
                    if leader != was_leader:
                        logger.info(
                            'Public ladder scheduler leader=%s', leader)
                    was_leader = leader
                    if leader:
                        config = LadderConfig.from_env()
                        run_promotion(config=config)
                        schedule_battles(producer, config=config)
            except Exception:
                logger.exception('Public ladder scheduler tick failed')
            elapsed = time.monotonic() - started
            # Sleep the remainder of the interval, not a full
            # interval after the tick, so the period does not
            # drift by tick duration (#163).
            remaining = max(0.0, interval - elapsed)
            if elapsed > 5:
                # A tick should be well under a second even at
                # 60 robots / ~800 battles (profiled locally); if
                # prod ever shows this, the tick is the CPU spin.
                logger.info(
                    'Public ladder scheduler tick took %.1fs', elapsed)
            time.sleep(remaining)

    thread = threading.Thread(
        target=loop, name='public-ladder-scheduler', daemon=True)
    thread.start()
    logger.info('Public ladder scheduler every %ss', interval)
    return thread
