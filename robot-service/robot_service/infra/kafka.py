import logging
import os

from kafka import KafkaProducer, KafkaConsumer
from lazy_object_proxy.simple import Proxy


from robot_service.infra.event_signing import sign_headers
from robot_service.utils.serializer import dumps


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
# failures vanished (a lost ChampionshipValidated left a ladder
# stuck pending with no error anywhere). Producers now require acks
# from all in-sync replicas, retry transient failures in-order (max
# one in flight, so retries cannot reorder), and send() blocks on
# the delivery future so failures raise to the caller (request
# handler, or the consumer's supervised retry).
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


class _AwaitingProducer(KafkaProducer):
    topic = None

    def __init__(self):
        super().__init__(
            bootstrap_servers=_bootstrap_servers(),
            **_PRODUCER_CONFIG,
        )

    def send(self, value):
        payload = dumps(value).encode('utf-8')
        future = super().send(self.topic, value=payload,
                              headers=sign_headers(payload))
        return _await_delivery(
            future, getattr(value, 'event', type(value).__name__))


class RobotKafkaProducer(_AwaitingProducer):
    topic = 'robot-championship.robots'


class ChampionshipKafkaProducer(_AwaitingProducer):
    topic = 'robot-championship.championships'


robot_message_sender = Proxy(RobotKafkaProducer)


championship_message_sender = Proxy(ChampionshipKafkaProducer)


# The running consumer, for the /health route's liveness report.
active_consumer = None


def _make_championship_consumer():
    return KafkaConsumer(
        'robot-championship.championships',
        bootstrap_servers=_bootstrap_servers(),
        group_id='robot-service'
    )


def init_message_listening(app):
    global active_consumer
    from robot_service.messaging.championship import ChampionshipKafkaConsumer
    logger.info('Initializing message listening')
    championship_event_consumer = ChampionshipKafkaConsumer(
        _make_championship_consumer(), app,
        consumer_factory=_make_championship_consumer)
    active_consumer = championship_event_consumer
    championship_event_consumer.start()
