import os
import uuid

from flask_sqlalchemy import SQLAlchemy
from sqlalchemy.types import TypeDecorator, VARBINARY

db = SQLAlchemy()


def touch_lock(model, pk, column):
    """Lock one anchor row for the rest of the transaction.

    Quota check-then-act (count robots/versions/keys, then insert)
    is only atomic if concurrent requests for the same owner
    serialize between the count and the commit. Locking the owner's
    user row (or the robot row) does that: on MySQL the UPDATE
    takes the row lock, and on SQLite -- where SELECT ... FOR
    UPDATE is a no-op -- the UPDATE takes the database write lock.
    The UPDATE assigns the column to itself, so it changes nothing;
    rowcount is therefore meaningless (MySQL counts changed rows)
    and existence is verified with a locking read instead.

    The caller must roll back first so this UPDATE is the
    transaction's first statement: a snapshot established by an
    earlier read (auth lookup) would not see a concurrent upload
    that committed while this request waited for the lock. Returns
    False when the anchor row does not exist. The lock is released
    by the caller's commit/rollback, which must be the commit that
    persists the quota-counted row.
    """
    db.session.execute(
        db.update(model)
        .where(model.id == pk)
        .values({column: getattr(model, column)}))
    return db.session.execute(
        db.select(model.id).where(model.id == pk).with_for_update()
    ).scalar_one_or_none() is not None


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
