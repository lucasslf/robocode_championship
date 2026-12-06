"""DB-backed leader lock for the public-ladder scheduler (#102).

The scheduler must run in exactly one championship-service
instance/worker; previously that was an implicit single-worker
assumption. Each tick the loop tries to acquire/renew this lock:
only the holder ticks, others log and skip. Works across workers
and replicas sharing the database (SQLite or MySQL).

The same table also anchors quota mutexes (lock_anchor): a named
row whose UPDATE serializes a quota check-then-act transaction.
"""

import logging
from contextlib import contextmanager
from datetime import timedelta

from sqlalchemy import or_
from sqlalchemy.exc import IntegrityError

from championship_service.domain.common import utcnow
from championship_service.infra.db import db

logger = logging.getLogger(__name__)


class LeaderLock(db.Model):
    __tablename__ = 'leader_lock'

    name = db.Column(db.String(64), primary_key=True)
    owner = db.Column(db.String(64), nullable=False)
    expires_at = db.Column(db.DateTime, nullable=False)


def acquire_or_renew(name, owner, ttl_seconds, now=None):
    """True if `owner` holds the lock after this call."""
    now = now or utcnow()
    expires = now + timedelta(seconds=ttl_seconds)
    # Renew/take over an expired lock atomically.
    updated = (db.session.query(LeaderLock)
               .filter(LeaderLock.name == name,
                       or_(LeaderLock.owner == owner,
                           LeaderLock.expires_at <= now))
               .update({'owner': owner, 'expires_at': expires},
                       synchronize_session=False))
    if updated:
        db.session.commit()
        return True
    db.session.rollback()
    # No row yet: try to create it; a race loser gets IntegrityError.
    try:
        db.session.add(LeaderLock(name=name, owner=owner,
                                  expires_at=expires))
        db.session.commit()
        return True
    except IntegrityError:
        db.session.rollback()
        return False


# One anchor for every championship quota reservation (agent
# budgets, private-ladder create/start budgets, public scheduler
# pending cap, promotion main cap): they all count overlapping
# battle/projection rows, so one mutex keeps the counts exact
# against each other, and the sections are short DB work -- Kafka
# sends happen after the reserving commit, outside the lock.
QUOTA_ANCHOR = 'quota:battles'


def lock_anchor(name=QUOTA_ANCHOR):
    """Lock a named anchor row for the rest of the transaction.

    Quota check-then-act (count pending/budget/active rows, then
    insert the reservation) is only atomic if concurrent requests
    serialize between the count and the commit. The UPDATE below
    assigns owner to itself, changing nothing: on MySQL it takes
    the row lock, on SQLite -- where SELECT ... FOR UPDATE is a
    no-op -- it takes the database write lock. Rowcount is
    meaningless for a no-change update, so existence is verified
    with a locking read; a missing anchor is created in the same
    transaction (its insert is itself the lock), and a creation
    race loser rolls back and locks the winner's row.

    The caller must roll back first so this UPDATE is the
    transaction's first statement: a snapshot established by an
    earlier read would not see reservations that committed while
    this request waited for the lock. The lock is released by the
    caller's commit/rollback, which must be the commit that
    persists the reservation. Nothing inside the locked section
    may commit early (that would release the anchor mid-check).
    """
    for _attempt in range(2):
        db.session.execute(
            db.update(LeaderLock)
            .where(LeaderLock.name == name)
            .values(owner=LeaderLock.owner))
        exists = db.session.execute(
            db.select(LeaderLock.name)
            .where(LeaderLock.name == name)
            .with_for_update()).scalar_one_or_none()
        if exists is not None:
            return
        try:
            db.session.add(LeaderLock(
                name=name, owner='quota-anchor',
                expires_at=utcnow()))
            db.session.flush()
            return
        except IntegrityError:
            # Another transaction created the anchor first; roll
            # back and lock its row (the UPDATE waits for it).
            db.session.rollback()
    raise RuntimeError(f'could not lock quota anchor {name!r}')


@contextmanager
def quota_anchor(name=QUOTA_ANCHOR):
    """quota check-then-act section under lock_anchor.

    Rolls back first (fresh snapshot, and objects loaded before
    the section expire -- capture plain ids/values beforehand),
    locks the anchor, and rolls back on exit so a section that
    neither committed a reservation nor raised (e.g. an
    idempotent replay) does not leak the write lock to session
    teardown. The reserving commit inside the section is what
    releases the anchor for the next request; work after that
    commit (Kafka sends) no longer holds it.
    """
    db.session.rollback()
    lock_anchor(name)
    try:
        yield
    finally:
        db.session.rollback()
