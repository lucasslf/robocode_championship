"""Private-ladder battle retry: attempt/failure state on battle_result.

Idempotent like the baseline: fresh databases already get the
columns from create_all (the model carries them).
"""
from alembic import op
from sqlalchemy import inspect, text
revision = '0004'
down_revision = '0003'
branch_labels = None
depends_on = None
_COLUMNS = {
    'attempts': 'INTEGER NOT NULL DEFAULT 1',
    'failure_reason': 'VARCHAR(64)',
    'next_retry_at': 'DATETIME',
    'last_attempt_at': 'DATETIME',
}
def upgrade():
    bind = op.get_bind()
    inspector = inspect(bind)
    if 'battle_result' not in inspector.get_table_names():
        return
    existing = {c['name'] for c in inspector.get_columns('battle_result')}
    for name, ddl in _COLUMNS.items():
        if name not in existing:
            bind.execute(text(
                f'ALTER TABLE battle_result ADD COLUMN {name} {ddl}'))
def downgrade():
    raise RuntimeError('battle retry migration has no downgrade')
