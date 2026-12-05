"""Unclaimed/legacy prep: robot.author_name (original author).

Nullable: ordinary uploads leave it null (owner is the author);
legacy imports record the original author so attribution is clear
while a robot is unclaimed. See docs/unclaimed-legacy.md.
Idempotent like the baseline: fresh databases already get the
column from create_all/schema.sql.
"""
from alembic import op
from sqlalchemy import inspect, text
revision = '0002'
down_revision = '0001'
branch_labels = None
depends_on = None


def upgrade():
    bind = op.get_bind()
    inspector = inspect(bind)
    if 'robot' not in inspector.get_table_names():
        return
    existing = {c['name'] for c in inspector.get_columns('robot')}
    if 'author_name' not in existing:
        bind.execute(text(
            'ALTER TABLE robot ADD COLUMN author_name varchar(128) NULL'))


def downgrade():
    raise RuntimeError('author_name migration has no downgrade')
