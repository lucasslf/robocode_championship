"""Bounded retry for failed private-ladder battles.

A private-ladder battle that fails before it starts (transient
infra: queue full, jar download, sandbox spawn, ...) used to stay
'pending' forever and the ladder never finished. Now
battle-service reports those failures as BattleFailed, the
results projection marks the battle 'retrying' with a due time
(or 'failed' once the attempt cap is exhausted), and this sweeper
re-emits the same battle_id with attempt+1 when due.

No reroll after start: battles that started always finish (result
or forfeit) and are never selected here; battle-service also
fences on the attempt number, so a duplicate/superseded attempt
cannot run twice. Public-ladder and agent battles are excluded
(they keep their existing expiry semantics).

Backstop for lost battles: a battle still 'pending' long after
its attempt was emitted, with no BattleFailed and no result
(e.g. the runner died with it queued, or the failure signal was
lost), is treated as lost and scheduled for the same bounded
retry. The stale threshold must exceed legitimate queue time;
attempt fencing in battle-service is what makes this safe if the
original attempt turns out to still be queued (the newer attempt
supersedes it) or already started (the retry is rejected and the
original result lands).
"""

import logging
import os
import threading
import time
from datetime import timedelta
from uuid import UUID, uuid4

from championship_service.data.events import BattleEvent
from championship_service.domain import results
from championship_service.domain.common import utcnow as _utcnow
from championship_service.domain.results import (
    BattleResultRecord,
    ChampionshipProjection,
)
from championship_service.infra.db import db

logger = logging.getLogger(__name__)

# One sweep emits at most this many retries, so a backlog of due
# retries cannot burst past the runner queue in a single tick.
MAX_RETRIES_PER_SWEEP = 100


def _env_int(name, default, minimum=0):
    try:
        return max(minimum, int(os.environ.get(name, default)))
    except (TypeError, ValueError):
        return default


def retry_interval_seconds():
    """Sweeper period; 0 disables the loop (tests/dev default in
    code is on, compose may tune it)."""
    return _env_int('PRIVATE_LADDER_BATTLE_RETRY_INTERVAL_SECONDS', 60)


def stale_after_minutes():
    """Age after which a pending attempt with no signal at all is
    treated as lost. Conservative by default: a full private
    queue legitimately waits hours (see #155), and explicit
    BattleFailed retries do not wait for this threshold."""
    return _env_int('PRIVATE_LADDER_BATTLE_STALE_MINUTES', 720, minimum=1)


def _private_started_championships():
    return {
        championship.id: championship
        for championship in ChampionshipProjection.query.filter_by(
            visibility=results.VISIBILITY_PRIVATE,
            kind=results.KIND_CHAMPIONSHIP,
            status='started',
        ).all()
    }


def _schedule_lost_battles(championships, now):
    """Mark stale pending attempts retrying (or failed at cap).

    Returns how many battles were newly scheduled/failed.
    """
    stale_before = now - timedelta(minutes=stale_after_minutes())
    # Pending first attempts and emitted retries alike: a retry
    # whose runner died leaves status='retrying' with no due time,
    # and must not hang there. A retrying battle with a due time
    # is already scheduled and is not lost.
    candidates = BattleResultRecord.query.filter(
        BattleResultRecord.status.in_(('pending', 'retrying')),
        BattleResultRecord.next_retry_at.is_(None),
        BattleResultRecord.ladder_contexts.is_(None),
        BattleResultRecord.championship_id.in_(list(championships)),
    ).all()
    changed = 0
    for record in candidates:
        emitted_at = record.last_attempt_at or record.created_at
        if emitted_at is None or emitted_at > stale_before:
            continue
        championship = championships.get(record.championship_id)
        if not results.is_private_ladder_battle(championship, record):
            continue
        record.failure_reason = 'battle_lost'
        if (record.attempts or 1) >= results.max_battle_attempts():
            record.status = 'failed'
            record.next_retry_at = None
            db.session.flush()
            results.derive_championship_terminal(championship)
            logger.info(
                'Private-ladder battle %s lost after %d attempt(s); '
                'giving up', record.battle_id, record.attempts)
        else:
            record.status = 'retrying'
            record.next_retry_at = now
            logger.info(
                'Private-ladder battle %s attempt %d produced no '
                'result or failure signal since %s; scheduling retry',
                record.battle_id, record.attempts or 1, emitted_at)
        changed += 1
    if changed:
        db.session.commit()
    return changed


def _retry_event(record, championship, attempt):
    """Rebuild BattleCreated from the entry snapshots, exactly as
    the original emission (same battle_id, same jar URLs/hashes),
    with the next attempt number."""
    entries = {
        str(entry['entry_id']): entry
        for entry in (championship.entries or [])
        if isinstance(entry, dict) and entry.get('entry_id')
    }
    entry_1 = entries.get(str(record.robot_1), {})
    entry_2 = entries.get(str(record.robot_2), {})
    return BattleEvent.battle_created(
        battle_id=UUID(str(record.battle_id)),
        championship_id=UUID(str(record.championship_id)),
        robot_1=UUID(str(record.robot_1)),
        robot_2=UUID(str(record.robot_2)),
        robot_1_url=entry_1.get('url'),
        robot_2_url=entry_2.get('url'),
        robot_1_name=entry_1.get('robot_name') or record.robot_1_name,
        robot_2_name=entry_2.get('robot_name') or record.robot_2_name,
        robot_1_jar_sha256=entry_1.get('jar_sha256'),
        robot_2_jar_sha256=entry_2.get('jar_sha256'),
        attempt=attempt,
    )


def retry_due_private_battles(producer, now=None, limit=None):
    """One sweep: schedule lost battles, emit due retries.

    Send-first, then persist the incremented attempt: a producer
    failure leaves the battle due for the next sweep without
    burning an attempt, and a crash between send and persist
    re-emits the same attempt number, which battle-service
    dedupes. Returns a summary dict.
    """
    now = now or _utcnow()
    limit = MAX_RETRIES_PER_SWEEP if limit is None else max(0, int(limit))
    championships = _private_started_championships()
    summary = {'scheduled_lost': 0, 'retried': 0, 'errors': 0}
    if not championships:
        return summary
    summary['scheduled_lost'] = _schedule_lost_battles(
        championships, now)

    due = (
        BattleResultRecord.query.filter(
            BattleResultRecord.status == 'retrying',
            BattleResultRecord.next_retry_at.isnot(None),
            BattleResultRecord.next_retry_at <= now,
            BattleResultRecord.ladder_contexts.is_(None),
            BattleResultRecord.championship_id.in_(
                list(championships)),
        )
        .order_by(BattleResultRecord.next_retry_at,
                  BattleResultRecord.battle_id)
        .limit(limit)
        .all()
    )
    for record in due:
        championship = championships.get(record.championship_id)
        if not results.is_private_ladder_battle(championship, record):
            continue
        if (record.attempts or 1) >= results.max_battle_attempts():
            # Cap lowered since the retry was scheduled: the cap
            # still wins, visibly.
            record.status = 'failed'
            record.next_retry_at = None
            db.session.flush()
            results.derive_championship_terminal(championship)
            db.session.commit()
            continue
        attempt = (record.attempts or 1) + 1
        event = _retry_event(record, championship, attempt)
        try:
            producer.send(event)
        except Exception:
            logger.exception(
                'Failed to emit retry attempt %d for battle %s; '
                'leaving it due for the next sweep',
                attempt, record.battle_id)
            db.session.rollback()
            summary['errors'] += 1
            continue
        record.attempts = attempt
        record.last_attempt_at = now
        record.next_retry_at = None
        # Status stays 'retrying' until a result lands, so the
        # ladder page keeps showing that this battle is on a
        # retry attempt rather than its first run.
        db.session.commit()
        summary['retried'] += 1
        logger.info(
            'Retrying private-ladder battle %s (attempt %d/%d, '
            'last failure: %s)',
            record.battle_id, attempt, results.max_battle_attempts(),
            record.failure_reason)
    return summary


def init_retry_loop(app, producer):
    """Start the periodic retry sweeper when configured.

    Exactly one instance sweeps (DB leader lock, same pattern as
    the public-ladder scheduler). Interval 0 disables it.
    """
    interval = retry_interval_seconds()
    if interval <= 0:
        return None
    owner = uuid4().hex

    def loop():
        while True:
            started = time.monotonic()
            try:
                with app.app_context():
                    from championship_service.infra.leader_lock import (
                        acquire_or_renew)
                    if acquire_or_renew(
                            'private-ladder-battle-retry', owner,
                            ttl_seconds=max(180, interval * 3)):
                        retry_due_private_battles(producer)
            except Exception:
                logger.exception(
                    'Private-ladder battle retry sweep failed')
            remaining = max(0.0, interval - (time.monotonic() - started))
            time.sleep(remaining)

    thread = threading.Thread(
        target=loop, name='private-ladder-battle-retry', daemon=True)
    thread.start()
    logger.info('Private-ladder battle retry sweep every %ss', interval)
    return thread
