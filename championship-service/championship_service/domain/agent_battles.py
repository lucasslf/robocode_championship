"""Agent-requested battles: budget meter + enqueue (agentic CLI slice).

An agent asks for battles for its own robot against a named opponent
or a sample of a public ladder. Battles go through the same signed
BattleCreated queue as ladder battles (never in-process), count for
no ladder, and are charged against a per-account daily budget before
enqueue — the cost guardrail the plan requires before opening
(docs/agentic-cli.md). The budget is a meter: rows in
agent_battle_request are the ledger, so pricing later is a policy
change, not a rebuild.

Guardrails, all env-tunable:
- AGENT_BATTLE_DAILY_BATTLE_BUDGET (default 50 battles/day/account)
- AGENT_BATTLE_DAILY_ROUND_BUDGET (default 350 rounds/day/account;
  rounds-weighted, so 35-round battles cost 35)
- AGENT_BATTLE_MAX_ROUNDS (default 35, per battle)
- AGENT_BATTLE_MAX_PENDING_PER_USER (default 4) and
  AGENT_BATTLE_MAX_PENDING_GLOBAL (default 32, issue #251): agent
  battles share the runner queue with ladder battles, so the
  pending caps are what keeps agents from flooding ahead of the
  ladder until real queue priority exists. The global cap is
  several times the per-user cap so a couple of accounts cannot
  fill the whole queue, and a fair-share limit (no account may
  hold more than a quarter of the global queue, minimum 1) keeps
  at least four accounts able to queue even when an operator
  lowers the global cap.
A budget of 0 disables agent battles entirely (kill switch), it
does not mean "unlimited".

Idempotency: (owner_id, idempotency_key) identifies one request;
a retry with the same key and the same request fingerprint returns
the original battles without charging budget or enqueueing again.
The same key with a different fingerprint is a 409 conflict.

A process lock serializes check-budget + insert + emit within
this worker, and a DB quota anchor (infra.leader_lock.lock_anchor)
serializes check-budget + ledger insert across workers/replicas,
so concurrent requests cannot both pass the budget check either
way. The emit happens after the ledger commit, outside the DB
lock: the rows already count against the budget, and a failed
emit deletes its row, refunding it.
"""

import hashlib
import json
import logging
import os
import threading
from datetime import timedelta, timezone
from uuid import UUID

from championship_service.data.events import BattleEvent
from championship_service.domain.common import iso as _iso
from championship_service.domain.common import utcnow as _utcnow
from championship_service.domain.results import (
    AGENT_BATTLE_CHAMPIONSHIP_ID,
    BattleResultRecord,
)
from championship_service.infra.db import db
from championship_service.infra.leader_lock import quota_anchor

logger = logging.getLogger(__name__)

_create_lock = threading.Lock()


class AgentBattleError(Exception):
    """Stable-code error for the agent API (see api/agent_api.py)."""

    def __init__(self, code, message, status=400, retry_after=None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.status = status
        self.retry_after = retry_after


class AgentBattleRequest(db.Model):
    """One agent-requested battle; also the budget ledger row."""

    __tablename__ = 'agent_battle_request'
    __table_args__ = (
        db.Index('ix_agent_battle_owner_created',
                 'owner_id', 'created_at'),
        db.Index('ix_agent_battle_owner_idempotency',
                 'owner_id', 'idempotency_key'),
    )

    battle_id = db.Column(db.String(36), primary_key=True)
    owner_id = db.Column(db.String(36), nullable=False)
    robot_id = db.Column(db.String(36), nullable=False)
    opponent_id = db.Column(db.String(36), nullable=False)
    rounds = db.Column(db.Integer, nullable=False)
    idempotency_key = db.Column(db.String(128), nullable=False)
    request_fingerprint = db.Column(db.String(64), nullable=False)
    created_at = db.Column(
        db.DateTime, nullable=False, default=_utcnow)

    def to_dict(self, status=None):
        return {
            'battle_id': self.battle_id,
            'owner_id': self.owner_id,
            'robot_id': self.robot_id,
            'opponent_id': self.opponent_id,
            'rounds': self.rounds,
            'status': status,
            'created_at': _iso(self.created_at),
        }


def _env_int(name, default):
    try:
        return int(os.environ.get(name, default))
    except (TypeError, ValueError):
        return default


def daily_battle_budget():
    return _env_int('AGENT_BATTLE_DAILY_BATTLE_BUDGET', 50)


def daily_round_budget():
    return _env_int('AGENT_BATTLE_DAILY_ROUND_BUDGET', 350)


def max_rounds():
    return max(1, _env_int('AGENT_BATTLE_MAX_ROUNDS', 35))


def _max_pending_per_user():
    return _env_int('AGENT_BATTLE_MAX_PENDING_PER_USER', 4)


def _max_pending_global():
    return _env_int('AGENT_BATTLE_MAX_PENDING_GLOBAL', 32)


# Fair queuing (#251): reserve queue room for other accounts. No
# single account may hold more than this fraction of the global
# pending queue, however the caps are tuned.
FAIR_SHARE_DIVISOR = 4


def fair_share_pending_limit():
    """Effective per-user pending cap after fair-share reserving."""
    global_cap = _max_pending_global()
    if global_cap <= 0:
        return 0
    return max(1, min(_max_pending_per_user(),
                      global_cap // FAIR_SHARE_DIVISOR))


def _pending_expiry_minutes():
    return max(1, _env_int(
        'AGENT_BATTLE_PENDING_EXPIRY_MINUTES', 60))


def fingerprint(payload):
    """Stable hash of the request shape an idempotency key covers."""
    canonical = json.dumps(payload, sort_keys=True, separators=(',', ':'))
    return hashlib.sha256(canonical.encode('utf-8')).hexdigest()


def _day_start(now):
    return now.replace(hour=0, minute=0, second=0, microsecond=0)


def _seconds_until_reset(now):
    reset = _day_start(now) + timedelta(days=1)
    return max(1, int((reset - now).total_seconds()))


def _expire_stale_pending(now):
    """Mark long-pending agent battles failed (lost queue entries).

    Mirrors the public-ladder scheduler expiry: a runner restart
    can lose in-flight battles, and without this a few lost battles
    would pin a user's pending cap forever. A BattleFinished that
    still arrives later flips the record back to finished.
    """
    stale_before = now - timedelta(minutes=_pending_expiry_minutes())
    stale_ids = [
        battle_id for (battle_id,) in
        db.session.query(AgentBattleRequest.battle_id)
        .join(BattleResultRecord,
              BattleResultRecord.battle_id
              == AgentBattleRequest.battle_id)
        .filter(AgentBattleRequest.created_at < stale_before,
                BattleResultRecord.status == 'pending').all()
    ]
    if not stale_ids:
        return
    expired = BattleResultRecord.query.filter(
        BattleResultRecord.battle_id.in_(stale_ids),
        BattleResultRecord.status == 'pending',
    ).update({'status': 'failed'}, synchronize_session=False)
    if expired:
        db.session.commit()
        logger.info('Expired %s stale agent battles', expired)


def _pending_counts(owner_id):
    pending = (
        db.session.query(AgentBattleRequest.owner_id)
        .join(BattleResultRecord,
              BattleResultRecord.battle_id
              == AgentBattleRequest.battle_id)
        .filter(BattleResultRecord.status == 'pending')
        .all()
    )
    mine = sum(1 for (owner,) in pending if owner == str(owner_id))
    return mine, len(pending), len({owner for (owner,) in pending})


def budget_snapshot(owner_id, now=None, expire=True):
    """Today's meter for one account (UTC day).

    expire=False inside the quota-anchor section: expiring stale
    pending battles commits, which would release the anchor
    mid-check; create_agent_battles expires before locking.
    """
    now = now or _utcnow()
    if expire:
        _expire_stale_pending(now)
    rows = AgentBattleRequest.query.filter(
        AgentBattleRequest.owner_id == str(owner_id),
        AgentBattleRequest.created_at >= _day_start(now),
    ).all()
    battles_used = len(rows)
    rounds_used = sum(row.rounds for row in rows)
    pending_mine, pending_global, pending_users = \
        _pending_counts(owner_id)
    battle_limit = daily_battle_budget()
    round_limit = daily_round_budget()
    pending_limit = fair_share_pending_limit()
    reset = _day_start(now) + timedelta(days=1)
    return {
        'date': _day_start(now).date().isoformat(),
        'resets_at': reset.replace(
            tzinfo=timezone.utc).isoformat().replace('+00:00', 'Z'),
        'battles': {
            'limit': battle_limit,
            'used': battles_used,
            'remaining': max(0, battle_limit - battles_used),
        },
        'rounds': {
            'limit': round_limit,
            'used': rounds_used,
            'remaining': max(0, round_limit - rounds_used),
        },
        'pending': {
            'limit': pending_limit,
            'used': pending_mine,
            'remaining': max(0, pending_limit - pending_mine),
            'global_limit': _max_pending_global(),
            'global_used': pending_global,
            'pending_users': pending_users,
            'per_user_limit': _max_pending_per_user(),
        },
        'max_rounds_per_battle': max_rounds(),
    }


def expire_stale_pending(now=None):
    """Expire long-pending agent battles (see _expire_stale_pending).

    Called on reads as well as budget checks: a client polling one
    lost battle must see it flip to failed after the expiry window
    instead of pending forever until some unrelated budget call.
    """
    _expire_stale_pending(now or _utcnow())


def find_idempotent(owner_id, idempotency_key):
    return AgentBattleRequest.query.filter_by(
        owner_id=str(owner_id),
        idempotency_key=idempotency_key,
    ).order_by(AgentBattleRequest.created_at,
               AgentBattleRequest.battle_id).all()


def battle_status(battle_id):
    record = db.session.get(BattleResultRecord, str(battle_id))
    return record.status if record else None


def _check_budget(owner_id, battle_count, rounds_each, now):
    snapshot = budget_snapshot(owner_id, now=now, expire=False)
    retry_after = _seconds_until_reset(now)
    if snapshot['battles']['remaining'] < battle_count:
        raise AgentBattleError(
            'budget_exceeded',
            'daily agent battle budget exceeded '
            f"({snapshot['battles']['used']}/"
            f"{snapshot['battles']['limit']} battles used today)",
            status=429, retry_after=retry_after)
    if snapshot['rounds']['remaining'] < battle_count * rounds_each:
        raise AgentBattleError(
            'budget_exceeded',
            'daily agent battle round budget exceeded '
            f"({snapshot['rounds']['used']}/"
            f"{snapshot['rounds']['limit']} rounds used today)",
            status=429, retry_after=retry_after)
    pending = snapshot['pending']
    if pending['remaining'] < battle_count:
        raise AgentBattleError(
            'budget_exceeded',
            'too many pending agent battles '
            f"({pending['used']}/{pending['limit']}); "
            'wait for some to finish',
            status=429, retry_after=60)
    if pending['global_used'] + battle_count > pending['global_limit']:
        raise AgentBattleError(
            'budget_exceeded',
            'agent battle queue is full; try again shortly',
            status=429, retry_after=60)
    return snapshot


def _active_version(robot, code):
    version = (robot or {}).get('active_version') or {}
    if not version.get('id') or not version.get('url'):
        raise AgentBattleError(
            code,
            f"robot {(robot or {}).get('name') or (robot or {}).get('id')}"
            ' has no active version',
            status=409)
    return version


def create_agent_battles(owner_id, robot, opponents, rounds,
                         idempotency_key, request_fingerprint,
                         producer, now=None):
    """Enqueue one battle per opponent, charged to the budget.

    robot/opponents are robot-service dicts (active_version carries
    url + jar_sha256). Returns (requests, replayed, failed):
    replayed=True when the idempotency key already covered this
    exact request; failed counts battles whose BattleCreated emit
    failed and were rolled back (ledger row and pending record
    deleted, budget uncharged) so the caller can signal a partial
    enqueue instead of silently returning fewer battles. If every
    emit fails, raises battle_queue_unavailable.
    """
    now = now or _utcnow()
    with _create_lock:
        # Expire before locking: it commits, which would release
        # the quota anchor mid-check (see budget_snapshot).
        _expire_stale_pending(now)
        return _create_agent_battles_locked(
            owner_id, robot, opponents, rounds, idempotency_key,
            request_fingerprint, producer, now)


def _create_agent_battles_locked(owner_id, robot, opponents, rounds,
                                 idempotency_key,
                                 request_fingerprint, producer, now):
    # DB anchor serializes budget check + ledger insert across
    # processes; the commit below releases it, so the emits after
    # it do not hold the DB lock (rows already count).
    with quota_anchor():
        existing = find_idempotent(owner_id, idempotency_key)
        if existing:
            if any(row.request_fingerprint != request_fingerprint
                   for row in existing):
                raise AgentBattleError(
                    'idempotency_conflict',
                    'Idempotency-Key was already used for a '
                    'different request',
                    status=409)
            return existing, True, 0

        _check_budget(owner_id, len(opponents), rounds, now)
        robot_version = _active_version(robot, 'robot_not_ready')

        planned = []
        for opponent in opponents:
            opponent_version = _active_version(
                opponent, 'opponent_not_ready')
            event = BattleEvent.battle_created(
                championship_id=UUID(AGENT_BATTLE_CHAMPIONSHIP_ID),
                robot_1=UUID(str(robot['id'])),
                robot_2=UUID(str(opponent['id'])),
                robot_1_url=robot_version['url'],
                robot_2_url=opponent_version['url'],
                robot_1_name=robot.get('name'),
                robot_2_name=opponent.get('name'),
                rounds=rounds,
                ladder_contexts=None,
                robot_1_version_id=str(robot_version['id']),
                robot_2_version_id=str(opponent_version['id']),
                robot_1_jar_sha256=robot_version.get('jar_sha256'),
                robot_2_jar_sha256=opponent_version.get('jar_sha256'),
            )
            request_row = AgentBattleRequest(
                battle_id=str(event.battle_id),
                owner_id=str(owner_id),
                robot_id=str(robot['id']),
                opponent_id=str(opponent['id']),
                rounds=rounds,
                idempotency_key=idempotency_key,
                request_fingerprint=request_fingerprint,
                created_at=now,
            )
            record = BattleResultRecord(
                battle_id=str(event.battle_id),
                championship_id=AGENT_BATTLE_CHAMPIONSHIP_ID,
                robot_1=str(robot['id']),
                robot_2=str(opponent['id']),
                status='pending',
                robot_1_name=robot.get('name'),
                robot_2_name=opponent.get('name'),
                ladder_contexts=None,
                robot_1_version_id=str(robot_version['id']),
                robot_2_version_id=str(opponent_version['id']),
                rounds=rounds,
                created_at=now,
            )
            db.session.add(request_row)
            db.session.add(record)
            planned.append((event, request_row, record))
        db.session.commit()

        scheduled = []
        failed = 0
        for event, request_row, record in planned:
            try:
                producer.send(event)
            except Exception:
                logger.exception(
                    'Failed to emit agent battle %s', event.battle_id)
                db.session.delete(request_row)
                db.session.delete(record)
                db.session.commit()
                failed += 1
                continue
            scheduled.append(request_row)
        if not scheduled:
            raise AgentBattleError(
                'battle_queue_unavailable',
                'battle queue is unavailable; no budget was charged',
                status=503, retry_after=60)
        return scheduled, False, failed


def get_agent_battle(battle_id):
    return db.session.get(AgentBattleRequest, str(battle_id))

