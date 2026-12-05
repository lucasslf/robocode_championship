"""Issue #150: robot-service producers await broker delivery
instead of fire-and-forget, so failures surface to callers."""
from unittest.mock import MagicMock, patch
from uuid import uuid4

import pytest

from robot_service.data.events import ChampionshipEvent
from robot_service.infra.kafka import (
    ChampionshipKafkaProducer, RobotKafkaProducer)


def _producer(cls):
    # Skip KafkaProducer.__init__ (no broker in unit tests); send()
    # only needs the class topic and the patched super().send.
    return cls.__new__(cls)


@pytest.mark.parametrize('cls,topic', [
    (RobotKafkaProducer, 'robot-championship.robots'),
    (ChampionshipKafkaProducer, 'robot-championship.championships'),
])
def test_send_awaits_delivery_future(cls, topic):
    future = MagicMock()
    future.get.return_value = 'metadata'
    with patch('robot_service.infra.kafka.KafkaProducer.send',
               return_value=future) as send:
        result = _producer(cls).send(
            ChampionshipEvent.championship_validated(uuid4()))
    assert result == 'metadata'
    assert send.call_args[0][0] == topic
    future.get.assert_called_once()
    assert future.get.call_args.kwargs['timeout'] > 0


def test_delivery_failure_raises_to_caller():
    future = MagicMock()
    future.get.side_effect = RuntimeError('delivery failed')
    with patch('robot_service.infra.kafka.KafkaProducer.send',
               return_value=future):
        with pytest.raises(RuntimeError, match='delivery failed'):
            _producer(ChampionshipKafkaProducer).send(
                ChampionshipEvent.championship_validated(uuid4()))
