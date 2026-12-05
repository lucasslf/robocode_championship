import logging
import threading
import time
from datetime import datetime, timezone
from uuid import UUID

from robot_service.data.events import ChampionshipEvent
from robot_service.infra.event_signing import verify_event
from robot_service.infra.kafka import championship_message_sender
from robot_service.utils.serializer import loads
from robot_service.service import robot

logger = logging.getLogger(__name__)


class ChampionshipKafkaConsumer(threading.Thread):
    daemon = True

    # Poison-message policy: bounded retries, then skip+log.
    MAX_MESSAGE_ATTEMPTS = 3
    INITIAL_BACKOFF_SECONDS = 1.0
    MAX_BACKOFF_SECONDS = 60.0

    def __init__(self, kafka_consumer, app, consumer_factory=None,
                 sleep_fn=time.sleep):
        self._app = app
        logger.info('Starting consumer')
        self._consumer = kafka_consumer
        # Supervisor recreates the consumer on restart when a
        # factory is wired (prod); tests inject a finite iterable.
        self._consumer_factory = consumer_factory
        self._sleep = sleep_fn
        self._stop_event = threading.Event()
        self._health = {
            'started_at': None,
            'last_message_at': None,
            'last_error_at': None,
            'last_error': None,
            'messages_processed': 0,
            'messages_skipped': 0,
            'restarts': 0,
        }
        super(ChampionshipKafkaConsumer, self).__init__()

    def stop(self):
        self._stop_event.set()

    def health_snapshot(self):
        snapshot = dict(self._health)
        snapshot['alive'] = self.is_alive()
        return snapshot

    def run(self):
        # Supervised loop (adversarial review 2026-12-04): one bad
        # message must never kill this thread silently. Per-message
        # failures retry bounded times then skip; loop-level
        # failures restart with exponential backoff. The whole
        # record (not just .value) travels through, so handle_message
        # can verify the signature headers (issue #83).
        self._health['started_at'] = _now_iso()
        backoff = self.INITIAL_BACKOFF_SECONDS
        while not self._stop_event.is_set():
            try:
                for message in self._consumer:
                    if self._stop_event.is_set():
                        break
                    self._process_with_retries(message)
                    backoff = self.INITIAL_BACKOFF_SECONDS
                if self._consumer_factory is None:
                    # Finite iterable (tests) or no way to recreate:
                    # iterator exhausted means we are done.
                    break
                raise RuntimeError('consumer iterator exhausted')
            except Exception as ex:
                if self._stop_event.is_set():
                    break
                self._health['restarts'] += 1
                self._health['last_error_at'] = _now_iso()
                self._health['last_error'] = repr(ex)
                logger.exception(
                    'Championship consumer loop failed; restarting '
                    'in %.1fs', backoff)
                self._sleep(backoff)
                backoff = min(self.MAX_BACKOFF_SECONDS, backoff * 2)
                if self._consumer_factory is not None:
                    try:
                        self._consumer = self._consumer_factory()
                    except Exception:
                        logger.exception(
                            'Failed to recreate championship consumer')

    def _process_with_retries(self, message):
        self._health['last_message_at'] = _now_iso()
        for attempt in range(1, self.MAX_MESSAGE_ATTEMPTS + 1):
            try:
                self.handle_message(message)
                self._health['messages_processed'] += 1
                return
            except Exception as ex:
                self._health['last_error_at'] = _now_iso()
                self._health['last_error'] = repr(ex)
                if attempt < self.MAX_MESSAGE_ATTEMPTS:
                    logger.exception(
                        'Failed to handle championship message '
                        '(attempt %d/%d); retrying',
                        attempt, self.MAX_MESSAGE_ATTEMPTS)
                    self._sleep(self.INITIAL_BACKOFF_SECONDS)
                else:
                    self._health['messages_skipped'] += 1
                    logger.exception(
                        'Skipping poison championship message after '
                        '%d attempts: %r',
                        self.MAX_MESSAGE_ATTEMPTS, message.value)

    def handle_message(self, message):
        # Verify signature before trusting the payload (#83).
        try:
            payload = loads(message.value.decode('utf-8'))
        except Exception:
            logger.warning('REJECTED championship event: '
                           'undecodable payload')
            return
        if not isinstance(payload, dict):
            logger.warning('REJECTED championship event: '
                           'payload is not an object')
            return
        if not verify_event(payload.get('event'), message.value,
                            message.headers):
            return
        logger.info(f'Championship event received {payload}')
        if payload.get('event') == 'ChampionshipCreated':
            with self._app.app_context():
                self._handle_championship_created(payload)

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


def _now_iso():
    return datetime.now(timezone.utc).isoformat()
