"""Lightweight startup migration for the robot table (app slice 2).

db.create_all() creates missing tables (robot_version) but never
alters existing ones, so databases created before slice 2 lack the
ownership columns. Add any missing column idempotently. This is a
stopgap until a real migration tool (Alembic) is adopted; it only
adds columns with safe defaults and never drops or rewrites data.
"""

import logging

from sqlalchemy import inspect, text

logger = logging.getLogger(__name__)

# column -> (mysql DDL, sqlite DDL)
_COLUMNS = {
    'owner_id': ('varbinary(16) NULL', 'BLOB'),
    'ai_built': ('tinyint(1) NOT NULL DEFAULT 0',
                 'BOOLEAN NOT NULL DEFAULT 0'),
    'ladder_participation': ('tinyint(1) NOT NULL DEFAULT 1',
                             'BOOLEAN NOT NULL DEFAULT 1'),
    'private_ladder_allowed': ('tinyint(1) NOT NULL DEFAULT 1',
                               'BOOLEAN NOT NULL DEFAULT 1'),
    'created_at': ('datetime NULL', 'DATETIME'),
    'deleted_at': ('datetime NULL', 'DATETIME'),
}


# Auth hardening columns (#94): table -> column -> DDL (same both
# dialects). Existing API keys keep null scopes (= default scope)
# and null expiry; new keys always get both.
_AUTH_COLUMNS = {
    'user': {
        'token_version': 'INTEGER NOT NULL DEFAULT 0',
    },
    'api_key': {
        'scopes': 'VARCHAR(255) NULL',
        'expires_at': 'DATETIME NULL',
    },
}


def ensure_robot_columns(engine):
    inspector = inspect(engine)
    tables = inspector.get_table_names()
    for table, columns in _AUTH_COLUMNS.items():
        if table not in tables:
            continue
        existing = {c['name'] for c in inspector.get_columns(table)}
        with engine.begin() as conn:
            for name, ddl in columns.items():
                if name not in existing:
                    conn.execute(text(
                        f'ALTER TABLE `{table}` ADD COLUMN {name} {ddl}'))
                    logger.info('Added %s.%s column', table, name)
    # Battle-runner slice 3: jar hash on robot_version (existing
    # rows stay null until the startup backfill re-hashes them).
    if 'robot_version' in inspector.get_table_names():
        existing = {c['name']
                    for c in inspector.get_columns('robot_version')}
        if 'jar_sha256' not in existing:
            with engine.begin() as conn:
                conn.execute(text(
                    'ALTER TABLE robot_version '
                    'ADD COLUMN jar_sha256 varchar(64) NULL'))
            logger.info('Added robot_version.jar_sha256 column')
    if 'robot' not in inspector.get_table_names():
        return
    existing = {c['name'] for c in inspector.get_columns('robot')}
    dialect = engine.dialect.name
    with engine.begin() as conn:
        for name, (mysql_ddl, sqlite_ddl) in _COLUMNS.items():
            if name in existing:
                continue
            ddl = mysql_ddl if dialect == 'mysql' else sqlite_ddl
            conn.execute(text(
                f'ALTER TABLE robot ADD COLUMN {name} {ddl}'))
            logger.info('Added robot.%s column', name)
        if dialect == 'mysql':
            # Widen file_name for unique stored names; drop the old
            # global name uniqueness (now per-owner, in the service).
            conn.execute(text(
                'ALTER TABLE robot MODIFY file_name varchar(128) NOT NULL'))
            indexes = {i['name'] for i in inspector.get_indexes('robot')}
            if 'uq_name' in indexes:
                conn.execute(text('ALTER TABLE robot DROP INDEX uq_name'))
            fks = {fk['name'] for fk in
                   inspector.get_foreign_keys('robot')}
            if 'fk_robot_owner' not in fks and 'user' in \
                    inspector.get_table_names():
                conn.execute(text(
                    'ALTER TABLE robot ADD CONSTRAINT fk_robot_owner '
                    'FOREIGN KEY (owner_id) REFERENCES user (id)'))
