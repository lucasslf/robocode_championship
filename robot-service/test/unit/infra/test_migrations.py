import os
import pytest
from sqlalchemy import create_engine, inspect, text
from robot_service.infra.migrate import run_migrations

def _upgrade_old_schema(engine):
    with engine.begin() as conn:
        conn.execute(text('DROP TABLE IF EXISTS robot_version'))
        conn.execute(text('DROP TABLE IF EXISTS robot'))
        conn.execute(text('DROP TABLE IF EXISTS alembic_version'))
        conn.execute(text(
            'CREATE TABLE robot (id BLOB PRIMARY KEY, '
            'name VARCHAR(64), file_name VARCHAR(64))'
            if engine.dialect.name == 'sqlite' else
            'CREATE TABLE robot (id varbinary(16) PRIMARY KEY, '
            'name varchar(64), file_name varchar(64) NOT NULL)'))
        conn.execute(text(
            'CREATE TABLE robot_version (id BLOB PRIMARY KEY, '
            'file_name VARCHAR(128))'
            if engine.dialect.name == 'sqlite' else
            'CREATE TABLE robot_version (id varbinary(16) PRIMARY KEY, '
            'file_name varchar(128))'))
        conn.execute(text(
            'CREATE TABLE "user" (id BLOB PRIMARY KEY, '
            'username VARCHAR(32))'
            if engine.dialect.name == 'sqlite' else
            'CREATE TABLE user (id varbinary(16) PRIMARY KEY, '
            'username varchar(32))'))
        conn.execute(text(
            'CREATE TABLE api_key (id BLOB PRIMARY KEY, '
            'name VARCHAR(64))'
            if engine.dialect.name == 'sqlite' else
            'CREATE TABLE api_key (id varbinary(16) PRIMARY KEY, '
            'name varchar(64))'))
        conn.execute(text(
            "INSERT INTO robot (id, name, file_name) "
            "VALUES (X'00112233445566778899aabbccddeeff', 'OldBot', 'old.jar')"
            if engine.dialect.name == 'mysql' else
            "INSERT INTO robot (id, name, file_name) "
            "VALUES (x'00112233445566778899aabbccddeeff', 'OldBot', 'old.jar')"))
    run_migrations(engine)
    run_migrations(engine)  # at head: no-op
    columns = {c['name'] for c in inspect(engine).get_columns('robot')}
    assert {'owner_id', 'ai_built', 'ladder_participation',
            'private_ladder_allowed', 'created_at',
            'deleted_at', 'author_name', 'author_markdown'} <= columns
    version_columns = {c['name'] for c in
                       inspect(engine).get_columns('robot_version')}
    assert {'jar_sha256', 'upload_actor_id',
            'upload_idempotency_key',
            'upload_fingerprint',
            'language', 'runtime',
            'protocol_version'} <= version_columns
    # Auth hardening columns (#94).
    user_columns = {c['name'] for c in inspect(engine).get_columns('user')}
    assert {'token_version', 'github_id', 'github_login'} <= user_columns
    key_columns = {c['name'] for c in inspect(engine).get_columns('api_key')}
    assert {'scopes', 'expires_at'} <= key_columns
    with engine.connect() as conn:
        assert conn.execute(text(
            "SELECT name FROM robot WHERE name='OldBot'")).scalar() == 'OldBot'
        assert conn.execute(text(
            'SELECT version_num FROM alembic_version')).scalar() == '0006'

def test_upgrade_old_schema_sqlite(tmp_path):
    _upgrade_old_schema(create_engine('sqlite:///' + str(tmp_path / 'old.db')))

@pytest.mark.skipif(not os.environ.get('MIGRATION_TEST_MYSQL_URL'),
                    reason='MySQL upgrade test runs in CI')
def test_upgrade_old_schema_mysql():
    _upgrade_old_schema(create_engine(
        os.environ['MIGRATION_TEST_MYSQL_URL'] + '_robot'))
