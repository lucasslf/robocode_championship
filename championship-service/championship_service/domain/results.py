"""Results read model (app slice 4, issues #2/#10).

Championships remain event-sourced on Kafka; this module is the queryable
projection fed by the same events (ChampionshipCreated/Validated/...,
BattleCreated, BattleFinished). BattleFinished used to be only logged —
now every finished battle is persisted and standings are computed from
the stored results.

Slice 5 (private ladders) filters on visibility/owner/participants and
snapshots the chosen robot versions in `entries`.

Tournaments and public championships were removed 2026-12-04; the
projection now serves private ladders only. Legacy rows (kind/format/
winner columns) are kept untouched for data safety and simply no
longer listed or reachable through the API.
"""

import logging
import os
from datetime import timedelta, timezone
from uuid import NAMESPACE_URL, uuid5

from sqlalchemy import func
from sqlalchemy.exc import IntegrityError

from championship_service.data.events import BattleEvent, ChampionshipEvent
from championship_service.domain import aps as aps_module
from championship_service.domain.common import iso as _iso
from championship_service.domain.common import utcnow as _utcnow
from championship_service.infra.db import db

logger = logging.getLogger(__name__)

VISIBILITY_PUBLIC = 'public'
VISIBILITY_PRIVATE = 'private'

# Internal aggregate kind for private ladders (legacy column value).
KIND_CHAMPIONSHIP = 'championship'

# Agent-requested battles (docs/agentic-cli.md) belong to no
# championship and count for no ladder. They carry this sentinel
# championship_id on BattleCreated; the projection must not invent
# a championship row for it (that row would aggregate every agent
# battle into one fake, guest-readable championship).
AGENT_BATTLE_CHAMPIONSHIP_ID = str(
    uuid5(NAMESPACE_URL, 'agent-battles'))

# Private-ladder battle retry bounds. Only transient infra
# failures before a battle starts are retried (battle-service
# reports those as BattleFailed; a battle that started always
# finishes, by result or forfeit, and is never rerolled). The
# attempt cap is hard-bounded so a misconfigured env cannot turn
# retries into unbounded compute; battle-service enforces the
# same ceiling on the attempt number it accepts.
MAX_BATTLE_ATTEMPTS_CEILING = 10


def _env_int(name, default):
    try:
        return int(os.environ.get(name, default))
    except (TypeError, ValueError):
        return default


def max_battle_attempts():
    """Total attempts per private-ladder battle (1 = no retry)."""
    return max(1, min(MAX_BATTLE_ATTEMPTS_CEILING, _env_int(
        'PRIVATE_LADDER_BATTLE_MAX_ATTEMPTS', 3)))


def battle_retry_backoff_seconds(attempts):
    """Delay before retrying after `attempts` failed attempts:
    exponential from the configured base, capped."""
    base = max(1, _env_int(
        'PRIVATE_LADDER_BATTLE_RETRY_BACKOFF_SECONDS', 60))
    return min(600, base * (2 ** max(0, attempts - 1)))



def _naive_utc(value):
    if value is None:
        return None
    if value.tzinfo is not None:
        return value.astimezone(timezone.utc).replace(tzinfo=None)
    return value



def _int(value):
    """BattleResult numbers may arrive as strings or numbers."""
    try:
        return int(float(value))
    except (TypeError, ValueError):
        return 0


class ChampionshipProjection(db.Model):
    __tablename__ = 'championship_projection'

    id = db.Column(db.String(36), primary_key=True)
    name = db.Column(db.String(255), nullable=True)
    status = db.Column(db.String(32), nullable=False, default='pending')
    robots = db.Column(db.JSON, nullable=True)
    # Slice 5: entry snapshots [{entry_id, robot_id, version_id,
    # robot_name, version_label, ai_built, owner_id, url}], the
    # distinct entry owners (participants), and the finite
    # battles-per-pairing count.
    entries = db.Column(db.JSON, nullable=True)
    participant_owner_ids = db.Column(db.JSON, nullable=True)
    battles_per_pairing = db.Column(
        db.Integer, nullable=False, default=1)
    owner_id = db.Column(db.String(36), nullable=True)
    visibility = db.Column(
        db.String(16), nullable=False, default=VISIBILITY_PUBLIC
    )
    # Legacy tournament columns, kept so existing rows survive;
    # nothing writes kind='tournament'/format/winner anymore.
    kind = db.Column(
        db.String(16), nullable=False, default=KIND_CHAMPIONSHIP)
    format = db.Column(db.String(32), nullable=True)
    winner_entry_id = db.Column(db.String(36), nullable=True)
    winner_robot_name = db.Column(db.String(255), nullable=True)
    winner_version_label = db.Column(db.String(64), nullable=True)
    created_at = db.Column(db.DateTime, nullable=True)
    updated_at = db.Column(db.DateTime, nullable=False, default=_utcnow)

    def to_dict(self):
        return {
            'id': self.id,
            'name': self.name,
            'status': self.status,
            'robots': self.robots or [],
            'entries': self.entries or [],
            'participant_owner_ids': self.participant_owner_ids or [],
            'battles_per_pairing': self.battles_per_pairing or 1,
            'owner_id': self.owner_id,
            'visibility': self.visibility,
            'kind': self.kind or KIND_CHAMPIONSHIP,
            'format': self.format,
            'winner': ({
                'entry_id': self.winner_entry_id,
                'robot_name': self.winner_robot_name,
                'version_label': self.winner_version_label,
            } if self.winner_entry_id else None),
            'created_at': _iso(self.created_at),
            'updated_at': _iso(self.updated_at),
        }


class BattleResultRecord(db.Model):
    __tablename__ = 'battle_result'
    # Issue #98: standings/scheduler filter by status + robot,
    # expiry by status + created_at, private ladders by
    # championship + status. Existing DBs get these from
    # infra.db._add_missing_indexes at startup.
    __table_args__ = (
        db.Index('ix_battle_result_status_robot_1', 'status', 'robot_1'),
        db.Index('ix_battle_result_status_robot_2', 'status', 'robot_2'),
        db.Index('ix_battle_result_status_created', 'status', 'created_at'),
        db.Index('ix_battle_result_champ_status',
                 'championship_id', 'status'),
    )

    battle_id = db.Column(db.String(36), primary_key=True)
    championship_id = db.Column(db.String(36), nullable=False, index=True)
    robot_1 = db.Column(db.String(36), nullable=False)
    robot_2 = db.Column(db.String(36), nullable=False)
    status = db.Column(db.String(16), nullable=False, default='pending')
    robot_1_name = db.Column(db.String(255), nullable=True)
    robot_2_name = db.Column(db.String(255), nullable=True)
    score_1 = db.Column(db.Integer, nullable=True)
    score_2 = db.Column(db.Integer, nullable=True)
    # Full BattleResult payloads as received, for detail views/debugging.
    result_1 = db.Column(db.JSON, nullable=True)
    result_2 = db.Column(db.JSON, nullable=True)
    created_at = db.Column(db.DateTime, nullable=True)
    finished_at = db.Column(db.DateTime, nullable=True)
    # Slice 6 (public ladders): ladders this battle counts for, the
    # exact versions that fought, and its round count. Null for
    # championship/private-ladder battles.
    ladder_contexts = db.Column(db.JSON, nullable=True)
    robot_1_version_id = db.Column(db.String(36), nullable=True)
    robot_2_version_id = db.Column(db.String(36), nullable=True)
    rounds = db.Column(db.Integer, nullable=True)
    # Private-ladder battle retry: attempts emitted so far (1 =
    # the original), the last infra-before-start failure reason,
    # when the next bounded retry is due (status='retrying' with
    # next_retry_at set = scheduled; null = retry emitted and
    # awaiting its result), and when the current attempt was
    # emitted (stale/lost-battle detection). Finished/forfeit
    # battles are never retried, so these only move while the
    # battle has no result.
    attempts = db.Column(
        db.Integer, nullable=False, default=1, server_default='1')
    failure_reason = db.Column(db.String(64), nullable=True)
    next_retry_at = db.Column(db.DateTime, nullable=True)
    last_attempt_at = db.Column(db.DateTime, nullable=True)

    def to_dict(self):
        return {
            'battle_id': self.battle_id,
            'championship_id': self.championship_id,
            'robot_1': self.robot_1,
            'robot_2': self.robot_2,
            'status': self.status,
            'robot_1_name': self.robot_1_name,
            'robot_2_name': self.robot_2_name,
            'score_1': self.score_1,
            'score_2': self.score_2,
            'result_1': self.result_1,
            'result_2': self.result_2,
            'created_at': _iso(self.created_at),
            'finished_at': _iso(self.finished_at),
            'ladder_contexts': self.ladder_contexts,
            'robot_1_version_id': self.robot_1_version_id,
            'robot_2_version_id': self.robot_2_version_id,
            'rounds': self.rounds,
            'attempts': self.attempts or 1,
            'failure_reason': self.failure_reason,
            'next_retry_at': _iso(self.next_retry_at),
            'last_attempt_at': _iso(self.last_attempt_at),
        }


# --- projection writes -------------------------------------------------

# Deleted outranks finished: a janitor-deleted private ladder is
# terminal, so a replayed/late Started or Finished event must not
# resurrect it into listings (finished -> deleted still applies).
_STATUS_RANK = {
    'pending': 0, 'ready': 1, 'invalid': 1,
    # 'failed' is derived, never an event: every battle terminal
    # but at least one exhausted its retries, so the ladder can
    # never finish. Same rank as finished (both terminal);
    # deleted still outranks both.
    'started': 2, 'finished': 3, 'failed': 3, 'deleted': 4,
}

_CHAMPIONSHIP_STATUS = {
    'ChampionshipCreated': 'pending',
    'ChampionshipValidated': 'ready',
    'ChampionshipInvalidated': 'invalid',
    'ChampionshipStarted': 'started',
    'ChampionshipFinished': 'finished',
    'ChampionshipDeleted': 'deleted',
}


def _get_or_create_championship(championship_id):
    projection = db.session.get(ChampionshipProjection, str(championship_id))
    if projection is None:
        projection = ChampionshipProjection(
            id=str(championship_id), status='pending', robots=[]
        )
        db.session.add(projection)
    return projection


def _record_championship_event_once(event: ChampionshipEvent, owner_id=None,
                              visibility=None, entries=None,
                              participant_owner_ids=None,
                              battles_per_pairing=None, kind=None,
                              format=None):
    """Upsert the championship projection from an event. Idempotent."""
    projection = _get_or_create_championship(event.championship_id)
    if event.championship_name:
        projection.name = event.championship_name
    if event.robots:
        projection.robots = [str(robot_id) for robot_id in event.robots]
    status = _CHAMPIONSHIP_STATUS.get(event.event)
    # Status is monotonic: events can be replayed or projected twice
    # (API handler + Kafka listener race on create), and a late
    # Created/Validated must not downgrade ready/started/finished.
    if status and _STATUS_RANK.get(status, 0) >= \
            _STATUS_RANK.get(projection.status, 0):
        projection.status = status
    # Explicit arguments (API create) win; otherwise fall back to the
    # additive event fields so Kafka replay keeps private ladders
    # private with their entries intact.
    entries = entries if entries is not None else getattr(event, 'entries', None)
    if entries:
        projection.entries = entries
        if participant_owner_ids is None:
            participant_owner_ids = sorted({
                entry['owner_id'] for entry in entries
                if isinstance(entry, dict) and entry.get('owner_id')
            })
    if participant_owner_ids is not None:
        projection.participant_owner_ids = participant_owner_ids
    battles = (battles_per_pairing if battles_per_pairing is not None
               else getattr(event, 'battles_per_pairing', None))
    if battles:
        projection.battles_per_pairing = int(battles)
    owner_id = owner_id or getattr(event, 'owner_id', None)
    if owner_id:
        projection.owner_id = str(owner_id)
    visibility = visibility or getattr(event, 'visibility', None)
    if visibility:
        projection.visibility = visibility
    kind = kind or getattr(event, 'kind', None)
    if kind:
        projection.kind = kind
    format = format or getattr(event, 'format', None)
    if format:
        projection.format = format
    if projection.created_at is None:
        projection.created_at = _naive_utc(event.created_at)
    projection.updated_at = _utcnow()
    if event.event == 'ChampionshipDeleted':
        # Pending battles of a deleted ladder will never be
        # emitted (the handler skips a deleted ladder's Started),
        # so fail their records: the global pending cap is freed,
        # while the rows stay as the daily compute-budget charge
        # (start/delete/repeat must not refund it). A battle that
        # was already in flight still flips failed -> finished
        # when its BattleFinished lands.
        BattleResultRecord.query.filter(
            BattleResultRecord.championship_id
            == str(event.championship_id),
            BattleResultRecord.status == 'pending',
        ).update({'status': 'failed'}, synchronize_session=False)
    db.session.commit()
    return projection


def is_private_ladder_battle(championship, record):
    """True only for a battle belonging to a private ladder.

    Public-ladder battles (ladder_contexts set) and agent battles
    (sentinel championship) keep their existing expiry semantics
    and are never retried by the private-ladder retry path.
    """
    return (
        championship is not None
        and record is not None
        and not record.ladder_contexts
        and championship.visibility == VISIBILITY_PRIVATE
        and (championship.kind or KIND_CHAMPIONSHIP) == KIND_CHAMPIONSHIP
        and str(record.championship_id) == str(championship.id)
        and str(record.championship_id) != AGENT_BATTLE_CHAMPIONSHIP_ID
    )


def _record_battle_event_once(event: BattleEvent):
    """Persist BattleCreated (pending) / BattleFinished (result) /
    BattleFailed (infra failure before start; schedule a bounded
    retry for private ladders).

    Idempotent on battle_id: a redelivered BattleFinished updates the
    same row instead of double-counting in the standings.
    """
    record = db.session.get(BattleResultRecord, str(event.battle_id))
    if event.event == 'BattleFailed' and (
            record is None
            or str(record.championship_id) != str(event.championship_id)
            or str(record.robot_1) != str(event.robot_1)
            or str(record.robot_2) != str(event.robot_2)):
        # BattleCreated is always recorded before a private battle
        # is emitted, so a failure for an unknown/mismatched battle
        # has nothing safe to retry. Never invent a record (or a
        # championship) from a failure signal alone.
        logger.warning(
            'Ignoring BattleFailed for unknown battle %s',
            event.battle_id)
        return record
    # Public-ladder battles carry ladder contexts (on the event, or on
    # the pending record the scheduler wrote before emitting). They
    # have no championship; do not project a sentinel championship.
    contexts = getattr(event, 'ladder_contexts', None) or \
        (record.ladder_contexts if record else None)
    championship = None
    if not contexts and \
            str(event.championship_id) != AGENT_BATTLE_CHAMPIONSHIP_ID:
        # Make sure the championship exists in the projection even if
        # its creation event predates this store.
        championship = _get_or_create_championship(event.championship_id)
        if championship.status == 'pending' and \
                event.event == 'BattleFinished':
            championship.status = 'started'

    if record is None:
        record = BattleResultRecord(
            battle_id=str(event.battle_id),
            championship_id=str(event.championship_id),
            robot_1=str(event.robot_1),
            robot_2=str(event.robot_2),
            created_at=_naive_utc(event.created_at),
        )
        db.session.add(record)

    if contexts and not record.ladder_contexts:
        record.ladder_contexts = contexts
    for field in ('robot_1_version_id', 'robot_2_version_id', 'rounds'):
        value = getattr(event, field, None)
        if value is not None and getattr(record, field) is None:
            setattr(record, field, value)
    if event.event == 'BattleCreated':
        if getattr(event, 'robot_1_name', None):
            record.robot_1_name = event.robot_1_name
        if getattr(event, 'robot_2_name', None):
            record.robot_2_name = event.robot_2_name
        attempt = getattr(event, 'attempt', None) or 1
        if record.last_attempt_at is None:
            record.attempts = max(record.attempts or 1, attempt)
            record.last_attempt_at = (
                _naive_utc(event.created_at) or _utcnow())

    if event.event == 'BattleFailed':
        _record_battle_failed(record, championship, event)

    if event.event == 'BattleFinished':
        result_1 = event.battle_result_robot_1 or {}
        result_2 = event.battle_result_robot_2 or {}
        record.status = 'finished'
        record.robot_1_name = result_1.get('robot_name')
        record.robot_2_name = result_2.get('robot_name')
        record.score_1 = _int(result_1.get('score'))
        record.score_2 = _int(result_2.get('score'))
        record.result_1 = result_1
        record.result_2 = result_2
        record.finished_at = _naive_utc(event.created_at) or _utcnow()
        # A result (fought or forfeit) is terminal: no retry is
        # due anymore, whatever an earlier infra failure scheduled.
        # failure_reason/attempts stay as visible history.
        record.next_retry_at = None
        db.session.flush()
        if championship is not None:
            derive_championship_terminal(championship)

    if championship is not None:
        championship.updated_at = _utcnow()
    db.session.commit()
    if event.event == 'BattleFinished':
        # Standings cache (#255): a finish changes APS/pairings.
        # Lazy import: public_ladders imports this module.
        from championship_service.domain import public_ladders
        public_ladders.invalidate_standings_cache()
    return record


def _record_battle_failed(record, championship, event, now=None):
    """Schedule a bounded retry for an infra-before-start failure.

    BattleFailed is only emitted when no robot code ran, so
    retrying cannot reroll a started battle; robot faults and
    unattributable after-start failures arrive as forfeit
    BattleFinished results and never reach here. Guards keep that
    true even under redelivery/reordering: terminal records are
    untouched, a failure from a superseded attempt is stale, and
    a duplicate failure for the current attempt does not push
    the scheduled retry back.
    """
    if not is_private_ladder_battle(championship, record):
        return
    if championship.status in ('deleted', 'finished', 'failed'):
        return
    if record.status not in ('pending', 'retrying'):
        return
    attempt = getattr(event, 'attempt', None) or 1
    if attempt < (record.attempts or 1):
        return
    if record.status == 'retrying' and record.next_retry_at is not None \
            and attempt == (record.attempts or 1):
        return
    now = now or _utcnow()
    record.attempts = max(record.attempts or 1, attempt)
    record.failure_reason = (
        getattr(event, 'failure_reason', None) or 'infra_before_start')
    if record.attempts >= max_battle_attempts():
        record.status = 'failed'
        record.next_retry_at = None
        db.session.flush()
        derive_championship_terminal(championship)
        logger.info(
            'Private-ladder battle %s failed after %d attempt(s): %s',
            record.battle_id, record.attempts, record.failure_reason)
    else:
        record.status = 'retrying'
        record.next_retry_at = now + timedelta(
            seconds=battle_retry_backoff_seconds(record.attempts))
        logger.info(
            'Private-ladder battle %s attempt %d failed (%s); '
            'retry due at %s',
            record.battle_id, record.attempts, record.failure_reason,
            record.next_retry_at)


def derive_championship_terminal(championship):
    """Round-robin terminal state (finite private ladders, slice 5).

    Finished once every pairing has finished its
    battles_per_pairing battles. Failed once every expected battle
    is terminal (finished or retry-exhausted) but some pairing
    never completed, so the ladder cannot hang in 'started'
    forever. A late BattleFinished can still move failed ->
    finished; deleted is never overridden.
    """
    entries = championship.entries or []
    entry_ids = [entry['entry_id'] for entry in entries
                 if isinstance(entry, dict) and entry.get('entry_id')]
    robots = entry_ids or championship.robots or []
    if len(robots) < 2 or championship.status in ('finished', 'deleted'):
        return
    expected_pairings = len(robots) * (len(robots) - 1) // 2
    per_pairing = championship.battles_per_pairing or 1
    battles = (
        BattleResultRecord.query
        .filter_by(championship_id=championship.id)
        .all()
    )
    counts = {}
    failed = 0
    terminal = 0
    for battle in battles:
        if battle.status == 'finished':
            terminal += 1
            pairing = frozenset((battle.robot_1, battle.robot_2))
            counts[pairing] = counts.get(pairing, 0) + 1
        elif battle.status == 'failed':
            terminal += 1
            failed += 1
    complete = sum(1 for count in counts.values() if count >= per_pairing)
    if complete >= expected_pairings:
        championship.status = 'finished'
    elif failed and terminal >= expected_pairings * per_pairing:
        championship.status = 'failed'


def record_event(event):
    """Entry point for the Kafka listener; never raises into it.

    Returns the projected record (or None on failure) so the
    ChampionshipStarted handler can tell an already-finished battle
    from a pending one and skip re-emitting it on replay (#150).
    """
    try:
        if isinstance(event, BattleEvent):
            return record_battle_event(event)
        elif isinstance(event, ChampionshipEvent):
            return record_championship_event(event)
    except Exception:
        db.session.rollback()
        logger.exception('Failed to record %s in results store', event)
    return None


# --- battle progress health ---------------------------------------------

def battle_progress_snapshot(now=None):
    """Pending depth / oldest pending / last finish, for /health.

    A runner/Kafka stall (e.g. phantom pendings after a deploy
    recreated battle-runner) shows up as pending battles aging
    while finishes stop. Stall = oldest pending at/past the
    threshold with no finish in the same window, or a single
    battle pending past 4x the threshold even while others finish
    (lost battle). Threshold env-tunable; a deep but draining
    queue (private ladder) is not a stall.
    """
    now = now or _utcnow()
    threshold = max(1, _env_int('BATTLE_PROGRESS_STALL_MINUTES', 15))
    # 'retrying' with a due time is scheduled, not lost; retrying
    # with no due time awaits a result like pending.
    awaiting = BattleResultRecord.query.filter(
        db.or_(
            BattleResultRecord.status == 'pending',
            db.and_(BattleResultRecord.status == 'retrying',
                    BattleResultRecord.next_retry_at.is_(None)),
        ))
    pending = awaiting.count()
    oldest = awaiting.with_entities(func.min(func.coalesce(
        BattleResultRecord.last_attempt_at,
        BattleResultRecord.created_at))).scalar()
    last_finished = BattleResultRecord.query.filter(
        BattleResultRecord.status == 'finished').with_entities(
            func.max(BattleResultRecord.finished_at)).scalar()
    oldest_age = ((now - oldest).total_seconds() / 60.0
                  if oldest is not None else None)
    finish_age = ((now - last_finished).total_seconds() / 60.0
                  if last_finished is not None else None)
    stall = bool(
        pending and oldest_age is not None
        and oldest_age >= threshold
        and (finish_age is None or finish_age >= threshold
             or oldest_age >= 4 * threshold))
    return {
        'status': 'stall' if stall else 'ok',
        'pending': pending,
        'oldest_pending_at': _iso(oldest),
        'oldest_pending_minutes': (
            round(oldest_age, 1) if oldest_age is not None else None),
        'last_finished_at': _iso(last_finished),
        'last_finished_minutes_ago': (
            round(finish_age, 1) if finish_age is not None else None),
        'stall_threshold_minutes': threshold,
    }


# --- queries -----------------------------------------------------------


def list_all_championships(include_deleted=False):
    """Admin janitor list: private ladders, newest activity first.
    Deleted rows only on request. Legacy public-championship and
    tournament rows are excluded (feature removed 2026-12-04)."""
    query = ChampionshipProjection.query.filter(
        ChampionshipProjection.visibility == VISIBILITY_PRIVATE,
        ChampionshipProjection.kind == KIND_CHAMPIONSHIP,
    )
    if not include_deleted:
        query = query.filter(ChampionshipProjection.status != 'deleted')
    query = query.order_by(ChampionshipProjection.updated_at.desc())
    return [projection.to_dict() for projection in query.all()]


def list_championships_for_user(user_id):
    """Private ladders the user created or participates in,
    newest first."""
    query = ChampionshipProjection.query.filter(
        ChampionshipProjection.status != 'deleted',
        ChampionshipProjection.visibility == VISIBILITY_PRIVATE,
        ChampionshipProjection.kind == KIND_CHAMPIONSHIP,
    ).order_by(ChampionshipProjection.updated_at.desc())
    mine = []
    for projection in query.all():
        participants = projection.participant_owner_ids or []
        if projection.owner_id == str(user_id) or \
                str(user_id) in participants:
            mine.append(projection.to_dict())
    return mine


def get_championship(championship_id):
    projection = db.session.get(ChampionshipProjection, str(championship_id))
    return projection.to_dict() if projection else None


def get_battle_result(battle_id):
    record = db.session.get(BattleResultRecord, str(battle_id))
    return record.to_dict() if record else None


def championship_battles(championship_id):
    records = (
        BattleResultRecord.query
        .filter_by(championship_id=str(championship_id))
        .order_by(BattleResultRecord.created_at, BattleResultRecord.battle_id)
        .all()
    )
    return records


def entry_ai_built_by_id(championship):
    """Entry/robot id -> ai_built snapshot, for tagging mixed
    private-ladder surfaces. Entries created before the snapshot
    existed are absent (unknown), never assumed human-built."""
    flags = {}
    for entry in (championship or {}).get('entries') or []:
        if not isinstance(entry, dict) or 'ai_built' not in entry:
            continue
        flag = bool(entry['ai_built'])
        for key in ('entry_id', 'robot_id'):
            if entry.get(key):
                flags[str(entry[key])] = flag
    return flags


def compute_standings(championship, battles):
    """APS standings: per opponent, percent score averaged over opponents.

    APS/ranking come from domain.aps (shared with public ladders):
    coverage-adjusted ranking, 0-0 pairings excluded, robots with
    no defined pairing get aps=None and rank last.
    """
    names = {}
    per_robot = {}

    def entry(robot_id):
        return per_robot.setdefault(robot_id, {
            'robot_id': robot_id,
            'battles': 0,
            'no_score_battles': 0,
            'total_score': 0,
            'vs': {},  # opponent_id -> [own_score, opponent_score]
        })

    entry_meta = {}
    for item in (championship or {}).get('entries') or []:
        if isinstance(item, dict) and item.get('entry_id'):
            entry_meta[str(item['entry_id'])] = item
            entry(str(item['entry_id']))
    if not entry_meta:
        for robot_id in (championship or {}).get('robots') or []:
            entry(str(robot_id))

    for battle in battles:
        if battle.status != 'finished':
            continue
        if battle.robot_1_name:
            names[battle.robot_1] = battle.robot_1_name
        if battle.robot_2_name:
            names[battle.robot_2] = battle.robot_2_name
        for robot_id, opponent_id, own, opponent in (
            (battle.robot_1, battle.robot_2, battle.score_1, battle.score_2),
            (battle.robot_2, battle.robot_1, battle.score_2, battle.score_1),
        ):
            row = entry(robot_id)
            row['battles'] += 1
            if not (own or 0) and not (opponent or 0):
                row['no_score_battles'] += 1
            row['total_score'] += own or 0
            versus = row['vs'].setdefault(opponent_id, [0, 0])
            versus[0] += own or 0
            versus[1] += opponent or 0

    standings = []
    for row in per_robot.values():
        meta = entry_meta.get(row['robot_id'], {})
        standings.append({
            'robot_id': row['robot_id'],
            'entry_id': row['robot_id'],
            'source_robot_id': meta.get('robot_id'),
            'version_id': meta.get('version_id'),
            'version_label': meta.get('version_label'),
            'ai_built': (bool(meta['ai_built'])
                         if 'ai_built' in meta else None),
            'owner_id': meta.get('owner_id'),
            'robot_name': names.get(row['robot_id']) or meta.get('robot_name'),
            **aps_module.standing_fields(
                row['vs'], row['battles'], row['total_score'],
                possible=len(per_robot) - 1,
                no_score_battles=row['no_score_battles']),
        })

    standings.sort(key=aps_module.sort_key)
    # Unscored rows (aps/rank_score null) are unranked: rank is
    # null, not a position (see public_ladders.ladder_standings).
    rank = 0
    for row in standings:
        if row['rank_score'] is None:
            row['rank'] = None
        else:
            rank += 1
            row['rank'] = rank
    return standings


def championship_results(championship_id):
    """Championship + battles + standings, or None if unknown."""
    championship = get_championship(championship_id)
    battles = championship_battles(championship_id)
    if championship is None and not battles:
        return None
    if championship is None:
        championship = {
            'id': str(championship_id),
            'name': None,
            'status': 'started',
            'robots': [],
            'entries': [],
            'participant_owner_ids': [],
            'battles_per_pairing': 1,
            'owner_id': None,
            'visibility': VISIBILITY_PUBLIC,
            'kind': KIND_CHAMPIONSHIP,
            'format': None,
            'winner': None,
            'created_at': None,
            'updated_at': None,
        }
    standings = compute_standings(championship, battles)
    ai_flags = entry_ai_built_by_id(championship)
    battle_rows = []
    for battle in battles:
        row = battle.to_dict()
        # Battle rows tag AI-built robots on mixed surfaces;
        # None = no entry snapshot (older ladder), not human.
        row['robot_1_ai_built'] = ai_flags.get(str(battle.robot_1))
        row['robot_2_ai_built'] = ai_flags.get(str(battle.robot_2))
        battle_rows.append(row)
    return {
        'championship': championship,
        'battles': battle_rows,
        'standings': standings,
    }


def _with_insert_race_retry(fn, *args, **kwargs):
    """Run a projection write; on a concurrent-insert UNIQUE clash,
    roll back and retry once against the row the other writer made.

    The API create handler projects immediately while the Kafka
    listener projects the same event; whichever commits second used
    to 400 the create request (the recurring smoke-test flake).
    """
    try:
        return fn(*args, **kwargs)
    except IntegrityError:
        db.session.rollback()
        return fn(*args, **kwargs)


def record_championship_event(event, **kwargs):
    return _with_insert_race_retry(
        _record_championship_event_once, event, **kwargs)


def record_battle_event(event):
    return _with_insert_race_retry(_record_battle_event_once, event)
