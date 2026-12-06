from robot_service.data.events import RobotEvent
from robot_service.domain.robot import Robot
from robot_service.infra.db import db
from robot_service.infra.kafka import robot_message_sender


class Repository:
    """Robot persistence. Soft-deleted robots are hidden from reads."""

    @classmethod
    def get(cls, robot_id=None):
        if robot_id:
            if not isinstance(robot_id, list):
                robot = db.session.get(Robot, robot_id)
                if robot is None or robot.deleted_at is not None:
                    return None
                return robot
            return db.session.execute(
                db.select(Robot).where(
                    Robot.id.in_(robot_id),
                    Robot.deleted_at.is_(None),
                )
            ).scalars().all()
        return cls.list()

    @classmethod
    def _live_query(cls, owner_id=None, ai_built=None):
        query = db.select(Robot).where(Robot.deleted_at.is_(None))
        if owner_id is not None:
            query = query.where(Robot.owner_id == owner_id)
        if ai_built is not None:
            query = query.where(Robot.ai_built == ai_built)
        return query

    @classmethod
    def count(cls, owner_id=None, ai_built=None):
        """Live robots matching the catalog filters (pagination
        total for GET /robots/)."""
        query = cls._live_query(owner_id=owner_id, ai_built=ai_built)
        return db.session.execute(
            db.select(db.func.count()).select_from(query.subquery())
        ).scalar_one()

    @classmethod
    def list(cls, owner_id=None, ai_built=None, limit=None, offset=0):
        """Live robots, owner/ai_built filtered in SQL (#163: the
        membership-sync hot path used to load every robot and
        filter in Python).

        Bounded pagination is applied in SQL, not by slicing a
        full in-memory list. Ordering is (created_at, id): the id
        tie-breaker keeps page boundaries stable when robots share
        a created_at timestamp."""
        query = cls._live_query(owner_id=owner_id, ai_built=ai_built)
        query = query.order_by(Robot.created_at, Robot.id)
        if limit is not None:
            query = query.limit(limit).offset(offset)
        elif offset:
            query = query.offset(offset)
        return db.session.execute(query).scalars().all()

    @classmethod
    def save(cls, robot, emit_created=True):
        try:
            db.session.add(robot)
            db.session.commit()
        except Exception:
            db.session.rollback()
            raise
        if emit_created:
            # Announce after commit: battle-service downloads the jar
            # from the URL in this event. Re-emitted when a new version
            # becomes active so it fetches the new jar.
            robot_message_sender.send(RobotEvent.robot_created(robot))

    @classmethod
    def commit(cls):
        try:
            db.session.commit()
        except Exception:
            db.session.rollback()
            raise
