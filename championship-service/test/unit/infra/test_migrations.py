import os
import pytest
from sqlalchemy import create_engine, inspect, text
from championship_service.infra.migrate import run_migrations

def _upgrade_old_schema(engine):
    with engine.begin() as conn:
        for table in ('battle_result', 'public_ladder_entry',
                      'championship_projection', 'alembic_version'):
            conn.execute(text(f'DROP TABLE IF EXISTS {table}'))
        conn.execute(text(
            'CREATE TABLE championship_projection '
            '(id VARCHAR(36) PRIMARY KEY, status VARCHAR(32))'))
        conn.execute(text(
            'CREATE TABLE battle_result (id VARCHAR(36) PRIMARY KEY, '
            'status VARCHAR(32), robot_1 VARCHAR(36), '
            'robot_2 VARCHAR(36), created_at DATETIME, '
            'championship_id VARCHAR(36))'))
        conn.execute(text(
            'CREATE TABLE public_ladder_entry (id VARCHAR(36) PRIMARY KEY, '
            'ladder VARCHAR(32), active BOOLEAN)'))
        conn.execute(text(
            "INSERT INTO championship_projection (id, status) "
            "VALUES ('old-1', 'finished')"))
    run_migrations(engine)
    run_migrations(engine)
    proj = {c['name'] for c in inspect(engine).get_columns(
        'championship_projection')}
    assert {'entries', 'kind', 'winner_robot_name'} <= proj
    battle = {c['name'] for c in inspect(engine).get_columns('battle_result')}
    assert {'ladder_contexts', 'rounds', 'attempts',
            'failure_reason', 'next_retry_at',
            'last_attempt_at'} <= battle
    entry = {c['name'] for c in inspect(engine).get_columns(
        'public_ladder_entry')}
    assert {'jar_sha256', 'author_name'} <= entry
    battle_idx = {i['name'] for i in inspect(engine).get_indexes(
        'battle_result')}
    assert {'ix_battle_result_status_robot_1',
            'ix_battle_result_status_robot_2',
            'ix_battle_result_status_created',
            'ix_battle_result_champ_status'} <= battle_idx
    entry_idx = {i['name'] for i in inspect(engine).get_indexes(
        'public_ladder_entry')}
    assert 'ix_public_ladder_entry_ladder_active' in entry_idx
    assert 'dead_letter_message' in inspect(engine).get_table_names()
    agent = {c['name'] for c in inspect(engine).get_columns(
        'agent_battle_request')}
    assert {'battle_id', 'owner_id', 'idempotency_key',
            'request_fingerprint', 'rounds'} <= agent
    with engine.connect() as conn:
        assert conn.execute(text(
            "SELECT status FROM championship_projection "
            "WHERE id='old-1'")).scalar() == 'finished'
        assert conn.execute(text(
            'SELECT version_num FROM alembic_version')).scalar() == '0005'

def test_upgrade_old_schema_sqlite(tmp_path):
    _upgrade_old_schema(create_engine('sqlite:///' + str(tmp_path / 'old.db')))

@pytest.mark.skipif(not os.environ.get('MIGRATION_TEST_MYSQL_URL'),
                    reason='MySQL upgrade test runs in CI')
def test_upgrade_old_schema_mysql():
    _upgrade_old_schema(create_engine(
        os.environ['MIGRATION_TEST_MYSQL_URL'] + '_championship'))
