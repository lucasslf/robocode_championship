"""Dead-letter store for poison Kafka messages (issue #252).

A message the championship consumer cannot process after bounded
retries used to be dropped with only a log line: a dropped
BattleFinished left its battle pending with no alert and no record
to replay from. Poison messages now land here (payload + error +
attempts), an ALERT log line fires, and /health surfaces the count
(503 while a dead letter is recent, so the host monitor alerts;
the row itself stays for inspection/replay).
"""

import json
import logging
import os
from datetime import timedelta

from championship_service.domain.common import iso as _iso
from championship_service.domain.common import utcnow as _utcnow
from championship_service.infra.db import db

logger = logging.getLogger(__name__)

# Cap stored payload: enough to inspect/replay a battle event,
# bounded so a poison flood cannot bloat the results store.
MAX_PAYLOAD_CHARS = 16_384
MAX_ERROR_CHARS = 2_000


class DeadLetterMessage(db.Model):
    __tablename__ = 'dead_letter_message'
    __table_args__ = (
        db.Index('ix_dead_letter_created', 'created_at'),
    )

    id = db.Column(db.Integer, primary_key=True)
    event_type = db.Column(db.String(64), nullable=True)
    payload = db.Column(db.Text, nullable=False)
    error = db.Column(db.Text, nullable=False)
    attempts = db.Column(db.Integer, nullable=False, default=1)
    created_at = db.Column(
        db.DateTime, nullable=False, default=_utcnow)

    def to_dict(self):
        return {
            'id': self.id,
            'event_type': self.event_type,
            'error': self.error,
            'attempts': self.attempts,
            'created_at': _iso(self.created_at),
        }


def _payload_text(message):
    value = getattr(message, 'value', message)
    if isinstance(value, bytes):
        return value.decode('utf-8', errors='replace')
    return str(value)


def _event_type(payload_text):
    try:
        payload = json.loads(payload_text)
    except (TypeError, ValueError):
        return None
    if isinstance(payload, dict):
        event = payload.get('event')
        if isinstance(event, str):
            return event[:64]
    return None


def record_dead_letter(message, error, attempts):
    """Persist one poison message. Never raises into the consumer:
    if the DLQ write itself fails, the ALERT log is the fallback."""
    payload = _payload_text(message)[:MAX_PAYLOAD_CHARS]
    event_type = _event_type(payload)
    logger.error(
        'ALERT dead_letter: dropping poison championship message '
        'event=%s attempts=%s error=%r',
        event_type, attempts, error)
    try:
        row = DeadLetterMessage(
            event_type=event_type,
            payload=payload,
            error=repr(error)[:MAX_ERROR_CHARS],
            attempts=int(attempts),
        )
        db.session.add(row)
        db.session.commit()
        return row
    except Exception:
        db.session.rollback()
        logger.exception(
            'Failed to persist dead-letter message event=%s',
            event_type)
        return None


def _recent_window_minutes():
    try:
        return max(1, int(os.environ.get(
            'DEAD_LETTER_ALERT_WINDOW_MINUTES', 60)))
    except (TypeError, ValueError):
        return 60


def dead_letter_snapshot(now=None):
    """Counts for /health: total kept, and recent (alerting)."""
    now = now or _utcnow()
    window = _recent_window_minutes()
    total = DeadLetterMessage.query.count()
    recent = DeadLetterMessage.query.filter(
        DeadLetterMessage.created_at
        >= now - timedelta(minutes=window)).count()
    latest = DeadLetterMessage.query.order_by(
        DeadLetterMessage.created_at.desc(),
        DeadLetterMessage.id.desc()).first()
    return {
        'total': total,
        'recent': recent,
        'alert_window_minutes': window,
        'latest': latest.to_dict() if latest else None,
    }
