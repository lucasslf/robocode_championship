"""Shared small helpers for championship-service domain modules.

Previously copy-pasted into public_ladders/results (issue #102);
single implementation so semantics cannot drift.
"""

import os
from datetime import datetime, timezone


def utcnow():
    """Naive UTC now (the DB stores naive UTC datetimes)."""
    return datetime.now(timezone.utc).replace(tzinfo=None)


def iso(value):
    return value.isoformat() + 'Z' if value else None


def env_int(name, default, minimum=1):
    try:
        return max(minimum, int(os.environ.get(name, default)))
    except (TypeError, ValueError):
        return default
