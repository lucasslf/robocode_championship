"""DB-backed leader lock for the public-ladder scheduler (#102).

The scheduler must run in exactly one championship-service
instance/worker; previously that was an implicit single-worker
assumption. Each tick the loop tries to acquire/renew this lock:
only the holder ticks, others log and skip. Works across workers
and replicas sharing the database (SQLite or MySQL).
"""

import logging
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
