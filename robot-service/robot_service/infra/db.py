import os
import uuid

from flask_sqlalchemy import SQLAlchemy
from sqlalchemy.types import TypeDecorator, VARBINARY

db = SQLAlchemy()


def init_db(app):
    # Production sets DATABASE_URL from .env secrets (see
    # docker-compose.prod.yml); the fallback matches the local-dev
    # compose database so `docker compose up` works out of the box.
    app.config['SQLALCHEMY_DATABASE_URI'] = os.environ.get(
        'DATABASE_URL',
        'mysql+pymysql://robot-service:robotsarecool'
        '@robot-service-db:3306/robot-service')
    db.init_app(app)


class UUID(TypeDecorator):
    """ A memory-efficient MySQL UUID-type. """

    impl = VARBINARY(16)

    cache_ok = True

    def process_bind_param(self, value, dialect):
        """ Emit the param in hex notation. """
        if isinstance(value, str) and value:
            value = uuid.UUID(value)
        return value.bytes if value else value

    def process_result_value(self, value, dialect):
        if value:
            assert len(value) == 16, "Expected 16 bytes, got %d" % len(value)
            return uuid.UUID(bytes=value)
        else:
            return None
