import logging
import threading
import time
from datetime import datetime, timezone

from championship_service.data.events import ChampionshipEvent, BattleEvent, decode_message
from championship_service.infra.event_signing import verify_event
from championship_service.utils.serializer import loads

# Consumer-side config bounds (issue #83): enforced regardless of
# producer, so even a signed-but-buggy/compromised producer cannot
# inject unbounded rounds or scores into the standings.
MAX_ROUNDS = 100
MAX_SCORE = 100_000

logger = logging.getLogger(__name__)


class ChampionshipKafkaListener(threading.Thread):
    daemon = True

    # Poison-message policy: bounded retries, then skip+log.
    MAX_MESSAGE_ATTEMPTS = 3
    INITIAL_BACKOFF_SECONDS = 1.0
    MAX_BACKOFF_SECONDS = 60.0

    def __init__(self, kafka_consumer, kafka_producer, app, recorder=None,
                 consumer_factory=None, sleep_fn=time.sleep):
        self._app = app
        logger.info('Starting consumer')
        self._consumer = kafka_consumer
        self._producer = kafka_producer
        # Results projection writer (slice 4); injected so unit tests
        # can run the handler without a database.
        self._recorder = recorder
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
        super(ChampionshipKafkaListener, self).__init__()

    def stop(self):
        self._stop_event.set()

    def health_snapshot(self):
        snapshot = dict(self._health)
        snapshot['alive'] = self.is_alive()
        return snapshot

    def run(self):
        # Supervised loop (adversarial review 2026-12-04): a bad
        # message or a dead consumer iterator must never kill this
        # thread silently — standings froze that way. Per-message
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
        # Verify the HMAC signature over the raw payload before
        # trusting anything in it (issue #83): forged/unsigned
        # BattleFinished must never reach the standings.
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
        if not _within_bounds(payload):
            logger.warning('REJECTED %s: config/result out of '
                           'bounds', payload.get('event'))
            return
        logger.info(f'Championship event received {payload}')
        event = decode_message(payload)
        if event:
            with self._app.app_context():
                self._handle_event(event)
    
    def _handle_event(self, event: ChampionshipEvent):
        logger.info(f'Handling {event}')
        if self._recorder is not None:
            # Persist to the results read model (BattleFinished was
            # only logged before slice 4). record_event never raises.
            self._recorder(event)
        if 'ChampionshipStarted' == event.event and \
                getattr(event, 'kind', None) != 'tournament':
            # Private ladders only; legacy tournament starts (feature
            # removed 2026-12-04) no longer emit battles.
            # Entries (slice 5) snapshot chosen versions: the battle's
            # robot ids are entry ids and the jar URLs travel with the
            # event so battle-service runs that exact version. Legacy
            # championships have no entries and behave as before.
            entries = event.entries or [
                {'entry_id': str(robot_id)} for robot_id in event.robots or []
            ]
            per_pairing = event.battles_per_pairing or 1
            for pair in _get_pairings(entries):
                for _ in range(per_pairing):
                    battle_created = BattleEvent.battle_created(
                        championship_id=event.championship_id,
                        robot_1=_entry_uuid(pair[0]),
                        robot_2=_entry_uuid(pair[1]),
                        robot_1_url=pair[0].get('url'),
                        robot_2_url=pair[1].get('url'),
                        robot_1_name=pair[0].get('robot_name'),
                        robot_2_name=pair[1].get('robot_name'),
                        robot_1_jar_sha256=pair[0].get('jar_sha256'),
                        robot_2_jar_sha256=pair[1].get('jar_sha256'),
                    )
                    # BattleCreated now travels on the battles
                    # topic, which this listener does not consume,
                    # so record the pending battle directly (the
                    # public-ladder path already does the same).
                    if self._recorder is not None:
                        self._recorder(battle_created)
                    self._producer.send(battle_created)
        if 'BattleFinished' == event.event:
            logger.info('-----------------battle result --------------')
            logger.info(event)
            logger.info('---------------------------------------------')


def _get_pairings(robots):
    pairs = []
    robot_count = len(robots)
    for i in range(robot_count):
        for j in range(i + 1, robot_count):
            pairs.append((robots[i], robots[j]))
    return pairs


def _entry_uuid(entry):
    from uuid import UUID
    return UUID(str(entry['entry_id']))


def _within_bounds(payload):
    rounds = payload.get('rounds')
    if rounds is not None and not (
            isinstance(rounds, int) and 1 <= rounds <= MAX_ROUNDS):
        return False
    if payload.get('event') == 'BattleFinished':
        for key in ('battle_result_robot_1', 'battle_result_robot_2'):
            result = payload.get(key)
            if not isinstance(result, dict):
                return False
            for field in ('score', 'survival', 'survival_bonus',
                          'bullet_damage', 'ram_damage', 'ram_bonus',
                          'firsts', 'seconds'):
                value = result.get(field)
                if value is None:
                    continue
                try:
                    number = float(value)
                except (TypeError, ValueError):
                    return False
                if not 0 <= number <= MAX_SCORE:
                    return False
    return True


def _now_iso():
    return datetime.now(timezone.utc).isoformat()
