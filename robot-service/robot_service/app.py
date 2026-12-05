import logging

from flask import Flask

from robot_service.infra.db import init_db
from robot_service.infra.kafka import init_message_listening

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

logger.info('Starting')

app = Flask(__name__)

app.config['UPLOADED_ROBOTS_DEST'] = '/var/files/'

init_db(app)


with app.app_context():
    from robot_service.infra.web import init_web
    init_web(app)
    # Create any missing tables (accounts tables on existing databases;
    # fresh databases also get them from db/entrypoint/schema.sql).
    # create_all never alters existing tables. Compose starts services
    # without waiting for MySQL readiness, so retry instead of
    # crash-looping until the database accepts connections.
    import time

    from robot_service.infra.db import db
    from robot_service.infra.migrate import run_migrations
    from robot_service.service.auth import seed_admin_from_env
    from robot_service.service.robot import (
        backfill_missing_jar_hashes, sweep_orphan_robot_files)
    from sqlalchemy.exc import OperationalError
    for attempt in range(30):
        try:
            run_migrations(db.engine)
            # Slice 3: re-hash pre-existing jars so every version
            # carries a recorded SHA-256 for battle verification.
            backfill_missing_jar_hashes()
            # Orphan jars bypass the storage quota (#162).
            sweep_orphan_robot_files()
            seed_admin_from_env()
            break
        except OperationalError:
            # Only a not-yet-accepting database is retried (#163):
            # config/code errors used to be masked as "Database not
            # ready yet" for ~60s before surfacing.
            db.session.rollback()
            if attempt == 29:
                raise
            logger.info('Database not ready yet, retrying in 2s')
            time.sleep(2)
    init_message_listening(app)
