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
"""

import logging
import math
import os
import threading
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from itertools import combinations
from uuid import UUID, uuid5, NAMESPACE_URL

from sqlalchemy.orm import load_only

from championship_service.data.events import BattleEvent
from championship_service.domain import aps as aps_module
from championship_service.domain.results import BattleResultRecord
from championship_service.infra import robot_client
from championship_service.infra.db import db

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


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


def _iso(value):
    return value.isoformat() + 'Z' if value else None


def _env_int(name, default, minimum=1):
    try:
        return max(minimum, int(os.environ.get(name, default)))
    except (TypeError, ValueError):
        return default


@dataclass(frozen=True)
class LadderConfig:
    main_cap: int = 50
    promotion_count: int = 5
    promotion_interval_days: int = 7
    access_rounds: int = 10
    main_rounds: int = 35
    battles_per_pairing: int = 10
    scheduler_batch_limit: int = 100
    scheduler_max_pending: int = 8
    # Worst case queue+run: max_pending 8 battles, pool 2, a
    # 35-round main battle ~6min => the last queued battle starts
    # after ~18min and finishes ~24min after creation (deadline
    # cap 875s if it runs to the limit). 30min expiry churned
    # legit queued battles into 'failed'; 60 leaves real headroom
    # while still freeing the cap after a lost-battle deploy.
    scheduler_pending_expiry_minutes: int = 60
    scheduler_interval_seconds: int = 0

    @classmethod
    def from_env(cls):
        return cls(
            main_cap=_env_int('PUBLIC_LADDER_MAIN_CAP', 50),
            promotion_count=_env_int('PUBLIC_LADDER_PROMOTION_COUNT', 5),
            promotion_interval_days=_env_int(
                'PUBLIC_LADDER_PROMOTION_INTERVAL_DAYS', 7),
            access_rounds=_env_int('PUBLIC_LADDER_ACCESS_ROUNDS', 10),
            main_rounds=_env_int('PUBLIC_LADDER_MAIN_ROUNDS', 35),
            battles_per_pairing=_env_int(
                'PUBLIC_LADDER_BATTLES_PER_PAIRING', 10),
            scheduler_batch_limit=_env_int(
                'PUBLIC_LADDER_SCHEDULER_BATCH_LIMIT', 100),
            scheduler_max_pending=_env_int(
                'PUBLIC_LADDER_SCHEDULER_MAX_PENDING', 8),
            scheduler_pending_expiry_minutes=_env_int(
                'PUBLIC_LADDER_SCHEDULER_PENDING_EXPIRY_MINUTES', 60),
            scheduler_interval_seconds=_env_int(
                'PUBLIC_LADDER_SCHEDULER_INTERVAL_SECONDS', 0, minimum=0),
        )

    def rounds_for(self, division):
        return self.main_rounds if division == DIVISION_MAIN \
            else self.access_rounds

    def to_dict(self):
        return {
            'main_cap': self.main_cap,
            'promotion_count': self.promotion_count,
            'promotion_interval_days': self.promotion_interval_days,
            'access_rounds': self.access_rounds,
            'main_rounds': self.main_rounds,
            'battles_per_pairing': self.battles_per_pairing,
            'scheduler_batch_limit': self.scheduler_batch_limit,
            'scheduler_max_pending': self.scheduler_max_pending,
            'scheduler_pending_expiry_minutes':
                self.scheduler_pending_expiry_minutes,
            'scheduler_interval_seconds': self.scheduler_interval_seconds,
        }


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


def ladders_for_robot(ai_built):
    return (LADDER_AI if ai_built else LADDER_HUMAN, LADDER_MEGA)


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
            elif entry.version_id != str(version['id']):
                # New version: vacate the main spot, requalify from
                # access. Old-version battles stop counting because
                # standings/scheduler match on version ids.
                entry.division = DIVISION_ACCESS
                entry.version_since = now
                summary['requalified'] += 1
            entry.active = True
            entry.ai_built = ai_built
            entry.owner_id = robot.get('owner_id')
            entry.owner_username = robot.get('owner_username')
            entry.robot_name = robot.get('name')
            entry.version_id = str(version['id'])
            entry.version_label = version.get('version_label')
            entry.url = version.get('url')
            entry.jar_sha256 = version.get('jar_sha256')
            entry.updated_at = now

    for entry in entries:
        if (entry.ladder, entry.robot_id) not in wanted and entry.active:
            entry.active = False
            entry.updated_at = now
            # An ai_built correction moves pipelines: the old specific
            # membership must not keep a main spot if it ever returns.
            robot = eligible.get(entry.robot_id)
            if robot is not None and entry.ladder != LADDER_MEGA and \
                    bool(robot.get('ai_built')) != entry.ai_built:
                entry.division = DIVISION_ACCESS
            summary['deactivated'] += 1

    db.session.commit()
    return summary


def try_sync_memberships():
    """Sync if robot-service answers; standings stay readable from the
    stored memberships when it does not."""
    try:
        return sync_memberships()
    except robot_client.RobotServiceError:
        logger.warning('Public ladder sync skipped: robot-service down')
        db.session.rollback()
        return None


# --- standings ---------------------------------------------------------

def _entries(ladder, active_only=True):
    query = PublicLadderEntry.query.filter_by(ladder=ladder)
    if active_only:
        query = query.filter_by(active=True)
    return query.all()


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
        battles.append(record)
    return battles


def ladder_standings(ladder, records=None):
    """Division standings with APS, pairings/battles, provisional flag.

    APS/ranking come from domain.aps: ranking uses coverage-adjusted
    APS, provisional means under half the division faced.
    """
    all_entries = _entries(ladder, active_only=False)
    by_robot = {entry.robot_id: entry for entry in all_entries}
    active = [entry for entry in all_entries if entry.active]
    battles = _counted_battles(ladder, by_robot, records=records)

    stats = {entry.robot_id: {'battles': 0, 'total_score': 0, 'vs': {}}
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
            rows.append({
                'robot_id': entry.robot_id,
                'robot_name': entry.robot_name,
                'owner_id': entry.owner_id,
                'owner_username': entry.owner_username,
                'ai_built': bool(entry.ai_built),
                'version_id': entry.version_id,
                'version_label': entry.version_label,
                'division': division,
                **aps_module.standing_fields(
                    row['vs'], row['battles'], row['total_score'],
                    possible=len(members) - 1),
            })
        rows.sort(key=aps_module.sort_key)
        for index, row in enumerate(rows, start=1):
            row['rank'] = index
        divisions[division] = rows

    return {
        'ladder': ladder,
        'name': LADDER_NAMES[ladder],
        'divisions': divisions,
    }


def all_standings(config=None):
    config = config or LadderConfig.from_env()
    state = _state()
    # One finished-battles scan shared by all three ladders.
    records = _ladder_battle_query(('finished',)).all()
    return {
        'config': config.to_dict(),
        'last_promotion_at': _iso(state.last_promotion_at),
        'last_schedule_at': _iso(state.last_schedule_at),
        'ladders': [ladder_standings(ladder, records=records)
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
    standings = ladder_standings(ladder)
    rows = {}
    for division_rows in standings['divisions'].values():
        for row in division_rows:
            rows[row['robot_id']] = row
    standing = rows.get(str(robot_id))
    if standing is None:
        return None

    all_entries = _entries(ladder, active_only=False)
    by_robot = {entry.robot_id: entry for entry in all_entries}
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
            'latest_battle_at': None, 'latest_battle_id': None,
        })
        row['battles'] += 1
        row['own_score'] += own_score or 0
        row['opponent_score'] += opponent_score or 0
        for prefix, result in (('own', own_result),
                               ('opponent', opponent_result)):
            row[f'{prefix}_survival'] += (
                _result_number(result, 'survival')
                + _result_number(result, 'survival_bonus',
                                 'survivalBonus'))
            row[f'{prefix}_bullet_damage'] += _result_number(
                result, 'bullet_damage', 'bulletDamage')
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
            'division': opponent.get('division'),
            'aps': aps,
            'survival': _share(row['own_survival'],
                               row['opponent_survival']),
            'bullet_damage': _share(row['own_bullet_damage'],
                                    row['opponent_bullet_damage']),
            'battles': row['battles'],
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
        },
        'opponents': opponent_rows,
    }


# --- scheduler ---------------------------------------------------------

def _pairing_counts_by_ladder(memberships):
    """Pending+finished battles per current-version pairing, all
    ladders from one records scan (was: one full scan per ladder
    on every scheduler tick)."""
    counts = {ladder: {} for ladder in LADDERS}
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
            ladder_counts = counts[ladder]
            ladder_counts[pairing] = ladder_counts.get(pairing, 0) + 1
    return counts


def plan_battles(config, limit):
    """Deterministic schedule plan: missing pairings first, then the
    lowest battle counts, across all ladders/divisions. Ties break
    toward the division with the lowest mean pairing count, so a
    small/new ladder (e.g. AI with two robots) is not starved behind
    every missing pairing of a large ladder. Simulated dual counting
    means a planned human battle also fills the mega pairing, so it
    is not planned again there.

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
            pairings = [(entry_1.robot_id, entry_2.robot_id,
                         entry_1, entry_2)
                        for entry_1, entry_2 in combinations(members, 2)]
            if not pairings:
                continue
            data = {
                'ladder': ladder,
                'division': division,
                'division_index': division_index,
                'pairings': pairings,
                'possible': len(pairings),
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
                key = (count, load, data['division_index'], pairing)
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
            counts[context][pairing] = counts[context].get(pairing, 0) + 1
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
    if sync:
        try_sync_memberships()
    # Expire stale pending battles: a battle-service restart (e.g.
    # auto-deploy) can lose in-flight battles, leaving records
    # pending forever; with the max-pending cap a few deploys could
    # stall scheduling completely. The expiry must exceed worst
    # case queue+run (see scheduler_pending_expiry_minutes), or
    # legit queued 35-round battles expire before they finish.
    stale_before = _utcnow() - timedelta(
        minutes=config.scheduler_pending_expiry_minutes)
    expired = BattleResultRecord.query.filter(
        BattleResultRecord.status == 'pending',
        BattleResultRecord.created_at.isnot(None),
        BattleResultRecord.created_at < stale_before).update(
            {'status': 'failed'}, synchronize_session=False)
    if expired:
        db.session.commit()
        logger.info('Expired %s stale pending battles', expired)
    if limit is None:
        limit = config.scheduler_batch_limit
    limit = max(0, min(int(limit), 1000))
    # Keep only a small queue ahead of the battle pool: with the
    # scheduler ticking every minute, topping up to max_pending
    # keeps workers busy back-to-back without flooding Kafka/the
    # executor queue (the overload mode bounded in PR #59).
    pending = BattleResultRecord.query.filter_by(
        status='pending').count()
    limit = min(limit, max(0, config.scheduler_max_pending - pending))
    plan = plan_battles(config, limit)

    scheduled = []
    errors = 0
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
        db.session.commit()
        try:
            producer.send(event)
        except Exception:
            logger.exception('Failed to emit public ladder battle')
            db.session.delete(record)
            db.session.commit()
            errors += 1
            continue
        scheduled.append({
            'battle_id': str(event.battle_id),
            'ladder': item['ladder'],
            'division': item['division'],
            'contexts': item['contexts'],
            'rounds': item['rounds'],
            'robot_1': entry_1.robot_id,
            'robot_2': entry_2.robot_id,
        })

    state = _state()
    state.last_schedule_at = _utcnow()
    db.session.commit()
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
    if sync:
        try_sync_memberships()
    state = _state()
    if not force:
        if state.last_promotion_at is None:
            # First automatic check starts the clock instead of
            # promoting an untested field immediately.
            state.last_promotion_at = now
            db.session.commit()
            return {'ran': False, 'reason': 'interval not elapsed',
                    'changes': []}
        due = state.last_promotion_at + timedelta(
            days=config.promotion_interval_days)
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
    return {'ran': True, 'changes': changes}


# --- optional scheduler loop -------------------------------------------

def init_scheduler_loop(app, producer):
    """Start the periodic scheduler when configured (env interval > 0).

    Off by default so tests/imports never spawn threads; compose sets
    PUBLIC_LADDER_SCHEDULER_INTERVAL_SECONDS for the running stack.
    Each tick: promotion if due, then top up missing/low pairings.
    """
    config = LadderConfig.from_env()
    interval = config.scheduler_interval_seconds
    if interval <= 0:
        return None

    def loop():
        while True:
            started = time.monotonic()
            try:
                with app.app_context():
                    run_promotion(config=config)
                    schedule_battles(producer, config=config)
            except Exception:
                logger.exception('Public ladder scheduler tick failed')
            elapsed = time.monotonic() - started
            if elapsed > 5:
                # A tick should be well under a second even at
                # 60 robots / ~800 battles (profiled locally); if
                # prod ever shows this, the tick is the CPU spin.
                logger.info(
                    'Public ladder scheduler tick took %.1fs', elapsed)
            time.sleep(interval)

    thread = threading.Thread(
        target=loop, name='public-ladder-scheduler', daemon=True)
    thread.start()
    logger.info('Public ladder scheduler every %ss', interval)
    return thread
