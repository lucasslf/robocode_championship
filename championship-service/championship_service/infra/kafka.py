import logging
import os
from uuid import uuid4

from kafka import KafkaProducer, KafkaConsumer, TopicPartition
from lazy_object_proxy.simple import Proxy


from championship_service.infra.event_signing import verify_event, sign_headers
from championship_service.utils.serializer import dumps, loads


logger = logging.getLogger(__name__)

# Pre-signing Championship* lifecycle events already in the topic
# are still accepted by the replay path only (never the live
# listener), so existing private ladders keep working after this
# deploy. Battle* events are never accepted unsigned. Set
# EVENT_SIGNING_LEGACY_REPLAY=false once pre-signing ladders are
# gone to close even that.
_LEGACY_REPLAY_EVENTS = {
    'ChampionshipCreated', 'ChampionshipStarted',
    'ChampionshipFinished', 'ChampionshipDeleted',
    'ChampionshipValidated', 'ChampionshipInvalidated',
}


def _send_timeout_seconds():
    try:
        return max(1.0, float(os.environ.get(
            'KAFKA_SEND_TIMEOUT_SECONDS', '15')))
    except (TypeError, ValueError):
        return 15.0


# Issue #150: sends used to be fire-and-forget — async delivery
# failures vanished, so create/start returned 200 for events that
# never reached the broker and the scheduler left phantom pending
# records. Producers now require acks from all in-sync replicas,
# retry transient failures in-order (max one in flight, so retries
# cannot reorder), and send() blocks on the delivery future: a
# failure raises to the caller (API error the user can retry,
# scheduler phantom-record cleanup, consumer supervised retry).
_PRODUCER_CONFIG = dict(
    acks='all',
    retries=3,
    max_in_flight_requests_per_connection=1,
    request_timeout_ms=5000,
    retry_backoff_ms=200,
    max_block_ms=10000,
)


def _await_delivery(future, event_name):
    try:
        return future.get(timeout=_send_timeout_seconds())
    except Exception:
        logger.exception('Kafka delivery failed for %s', event_name)
        raise


class ChampionshipKafkaProducer(KafkaProducer):
    def __init__(self):
        super().__init__(
            bootstrap_servers='robot-championship-kafka:9092',
            **_PRODUCER_CONFIG,
        )

    def send(self, value):
        # BattleCreated goes to its own partitioned topic (battle
        # runner slice 4) so runner replicas can split battles
        # across partitions. The shared championships topic stays
        # single-partition: event ordering and the partition-0
        # replay below depend on it. Everything else (including
        # BattleFinished coming back) stays on championships.
        topic = ('robot-championship.battles'
                 if getattr(value, 'event', None) == 'BattleCreated'
                 else 'robot-championship.championships')
        # Sign the exact payload bytes (issue #83); consumers
        # verify the headers before acting on the event.
        payload = dumps(value).encode('utf-8')
        future = super().send(topic, value=payload,
                              headers=sign_headers(payload))
        return _await_delivery(
            future, getattr(value, 'event', type(value).__name__))


class ChampionshipKafkaConsumer(KafkaConsumer):
    def __init__(self):
        super().__init__(
            bootstrap_servers='robot-championship-kafka:9092',
            auto_offset_reset='earliest',
            group_id=str(uuid4()),
        )

        self.my_partition = TopicPartition('robot-championship.championships', 0)
        self.assigned_topic = [self.my_partition]
        self.assign(self.assigned_topic)

    def get_all_events(self):
        events = []
        self.seek_to_beginning(self.my_partition)
        for _ in range(10):
            msg_pack = self.poll(timeout_ms=0.05)
            for tp, messages in msg_pack.items():
                for message in messages:
                    event = _verified_replay_event(message)
                    if event is not None:
                        events.append(event)
        return events


def _verified_replay_event(message):
    try:
        event = loads(message.value.decode('utf-8'))
    except Exception:
        logger.warning('REJECTED replay event: undecodable payload')
        return None
    if verify_event(event.get('event'), message.value,
                    message.headers):
        return event
    if (event.get('event') in _LEGACY_REPLAY_EVENTS
            and os.environ.get(
                'EVENT_SIGNING_LEGACY_REPLAY', 'true') != 'false'):
        logger.warning(
            'Accepting unsigned legacy %s in replay only',
            event.get('event'))
        return event
    return None


championship_message_sender = Proxy(ChampionshipKafkaProducer)


def championship_event_one_time_consumer_factory():
    return ChampionshipKafkaConsumer()


# The running listener, for the /health route's liveness report.
active_listener = None


def _make_championship_consumer():
    return KafkaConsumer(
        'robot-championship.championships',
        bootstrap_servers='robot-championship-kafka:9092',
        group_id='championship-service'
    )


def init_championship_event_listening(app):
    global active_listener
    from championship_service.domain.results import record_event
    from championship_service.messaging.championship_event_handler import ChampionshipKafkaListener
    logger.info('Initializing message listening')
    championship_event_consumer = ChampionshipKafkaListener(
        _make_championship_consumer(),
        championship_message_sender, app, recorder=record_event,
        consumer_factory=_make_championship_consumer)
    active_listener = championship_event_consumer
    championship_event_consumer.start()
    # Public-ladder scheduler loop (slice 6); no-op unless
    # PUBLIC_LADDER_SCHEDULER_INTERVAL_SECONDS is set.
    from championship_service.domain.public_ladders import (
        init_scheduler_loop)
    init_scheduler_loop(app, championship_message_sender)
