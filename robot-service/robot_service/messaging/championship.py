import logging
import threading
from uuid import UUID

from robot_service.data.events import ChampionshipEvent
from robot_service.infra.kafka import championship_message_sender
from robot_service.service import robot

logger = logging.getLogger(__name__)


class ChampionshipKafkaConsumer(threading.Thread):
    daemon = True

    def __init__(self, kafka_consumer, app):
        self._app = app
        logger.info('Starting consumer')
        self._consumer = kafka_consumer
        super(ChampionshipKafkaConsumer, self).__init__()

    def run(self):
        for message in self._consumer:
            message = message.value
            logger.info(f'Championship event received {message}')
            if 'event' in message and message['event'] == 'ChampionshipCreated':
                with self._app.app_context():
                    self._handle_championship_created(message)

    def _handle_championship_created(self, event):
        logger.info('Handling championship created')
        if 'championship_id' not in event:
            return
        championship_id = event['championship_id']
        if 'robots' not in event:
            logger.info('No Robot list, invalid championship')
            self._invalidate_championship(championship_id)
        else:
            robot_ids = event['robots']
            # Private ladders (slice 5) enter specific versions, so
            # two entries can be versions of one robot: count entries
            # for the minimum, distinct robots for existence.
            entries = event.get('entries') or []
            entry_count = len(entries) if entries else len(robot_ids)
            if entry_count < 2:
                logger.info('Only one Robot in list, invalid championship')
                self._invalidate_championship(championship_id)
            elif robot.check_robots_existence(
                    [UUID(robot_id) for robot_id in set(robot_ids)]):
                logger.info('Valid championship')
                self._validate_championship(championship_id)
            else:
                logger.info('Robots not found')
                self._invalidate_championship(championship_id)

    def _invalidate_championship(self, championship_id):
        championship_message_sender.send(
            ChampionshipEvent.championship_invalidated(championship_id)
        )

    def _validate_championship(self, championship_id):
        championship_message_sender.send(
            ChampionshipEvent.championship_validated(championship_id)
        )
