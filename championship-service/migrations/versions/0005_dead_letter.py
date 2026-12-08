"""Dead-letter table for poison Kafka messages (issue #252).

Idempotent like the other migrations: fresh databases already get
the table from the 0001 baseline create_all over current metadata.
"""
from alembic import op
from sqlalchemy import inspect

revision = '0005'
down_revision = '0004'
branch_labels = None
depends_on = None


def upgrade():
    bind = op.get_bind()
    if 'dead_letter_message' in inspect(bind).get_table_names():
        return
    from championship_service.domain.dead_letter import (
        DeadLetterMessage)
    DeadLetterMessage.__table__.create(bind=bind)


def downgrade():
    raise RuntimeError('dead letter migration has no downgrade')
