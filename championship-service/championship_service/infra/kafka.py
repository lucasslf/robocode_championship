import logging
import os
from kafka import KafkaProducer, KafkaConsumer
from lazy_object_proxy.simple import Proxy


from championship_service.infra.event_signing import sign_headers
from championship_service.utils.serializer import dumps


logger = logging.getLogger(__name__)


def _bootstrap_servers():
    return os.environ.get(
        'KAFKA_BOOTSTRAP_SERVERS', 'robot-championship-kafka:9092')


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


def _partition_key(value):
    """Kafka key for an event, or None for the default partitioner.

    BattleCreated is keyed by battle_id so every attempt of one
    battle lands on the same battles-topic partition (and thus
    the same runner replica): the runner's attempt fencing and
    dedupe are per-process, and a retry delivered to a different
    replica than a still-queued original could run the battle
    twice. Lifecycle events stay unkeyed on their single-partition
    topic.
    """
    if getattr(value, 'event', None) == 'BattleCreated':
        return str(value.battle_id).encode('utf-8')
    return None


class ChampionshipKafkaProducer(KafkaProducer):
    def __init__(self):
        super().__init__(
            bootstrap_servers=_bootstrap_servers(),
            **_PRODUCER_CONFIG,
        )

    def send(self, value):
        # BattleCreated goes to its own partitioned topic (battle
        # runner slice 4) so runner replicas can split battles
        # across partitions. The shared championships topic stays
        # single-partition so lifecycle event ordering holds.
        # Everything else (including BattleFinished coming back)
        # stays on championships.
        topic = ('robot-championship.battles'
                 if getattr(value, 'event', None) == 'BattleCreated'
                 else 'robot-championship.championships')
        # Sign the exact payload bytes (issue #83); consumers
        # verify the headers before acting on the event.
        payload = dumps(value).encode('utf-8')
        future = super().send(topic, key=_partition_key(value),
                              value=payload,
                              headers=sign_headers(payload))
        return _await_delivery(
            future, getattr(value, 'event', type(value).__name__))


championship_message_sender = Proxy(ChampionshipKafkaProducer)


# The running listener, for the /health route's liveness report.
active_listener = None


def _make_championship_consumer():
    return KafkaConsumer(
        'robot-championship.championships',
        bootstrap_servers=_bootstrap_servers(),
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
    # Private-ladder battle retry sweeper; leader-locked, period
    # PRIVATE_LADDER_BATTLE_RETRY_INTERVAL_SECONDS (0 disables).
    from championship_service.domain.private_ladder_retries import (
        init_retry_loop)
    init_retry_loop(app, championship_message_sender)
