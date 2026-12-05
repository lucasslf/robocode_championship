"""Baseline: current schema, idempotent for pre-Alembic databases."""
from alembic import op
from sqlalchemy import inspect, text
revision = '0001'
down_revision = None
branch_labels = None
depends_on = None
_NEW_COLUMNS = {
    'championship_projection': {
        'entries': 'JSON', 'participant_owner_ids': 'JSON',
        'battles_per_pairing': 'INTEGER NOT NULL DEFAULT 1',
        'kind': "VARCHAR(16) NOT NULL DEFAULT 'championship'",
        'format': 'VARCHAR(32)', 'winner_entry_id': 'VARCHAR(36)',
        'winner_robot_name': 'VARCHAR(255)', 'winner_version_label': 'VARCHAR(64)'},
    'public_ladder_entry': {'jar_sha256': 'VARCHAR(64)'},
    'battle_result': {
        'ladder_contexts': 'JSON', 'robot_1_version_id': 'VARCHAR(36)',
        'robot_2_version_id': 'VARCHAR(36)', 'rounds': 'INTEGER'},
}
def upgrade():
    bind = op.get_bind()
    from championship_service.infra.db import db
    from championship_service.domain import public_ladders, results  # noqa: F401
    db.metadata.create_all(bind=bind)
    inspector = inspect(bind)
    tables = set(inspector.get_table_names())
    for table, columns in _NEW_COLUMNS.items():
        if table not in tables:
            continue
        existing = {c['name'] for c in inspector.get_columns(table)}
        for name, ddl in columns.items():
            if name not in existing:
                bind.execute(text(f'ALTER TABLE {table} ADD COLUMN {name} {ddl}'))
def downgrade():
    raise RuntimeError('baseline migration has no downgrade')
