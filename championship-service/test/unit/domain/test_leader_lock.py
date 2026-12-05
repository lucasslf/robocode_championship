"""Scheduler leader lock (#102): exactly one instance ticks."""

from datetime import timedelta

import pytest
from flask import Flask

from championship_service.domain.common import utcnow
from championship_service.infra.db import db
from championship_service.infra.leader_lock import acquire_or_renew


@pytest.fixture()
def app_ctx():
    app = Flask(__name__)
    app.config['SQLALCHEMY_DATABASE_URI'] = 'sqlite://'
    app.config['SQLALCHEMY_TRACK_MODIFICATIONS'] = False
    db.init_app(app)
    with app.app_context():
        db.create_all()
        yield


def test_only_one_owner_holds_lock(app_ctx):
    assert acquire_or_renew('sched', 'a', 60)
    assert not acquire_or_renew('sched', 'b', 60)
    # Holder renews.
    assert acquire_or_renew('sched', 'a', 60)


def test_expired_lock_is_taken_over(app_ctx):
    now = utcnow()
    assert acquire_or_renew('sched', 'a', 60, now=now)
    later = now + timedelta(seconds=61)
    assert acquire_or_renew('sched', 'b', 60, now=later)
    assert not acquire_or_renew('sched', 'a', 60, now=later)
