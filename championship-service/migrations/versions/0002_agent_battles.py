"""Agent battle requests: budget ledger + idempotency (agentic CLI)."""
from alembic import op
from sqlalchemy import inspect

revision = '0002'
down_revision = '0001'
branch_labels = None
depends_on = None


def upgrade():
    bind = op.get_bind()
    # Fresh databases may already have the table: the 0001 baseline
    # create_all()s current metadata, which now includes this model.
    if 'agent_battle_request' in inspect(bind).get_table_names():
        return
    from championship_service.domain.agent_battles import (
        AgentBattleRequest)
    AgentBattleRequest.__table__.create(bind=bind)


def downgrade():
    raise RuntimeError('agent battle migration has no downgrade')
