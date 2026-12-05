"""Upload idempotency: robot_version upload actor/key/fingerprint.

Optional Idempotency-Key on POST /robots/ and
POST /robots/<id>/versions (docs/agentic-cli.md): an agent retry
with the same key and payload replays the original robot/version
instead of duplicating it. Columns are nullable (uploads without
a key, e.g. the web UI, store nulls); the unique index scopes a
key to its authenticated uploader. Idempotent like the other
migrations: fresh databases already get the columns from
create_all/schema.sql.
"""
from alembic import op
from sqlalchemy import inspect, text

revision = '0003'
down_revision = '0002'
branch_labels = None
depends_on = None

_COLUMNS = {
    'upload_actor_id': 'varbinary(16) NULL',
    'upload_idempotency_key': 'varchar(128) NULL',
    'upload_fingerprint': 'varchar(64) NULL',
}
_INDEX = 'uq_robot_version_upload_idempotency'


def upgrade():
    bind = op.get_bind()
    inspector = inspect(bind)
    if 'robot_version' not in inspector.get_table_names():
        return
    existing = {c['name'] for c in inspector.get_columns('robot_version')}
    for name, ddl in _COLUMNS.items():
        if name not in existing:
            # SQLite (tests) has no varbinary; its type affinity
            # accepts the name, but keep the DDL portable anyway.
            if bind.dialect.name == 'sqlite' and 'varbinary' in ddl:
                ddl = 'blob NULL'
            bind.execute(text(
                f'ALTER TABLE robot_version ADD COLUMN {name} {ddl}'))
    indexes = {i['name'] for i in inspector.get_indexes('robot_version')}
    indexes.update(
        c['name'] for c in
        inspector.get_unique_constraints('robot_version'))
    # A fresh create_all/schema.sql database already has the
    # unique constraint under this name.
    if _INDEX not in indexes:
        bind.execute(text(
            f'CREATE UNIQUE INDEX {_INDEX} ON robot_version '
            '(upload_actor_id, upload_idempotency_key)'))


def downgrade():
    raise RuntimeError('upload idempotency migration has no downgrade')
