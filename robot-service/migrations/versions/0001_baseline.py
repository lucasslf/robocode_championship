"""Baseline: current schema, idempotent for pre-Alembic databases."""
from alembic import op
from sqlalchemy import inspect, text
revision = '0001'
down_revision = None
branch_labels = None
depends_on = None
_COLUMNS = {
    'owner_id': ('varbinary(16) NULL', 'BLOB'),
    'ai_built': ('tinyint(1) NOT NULL DEFAULT 0', 'BOOLEAN NOT NULL DEFAULT 0'),
    'ladder_participation': ('tinyint(1) NOT NULL DEFAULT 1', 'BOOLEAN NOT NULL DEFAULT 1'),
    'private_ladder_allowed': ('tinyint(1) NOT NULL DEFAULT 1', 'BOOLEAN NOT NULL DEFAULT 1'),
    'created_at': ('datetime NULL', 'DATETIME'),
    'deleted_at': ('datetime NULL', 'DATETIME'),
}
def upgrade():
    bind = op.get_bind()
    from robot_service.infra.db import db
    from robot_service.domain import account, robot  # noqa: F401
    db.metadata.create_all(bind=bind)
    inspector = inspect(bind)
    tables = set(inspector.get_table_names())
    if 'robot_version' in tables:
        existing = {c['name'] for c in inspector.get_columns('robot_version')}
        if 'jar_sha256' not in existing:
            bind.execute(text('ALTER TABLE robot_version ADD COLUMN jar_sha256 varchar(64) NULL'))
    # Auth hardening columns (#94) on pre-existing tables;
    # create_all above covers fresh databases.
    for table, columns in {
            'user': {'token_version': 'INTEGER NOT NULL DEFAULT 0'},
            'api_key': {'scopes': 'VARCHAR(255) NULL',
                        'expires_at': 'DATETIME NULL'}}.items():
        if table not in tables:
            continue
        existing = {c['name'] for c in inspector.get_columns(table)}
        for name, ddl in columns.items():
            if name not in existing:
                bind.execute(text(
                    f'ALTER TABLE `{table}` ADD COLUMN {name} {ddl}'))
    if 'robot' not in tables:
        return
    existing = {c['name'] for c in inspector.get_columns('robot')}
    dialect = bind.dialect.name
    for name, (mysql_ddl, sqlite_ddl) in _COLUMNS.items():
        if name not in existing:
            ddl = mysql_ddl if dialect == 'mysql' else sqlite_ddl
            bind.execute(text(f'ALTER TABLE robot ADD COLUMN {name} {ddl}'))
    if dialect == 'mysql':
        bind.execute(text('ALTER TABLE robot MODIFY file_name varchar(128) NOT NULL'))
        indexes = {i['name'] for i in inspector.get_indexes('robot')}
        if 'uq_name' in indexes:
            bind.execute(text('ALTER TABLE robot DROP INDEX uq_name'))
        fks = {fk['name'] for fk in inspector.get_foreign_keys('robot')}
        if 'fk_robot_owner' not in fks and 'user' in tables:
            bind.execute(text('ALTER TABLE robot ADD CONSTRAINT fk_robot_owner FOREIGN KEY (owner_id) REFERENCES user (id)'))
def downgrade():
    raise RuntimeError('baseline migration has no downgrade')
