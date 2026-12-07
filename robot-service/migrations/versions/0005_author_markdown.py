"""Author markdown page: robot.author_markdown (#224).

Nullable text; owner-edited via PATCH /robots/<id>, rendered
sanitized by the web tier. Idempotent like the other migrations.
"""
from alembic import op
from sqlalchemy import inspect, text

revision = '0005'
down_revision = '0004'
branch_labels = None
depends_on = None


def upgrade():
    bind = op.get_bind()
    inspector = inspect(bind)
    if 'robot' not in inspector.get_table_names():
        return
    existing = {c['name'] for c in inspector.get_columns('robot')}
    if 'author_markdown' not in existing:
        bind.execute(text(
            'ALTER TABLE robot ADD COLUMN author_markdown text NULL'))


def downgrade():
    raise RuntimeError('author_markdown migration has no downgrade')
