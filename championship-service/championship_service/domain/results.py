"""Results read model (app slice 4, issues #2/#10).

Championships remain event-sourced on Kafka; this module is the queryable
projection fed by the same events (ChampionshipCreated/Validated/...,
BattleCreated, BattleFinished). BattleFinished used to be only logged —
now every finished battle is persisted and standings are computed from
the stored results.

Slice 5 (private ladders) filters on visibility/owner/participants and
snapshots the chosen robot versions in `entries`.

Slice 7 (tournaments) reuses this projection: a tournament is a
championship row with kind='tournament' and format='round_robin'
(extensible; playoff bracket later). The winner is declared from the
final standings when the last pairing battle finishes.
"""

import logging
from datetime import datetime, timezone

from sqlalchemy.exc import IntegrityError

from championship_service.data.events import BattleEvent, ChampionshipEvent
from championship_service.infra.db import db

logger = logging.getLogger(__name__)

VISIBILITY_PUBLIC = 'public'
VISIBILITY_PRIVATE = 'private'

KIND_CHAMPIONSHIP = 'championship'
KIND_TOURNAMENT = 'tournament'
FORMAT_ROUND_ROBIN = 'round_robin'


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


def _naive_utc(value):
    if value is None:
        return None
    if value.tzinfo is not None:
        return value.astimezone(timezone.utc).replace(tzinfo=None)
    return value


def _iso(value):
    return value.isoformat() + 'Z' if value else None


def _int(value):
    """BattleResult numbers arrive as strings in the Kafka payload."""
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
    # robot_name, version_label, owner_id, url}], the distinct entry
    # owners (participants), and the finite battles-per-pairing count.
    entries = db.Column(db.JSON, nullable=True)
    participant_owner_ids = db.Column(db.JSON, nullable=True)
    battles_per_pairing = db.Column(
        db.Integer, nullable=False, default=1)
    owner_id = db.Column(db.String(36), nullable=True)
    visibility = db.Column(
        db.String(16), nullable=False, default=VISIBILITY_PUBLIC
    )
    # Slice 7: tournaments are championships with kind/format; the
    # winner snapshot is written when the tournament finishes.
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
        }


# --- projection writes -------------------------------------------------

_STATUS_RANK = {
    'pending': 0, 'ready': 1, 'invalid': 1,
    'started': 2, 'finished': 3, 'deleted': 3,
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
    db.session.commit()
    return projection


def _record_battle_event_once(event: BattleEvent):
    """Persist BattleCreated (pending) / BattleFinished (result).

    Idempotent on battle_id: a redelivered BattleFinished updates the
    same row instead of double-counting in the standings.
    """
    record = db.session.get(BattleResultRecord, str(event.battle_id))
    # Public-ladder battles carry ladder contexts (on the event, or on
    # the pending record the scheduler wrote before emitting). They
    # have no championship; do not project a sentinel championship.
    contexts = getattr(event, 'ladder_contexts', None) or \
        (record.ladder_contexts if record else None)
    championship = None
    if not contexts:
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
        db.session.flush()
        if championship is not None:
            _maybe_finish_championship(championship)

    if championship is not None:
        championship.updated_at = _utcnow()
    db.session.commit()
    return record


def _maybe_finish_championship(championship):
    """Round-robin: finished once every pairing has finished its
    battles_per_pairing battles (finite private ladders, slice 5)."""
    entries = championship.entries or []
    entry_ids = [entry['entry_id'] for entry in entries
                 if isinstance(entry, dict) and entry.get('entry_id')]
    robots = entry_ids or championship.robots or []
    if len(robots) < 2 or championship.status in ('finished', 'deleted'):
        return
    expected_pairings = len(robots) * (len(robots) - 1) // 2
    per_pairing = championship.battles_per_pairing or 1
    finished = (
        BattleResultRecord.query
        .filter_by(championship_id=championship.id, status='finished')
        .all()
    )
    counts = {}
    for battle in finished:
        pairing = frozenset((battle.robot_1, battle.robot_2))
        counts[pairing] = counts.get(pairing, 0) + 1
    complete = sum(1 for count in counts.values() if count >= per_pairing)
    if complete >= expected_pairings:
        championship.status = 'finished'
        if (championship.kind or KIND_CHAMPIONSHIP) == KIND_TOURNAMENT:
            _declare_winner(championship, finished)


def _declare_winner(championship, finished_battles):
    standings = compute_standings(championship.to_dict(), finished_battles)
    if not standings:
        return
    winner = standings[0]
    championship.winner_entry_id = winner['entry_id']
    championship.winner_robot_name = winner['robot_name']
    championship.winner_version_label = winner['version_label']


def record_event(event):
    """Entry point for the Kafka listener; never raises into it."""
    try:
        if isinstance(event, BattleEvent):
            record_battle_event(event)
        elif isinstance(event, ChampionshipEvent):
            record_championship_event(event)
    except Exception:
        db.session.rollback()
        logger.exception('Failed to record %s in results store', event)


# --- queries -----------------------------------------------------------

def list_championships(visibility=VISIBILITY_PUBLIC, kind=None):
    query = ChampionshipProjection.query.filter(
        ChampionshipProjection.visibility == visibility,
        ChampionshipProjection.status != 'deleted',
    )
    if kind:
        query = query.filter(ChampionshipProjection.kind == kind)
    query = query.order_by(ChampionshipProjection.updated_at.desc())
    return [projection.to_dict() for projection in query.all()]


def list_all_championships(kind=None, include_deleted=False):
    """Admin janitor list (slice 8): every visibility and kind,
    newest activity first. Deleted rows only on request."""
    query = ChampionshipProjection.query
    if not include_deleted:
        query = query.filter(ChampionshipProjection.status != 'deleted')
    if kind:
        query = query.filter(ChampionshipProjection.kind == kind)
    query = query.order_by(ChampionshipProjection.updated_at.desc())
    return [projection.to_dict() for projection in query.all()]


def list_championships_for_user(user_id, kind=None):
    """Championships the user created or participates in (their
    private ladders plus any public ones they entered), newest first."""
    query = ChampionshipProjection.query.filter(
        ChampionshipProjection.status != 'deleted',
    ).order_by(ChampionshipProjection.updated_at.desc())
    mine = []
    for projection in query.all():
        if kind and (projection.kind or KIND_CHAMPIONSHIP) != kind:
            continue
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


def compute_standings(championship, battles):
    """APS standings: per opponent, percent score averaged over opponents.

    Percent score vs an opponent uses summed scores across their battles
    (100 * own / (own + opponent)); APS is the mean of those percents.
    Robots with no finished battles get aps=None and rank last.
    """
    names = {}
    per_robot = {}

    def entry(robot_id):
        return per_robot.setdefault(robot_id, {
            'robot_id': robot_id,
            'battles': 0,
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
            row['total_score'] += own or 0
            versus = row['vs'].setdefault(opponent_id, [0, 0])
            versus[0] += own or 0
            versus[1] += opponent or 0

    standings = []
    for row in per_robot.values():
        percents = []
        for own, opponent in row['vs'].values():
            total = own + opponent
            percents.append(100.0 * own / total if total > 0 else 50.0)
        meta = entry_meta.get(row['robot_id'], {})
        standings.append({
            'robot_id': row['robot_id'],
            'entry_id': row['robot_id'],
            'source_robot_id': meta.get('robot_id'),
            'version_id': meta.get('version_id'),
            'version_label': meta.get('version_label'),
            'owner_id': meta.get('owner_id'),
            'robot_name': names.get(row['robot_id']) or meta.get('robot_name'),
            'aps': round(sum(percents) / len(percents), 2) if percents else None,
            'pairings': len(row['vs']),
            'battles': row['battles'],
            'total_score': row['total_score'],
        })

    standings.sort(key=lambda s: (
        s['aps'] is None,
        -(s['aps'] or 0),
        -s['total_score'],
        s['robot_id'],
    ))
    for index, row in enumerate(standings, start=1):
        row['rank'] = index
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
    # Tournaments finished before the winner snapshot existed (or via
    # a replayed event stream) still declare a winner from standings.
    if championship.get('kind') == KIND_TOURNAMENT and \
            championship.get('status') == 'finished' and \
            not championship.get('winner') and standings:
        top = standings[0]
        championship['winner'] = {
            'entry_id': top['entry_id'],
            'robot_name': top['robot_name'],
            'version_label': top['version_label'],
        }
    return {
        'championship': championship,
        'battles': [battle.to_dict() for battle in battles],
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
