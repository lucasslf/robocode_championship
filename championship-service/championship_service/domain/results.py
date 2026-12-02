"""Results read model (app slice 4, issues #2/#10).

Championships remain event-sourced on Kafka; this module is the queryable
projection fed by the same events (ChampionshipCreated/Validated/...,
BattleCreated, BattleFinished). BattleFinished used to be only logged —
now every finished battle is persisted and standings are computed from
the stored results.

Visibility/owner columns exist from the start so slice 5 (private
ladders) can filter on them; everything is public until then.
"""

import logging
from datetime import datetime, timezone

from championship_service.data.events import BattleEvent, ChampionshipEvent
from championship_service.infra.db import db

logger = logging.getLogger(__name__)

VISIBILITY_PUBLIC = 'public'
VISIBILITY_PRIVATE = 'private'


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
    owner_id = db.Column(db.String(36), nullable=True)
    visibility = db.Column(
        db.String(16), nullable=False, default=VISIBILITY_PUBLIC
    )
    created_at = db.Column(db.DateTime, nullable=True)
    updated_at = db.Column(db.DateTime, nullable=False, default=_utcnow)

    def to_dict(self):
        return {
            'id': self.id,
            'name': self.name,
            'status': self.status,
            'robots': self.robots or [],
            'owner_id': self.owner_id,
            'visibility': self.visibility,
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
        }


# --- projection writes -------------------------------------------------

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


def record_championship_event(event: ChampionshipEvent, owner_id=None,
                              visibility=None):
    """Upsert the championship projection from an event. Idempotent."""
    projection = _get_or_create_championship(event.championship_id)
    if event.championship_name:
        projection.name = event.championship_name
    if event.robots:
        projection.robots = [str(robot_id) for robot_id in event.robots]
    status = _CHAMPIONSHIP_STATUS.get(event.event)
    # A late validation event must not resurrect a started/finished/
    # deleted championship (events can be replayed out of order).
    if status and projection.status not in ('started', 'finished', 'deleted'):
        projection.status = status
    elif status in ('started', 'finished', 'deleted'):
        projection.status = status
    if owner_id:
        projection.owner_id = str(owner_id)
    if visibility:
        projection.visibility = visibility
    if projection.created_at is None:
        projection.created_at = _naive_utc(event.created_at)
    projection.updated_at = _utcnow()
    db.session.commit()
    return projection


def record_battle_event(event: BattleEvent):
    """Persist BattleCreated (pending) / BattleFinished (result).

    Idempotent on battle_id: a redelivered BattleFinished updates the
    same row instead of double-counting in the standings.
    """
    # Make sure the championship exists in the projection even if its
    # creation event predates this store.
    championship = _get_or_create_championship(event.championship_id)
    if championship.status == 'pending' and event.event == 'BattleFinished':
        championship.status = 'started'

    record = db.session.get(BattleResultRecord, str(event.battle_id))
    if record is None:
        record = BattleResultRecord(
            battle_id=str(event.battle_id),
            championship_id=str(event.championship_id),
            robot_1=str(event.robot_1),
            robot_2=str(event.robot_2),
            created_at=_naive_utc(event.created_at),
        )
        db.session.add(record)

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
        _maybe_finish_championship(championship)

    championship.updated_at = _utcnow()
    db.session.commit()
    return record


def _maybe_finish_championship(championship):
    """Round-robin: finished once every pairing has a finished battle."""
    robots = championship.robots or []
    if len(robots) < 2 or championship.status in ('finished', 'deleted'):
        return
    expected = len(robots) * (len(robots) - 1) // 2
    finished = (
        BattleResultRecord.query
        .filter_by(championship_id=championship.id, status='finished')
        .all()
    )
    pairings = {frozenset((b.robot_1, b.robot_2)) for b in finished}
    if len(pairings) >= expected:
        championship.status = 'finished'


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

def list_championships(visibility=VISIBILITY_PUBLIC):
    query = ChampionshipProjection.query.filter(
        ChampionshipProjection.visibility == visibility,
        ChampionshipProjection.status != 'deleted',
    ).order_by(ChampionshipProjection.updated_at.desc())
    return [projection.to_dict() for projection in query.all()]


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
        standings.append({
            'robot_id': row['robot_id'],
            'robot_name': names.get(row['robot_id']),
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
            'owner_id': None,
            'visibility': VISIBILITY_PUBLIC,
            'created_at': None,
            'updated_at': None,
        }
    return {
        'championship': championship,
        'battles': [battle.to_dict() for battle in battles],
        'standings': compute_standings(championship, battles),
    }
