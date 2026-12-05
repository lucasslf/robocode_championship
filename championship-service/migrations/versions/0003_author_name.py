"""Unclaimed/legacy prep: public_ladder_entry.author_name.

Synced from robot-service so unclaimed legacy robots show clear
attribution in standings. See docs/unclaimed-legacy.md.
Idempotent like the baseline: fresh databases already get the
column from create_all.
"""
from alembic import op
from sqlalchemy import inspect, text
revision = '0003'
down_revision = '0002'
branch_labels = None
depends_on = None


def upgrade():
    bind = op.get_bind()
    inspector = inspect(bind)
    if 'public_ladder_entry' not in inspector.get_table_names():
        return
    existing = {c['name']
                for c in inspector.get_columns('public_ladder_entry')}
    if 'author_name' not in existing:
        bind.execute(text(
            'ALTER TABLE public_ladder_entry '
            'ADD COLUMN author_name VARCHAR(128)'))


def downgrade():
    raise RuntimeError('author_name migration has no downgrade')
