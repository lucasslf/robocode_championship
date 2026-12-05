import logging
import os
from pathlib import Path

from flask_sqlalchemy import SQLAlchemy
from sqlalchemy import inspect, text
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
    _ensure_sqlite_directory(url)
    db.init_app(app)
    # Import models so create_all sees them.
    from championship_service.domain import public_ladders, results  # noqa: F401

    with app.app_context():
        db.create_all()
        _add_missing_columns()
        _add_missing_indexes()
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


# Columns added after the projection table first shipped (slice 5).
# create_all never alters existing tables, so add them idempotently;
# a stopgap until a real migration tool is adopted.
_NEW_COLUMNS = {
    'championship_projection': {
        'entries': 'JSON',
        'participant_owner_ids': 'JSON',
        'battles_per_pairing': 'INTEGER NOT NULL DEFAULT 1',
        # Slice 7: tournaments on the championship projection.
        'kind': "VARCHAR(16) NOT NULL DEFAULT 'championship'",
        'format': 'VARCHAR(32)',
        'winner_entry_id': 'VARCHAR(36)',
        'winner_robot_name': 'VARCHAR(255)',
        'winner_version_label': 'VARCHAR(64)',
    },
    # Slice 3 (battle runner): recorded jar hash on ladder entries.
    'public_ladder_entry': {
        'jar_sha256': 'VARCHAR(64)',
    },
    # Slice 6: public-ladder tags on battle results.
    'battle_result': {
        'ladder_contexts': 'JSON',
        'robot_1_version_id': 'VARCHAR(36)',
        'robot_2_version_id': 'VARCHAR(36)',
        'rounds': 'INTEGER',
    },
}


def _add_missing_columns():
    inspector = inspect(db.engine)
    tables = set(inspector.get_table_names())
    with db.engine.begin() as connection:
        for table, columns in _NEW_COLUMNS.items():
            if table not in tables:
                continue
            existing = {c['name'] for c in inspector.get_columns(table)}
            for name, ddl in columns.items():
                if name not in existing:
                    connection.execute(text(
                        f'ALTER TABLE {table} ADD COLUMN {name} {ddl}'))
                    logger.info('Added column %s.%s', table, name)


# Indexes added after the tables first shipped (issue #98);
# create_all only creates them on fresh tables.
_INDEXES = {
    'battle_result': {
        'ix_battle_result_status_robot_1': '(status, robot_1)',
        'ix_battle_result_status_robot_2': '(status, robot_2)',
        'ix_battle_result_status_created': '(status, created_at)',
        'ix_battle_result_champ_status': '(championship_id, status)',
    },
    'public_ladder_entry': {
        'ix_public_ladder_entry_ladder_active': '(ladder, active)',
    },
}


def _add_missing_indexes():
    inspector = inspect(db.engine)
    tables = set(inspector.get_table_names())
    with db.engine.begin() as connection:
        for table, indexes in _INDEXES.items():
            if table not in tables:
                continue
            existing = {i['name']
                        for i in inspector.get_indexes(table)}
            for name, columns in indexes.items():
                if name not in existing:
                    connection.execute(text(
                        f'CREATE INDEX {name} ON {table} {columns}'))
                    logger.info('Added index %s on %s', name, table)
