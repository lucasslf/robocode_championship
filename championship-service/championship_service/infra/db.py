import logging
import os
from pathlib import Path

from flask_sqlalchemy import SQLAlchemy
from sqlalchemy.engine import make_url

logger = logging.getLogger(__name__)

db = SQLAlchemy()

# Results projection store (app slice 4). Championship-service is
# event-sourced on Kafka and had no database; results/standings queries
# need a queryable read model. SQLite on a volume is the simplest fit:
# the service runs a single gunicorn worker, writes are one row per
# battle, and Flask-SQLAlchemy/SQLAlchemy were already dependencies.
# CHAMPIONSHIP_DATABASE_URL can point at MySQL later without code changes.
DEFAULT_DATABASE_URL = 'sqlite:////data/championship.db'


def init_db(app):
    url = os.environ.get('CHAMPIONSHIP_DATABASE_URL', DEFAULT_DATABASE_URL)
    app.config['SQLALCHEMY_DATABASE_URI'] = url
    app.config.setdefault('SQLALCHEMY_TRACK_MODIFICATIONS', False)
    if make_url(url).get_backend_name() == 'sqlite':
        # Quota anchor locks (infra.leader_lock.lock_anchor) make
        # writers queue on the SQLite write lock; give them time
        # to wait out a locked section instead of failing with
        # "database is locked" at the driver's 5s default.
        app.config.setdefault('SQLALCHEMY_ENGINE_OPTIONS', {
            'connect_args': {'timeout': 30}})
    _ensure_sqlite_directory(url)
    db.init_app(app)
    # Import models so create_all sees them.
    from championship_service.domain import (  # noqa: F401
        agent_battles, dead_letter, public_ladders, results)
    from championship_service.infra import leader_lock  # noqa: F401

    with app.app_context():
        from championship_service.infra.migrate import run_migrations
        run_migrations(db.engine)
    logger.info('Results store ready (%s)', _redacted(url))


def _ensure_sqlite_directory(url):
    try:
        parsed = make_url(url)
    except Exception:
        return
    if parsed.get_backend_name() != 'sqlite':
        return
    database = parsed.database
    if not database or database == ':memory:':
        return
    Path(database).expanduser().parent.mkdir(parents=True, exist_ok=True)


def _redacted(url):
    try:
        return make_url(url).render_as_string(hide_password=True)
    except Exception:
        return '<unparseable database url>'

