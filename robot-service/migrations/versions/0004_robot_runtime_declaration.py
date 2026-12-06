"""Phase 1.5 runtime declaration on robot_version.

language/runtime/protocol_version (docs/phase-1.5-agentic.md):
per-version, additive, defaults are the Phase 1 robot
(java/jvm, no per-turn protocol), so existing rows and clients
are unchanged. Idempotent like the other migrations: fresh
databases already get the columns from create_all/schema.sql.
"""
from alembic import op
from sqlalchemy import inspect, text

revision = '0004'
down_revision = '0003'
branch_labels = None
depends_on = None

_COLUMNS = {
    'language': "varchar(32) NOT NULL DEFAULT 'java'",
    'runtime': "varchar(32) NOT NULL DEFAULT 'jvm'",
    'protocol_version': 'varchar(16) NULL',
}


def upgrade():
    bind = op.get_bind()
    inspector = inspect(bind)
    if 'robot_version' not in inspector.get_table_names():
        return
    existing = {c['name'] for c in inspector.get_columns('robot_version')}
    for name, ddl in _COLUMNS.items():
        if name not in existing:
            bind.execute(text(
                f'ALTER TABLE robot_version ADD COLUMN {name} {ddl}'))


def downgrade():
    raise RuntimeError(
        'robot runtime declaration migration has no downgrade')
