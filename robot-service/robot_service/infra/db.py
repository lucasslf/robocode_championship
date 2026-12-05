import os
import uuid

from flask_sqlalchemy import SQLAlchemy
from sqlalchemy.types import TypeDecorator, VARBINARY

db = SQLAlchemy()


def init_db(app):
    # DATABASE_URL is required (issue #103): no hardcoded dev
    # password fallback that could silently reach production.
    # docker-compose.yml sets a dev value; prod sets it from
    # .env secrets (docker-compose.prod.yml).
    url = os.environ.get('DATABASE_URL')
    if not url:
        raise RuntimeError('DATABASE_URL environment variable is required')
    app.config['SQLALCHEMY_DATABASE_URI'] = url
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
