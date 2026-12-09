import logging
import os
import threading
import time
from datetime import datetime, timezone

from championship_service.data.events import (
    ChampionshipEvent, BattleEvent, decode_message,
    private_ladder_battle_id)
from championship_service.infra.event_signing import verify_event
from championship_service.utils.serializer import loads

# Consumer-side config bounds (issue #83): enforced regardless of
# producer, so even a signed-but-buggy/compromised producer cannot
# inject unbounded rounds or scores into the standings.
MAX_ROUNDS = 100
MAX_SCORE = 100_000
# Private-ladder shape caps, mirroring the API quotas
# (championship_api._check_ladder_quotas, same env overrides): a
# signed-but-buggy/compromised producer must not make this consumer
# emit an unbounded round-robin (issue #150 / security review #5).
MAX_ENTRIES = 32
MAX_BATTLES_PER_PAIRING = 10
MAX_BATTLES_PER_LADDER = 500

logger = logging.getLogger(__name__)


class ChampionshipKafkaListener(threading.Thread):
    daemon = True

    # Poison-message policy: bounded retries, then skip+log.
    MAX_MESSAGE_ATTEMPTS = 3
    INITIAL_BACKOFF_SECONDS = 1.0
    MAX_BACKOFF_SECONDS = 60.0

    def __init__(self, kafka_consumer, kafka_producer, app, recorder=None,
                 consumer_factory=None, sleep_fn=time.sleep,
                 dead_letter_fn=None):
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
        # Poison-message sink (#252); injected in tests, defaults
        # to the dead-letter table inside the app context.
        self._dead_letter_fn = dead_letter_fn
        self._stop_event = threading.Event()
        self._health = {
            'started_at': None,
            'last_message_at': None,
            'last_error_at': None,
            'last_error': None,
            'messages_processed': 0,
            'messages_skipped': 0,
            'messages_dead_lettered': 0,
            'last_dead_letter_at': None,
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
                    self._dead_letter(message, ex)
                    logger.exception(
                        'Skipping poison championship message after '
                        '%d attempts: %r',
                        self.MAX_MESSAGE_ATTEMPTS, message.value)

    def _dead_letter(self, message, error):
        """Persist a poison message (#252) instead of only logging.

        Never raises: a DLQ failure must not kill the consumer
        loop that just survived the poison message.
        """
        try:
            if self._dead_letter_fn is not None:
                self._dead_letter_fn(
                    message, error, self.MAX_MESSAGE_ATTEMPTS)
            else:
                from championship_service.domain.dead_letter import (
                    record_dead_letter)
                with self._app.app_context():
                    record_dead_letter(
                        message, error, self.MAX_MESSAGE_ATTEMPTS)
            self._health['messages_dead_lettered'] += 1
            self._health['last_dead_letter_at'] = _now_iso()
        except Exception:
            logger.exception(
                'ALERT dead_letter: failed to persist poison '
                'message: %r', getattr(message, 'value', message))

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
        recorded = None
        if self._recorder is not None:
            # Persist to the results read model (BattleFinished was
            # only logged before slice 4). record_event never raises.
            recorded = self._recorder(event)
        if 'ChampionshipStarted' == event.event and \
                getattr(recorded, 'status', None) == 'deleted':
            # Deleted before this Started was consumed (or replayed
            # after a janitor delete): do not emit its battles.
            logger.info(
                'Skipping battles for deleted championship %s',
                event.championship_id)
        elif 'ChampionshipStarted' == event.event and \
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
                for index in range(per_pairing):
                    battle_created = BattleEvent.battle_created(
                        # Deterministic id (issue #150): retrying or
                        # redelivering this ChampionshipStarted (or
                        # replaying a captured one) re-emits the same
                        # battle ids, which the recorder and
                        # battle-service dedupe. Pair ids are sorted
                        # so entry order cannot mint a second battle
                        # for the same pairing.
                        battle_id=private_ladder_battle_id(
                            event.championship_id,
                            pair[0]['entry_id'], pair[1]['entry_id'],
                            index),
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
                    recorded = None
                    if self._recorder is not None:
                        recorded = self._recorder(battle_created)
                    if getattr(recorded, 'status', None) in (
                            'finished', 'failed', 'retrying'):
                        # Replay of an old ChampionshipStarted: this
                        # battle already ran (finished/forfeit),
                        # exhausted its bounded retries (failed), or
                        # is owned by the retry sweeper (retrying).
                        # Re-emitting attempt 1 would rerun it once
                        # battle-service's in-process dedupe has
                        # forgotten the id (restart), overwrite the
                        # recorded result, or bypass the attempt cap.
                        logger.info(
                            'Skipping %s battle %s '
                            'from replayed ChampionshipStarted %s',
                            recorded.status, battle_created.battle_id,
                            event.championship_id)
                        continue
                    # Producer send awaits broker ack (issue #150):
                    # a failure here raises into the supervised
                    # retry, which re-emits the same deterministic
                    # ids for the pairings already sent.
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


def _env_cap(name, default):
    try:
        return max(1, int(os.environ.get(name, default)))
    except (TypeError, ValueError):
        return default


def _started_within_bounds(payload):
    entries = payload.get('entries')
    robots = payload.get('robots')
    if entries is not None and not isinstance(entries, list):
        return False
    if robots is not None and not isinstance(robots, list):
        return False
    entry_count = len(entries) if entries else len(robots or [])
    if entry_count > _env_cap('PRIVATE_LADDER_MAX_ENTRIES', MAX_ENTRIES):
        return False
    per_pairing = payload.get('battles_per_pairing') or 1
    if isinstance(per_pairing, bool) or not isinstance(per_pairing, int):
        return False
    if not 1 <= per_pairing <= _env_cap(
            'PRIVATE_LADDER_MAX_BATTLES_PER_PAIRING',
            MAX_BATTLES_PER_PAIRING):
        return False
    total = entry_count * (entry_count - 1) // 2 * per_pairing
    return total <= _env_cap(
        'PRIVATE_LADDER_MAX_BATTLES', MAX_BATTLES_PER_LADDER)


def _within_bounds(payload):
    if payload.get('event') == 'ChampionshipStarted':
        if not _started_within_bounds(payload):
            return False
    rounds = payload.get('rounds')
    if rounds is not None and not (
            isinstance(rounds, int) and 1 <= rounds <= MAX_ROUNDS):
        return False
    if payload.get('event') == 'BattleFailed':
        # Infra-before-start signal driving bounded private-ladder
        # retries: bound the attempt and the reason code so a
        # signed-but-buggy producer cannot schedule unbounded
        # retries or store arbitrary text as the visible reason.
        attempt = payload.get('attempt')
        if isinstance(attempt, bool) or not isinstance(attempt, int) \
                or not 1 <= attempt <= 10:
            return False
        reason = payload.get('failure_reason')
        if not isinstance(reason, str) or not reason \
                or len(reason) > 64 or not all(
                    char.islower() or char.isdigit() or char == '_'
                    for char in reason):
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
