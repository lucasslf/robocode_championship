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
    # create_all never alters existing tables.
    from robot_service.infra.db import db
    db.create_all()
    from robot_service.service.auth import seed_admin_from_env
    seed_admin_from_env()
    init_message_listening(app)
