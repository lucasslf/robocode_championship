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
        return db.session.execute(
            db.select(Robot).where(Robot.deleted_at.is_(None))
            .order_by(Robot.created_at)
        ).scalars().all()

    @classmethod
    def get_including_deleted(cls, robot_id):
        return db.session.get(Robot, robot_id)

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
