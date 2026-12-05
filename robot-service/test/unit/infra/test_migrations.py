from sqlalchemy import create_engine, inspect, text

from robot_service.infra.migrations import ensure_robot_columns


def test_adds_missing_columns_idempotently(tmp_path):
    engine = create_engine('sqlite:///' + str(tmp_path / 'old.db'))
    with engine.begin() as conn:
        conn.execute(text(
            'CREATE TABLE robot (id BLOB PRIMARY KEY, '
            'name VARCHAR(64), file_name VARCHAR(64))'))
        conn.execute(text(
            'CREATE TABLE robot_version (id BLOB PRIMARY KEY, '
            'file_name VARCHAR(128))'))
    ensure_robot_columns(engine)
    ensure_robot_columns(engine)  # second run is a no-op
    columns = {c['name'] for c in inspect(engine).get_columns('robot')}
    assert {'owner_id', 'ai_built', 'ladder_participation',
            'private_ladder_allowed', 'created_at',
            'deleted_at'} <= columns
    version_columns = {c['name'] for c in
                       inspect(engine).get_columns('robot_version')}
    assert 'jar_sha256' in version_columns
