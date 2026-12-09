"""GitHub OAuth identity: user.github_id/github_login (#270).

github_id (GitHub's stable numeric id) is unique; password_hash
becomes nullable for OAuth-only accounts. Idempotent like the
other migrations; MySQL ALTERs guarded by inspection.
"""
from alembic import op
from sqlalchemy import inspect, text

revision = '0006'
down_revision = '0005'
branch_labels = None
depends_on = None


def upgrade():
    bind = op.get_bind()
    inspector = inspect(bind)
    if 'user' not in inspector.get_table_names():
        return
    columns = {c['name']: c for c in inspector.get_columns('user')}
    if 'github_id' not in columns:
        bind.execute(text(
            'ALTER TABLE user ADD COLUMN github_id BIGINT NULL'))
    if 'github_login' not in columns:
        bind.execute(text(
            'ALTER TABLE user ADD COLUMN github_login '
            'VARCHAR(64) NULL'))
    indexes = {i['name'] for i in inspector.get_indexes('user')}
    uniques = {u['name'] for u in
               inspector.get_unique_constraints('user')}
    if 'uq_github_id' not in indexes | uniques:
        bind.execute(text(
            'CREATE UNIQUE INDEX uq_github_id ON user (github_id)'))
    # OAuth-only accounts have no password. SQLite cannot relax a
    # NOT NULL in place and fresh/test DBs come from the models;
    # MySQL (prod) can.
    if bind.dialect.name == 'mysql' and \
            not columns.get('password_hash', {}).get('nullable', True):
        bind.execute(text(
            'ALTER TABLE user MODIFY password_hash '
            'VARCHAR(255) NULL'))


def downgrade():
    raise RuntimeError('github_oauth migration has no downgrade')
