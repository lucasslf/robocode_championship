from datetime import datetime, timezone
from unittest import TestCase
from unittest.mock import MagicMock
from uuid import uuid4


from championship_service.domain.championship import ChampionshipEventRepository
from championship_service.infra.kafka import ChampionshipKafkaProducer, ChampionshipKafkaConsumer


class TestChampionshipRepository(TestCase):

    def setUp(self) -> None:
        self.mock_kafka_consumer = MagicMock(spec=ChampionshipKafkaConsumer)
        self.mock_kafka_producer = MagicMock(spec=ChampionshipKafkaProducer)

    def test_repository_get_championship_pending(self):
        championship_id = uuid4()
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        name = 'Roborumble'
        events = [
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'championship_name': name,
                'robots': [str(r) for r in robots],
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipCreated'
            },
        ]
        self.mock_kafka_consumer.get_all_events.return_value = events
        repo = ChampionshipEventRepository(self.mock_kafka_consumer, None)
        c = repo.get(championship_id)
        assert c.current_state.status == 'pending'
        assert c.current_state.id == championship_id
        assert c.current_state.name == name
        assert c.current_state.robots == robots

    def test_repository_get_championship_ready(self):
        championship_id = uuid4()
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        name = 'Roborumble'
        events = [
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'championship_name': name,
                'robots': [str(r) for r in robots],
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipCreated'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipValidated'
            },
        ]
        self.mock_kafka_consumer.get_all_events.return_value = events
        repo = ChampionshipEventRepository(self.mock_kafka_consumer, None)
        c = repo.get(championship_id)
        assert c.current_state.status == 'validated'

    def test_repository_get_championship_invalid(self):
        championship_id = uuid4()
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        name = 'Roborumble'
        events = [
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'championship_name': name,
                'robots': [str(r) for r in robots],
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipCreated'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipInvalidated'
            },
        ]
        self.mock_kafka_consumer.get_all_events.return_value = events
        repo = ChampionshipEventRepository(self.mock_kafka_consumer, None)
        c = repo.get(championship_id)
        assert c.current_state.status == 'invalidated'

    def test_repository_get_championship_deleted(self):
        championship_id = uuid4()
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        name = 'Roborumble'
        events = [
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'championship_name': name,
                'robots': [str(r) for r in robots],
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipCreated'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipValidated'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipDeleted'
            },
        ]
        self.mock_kafka_consumer.get_all_events.return_value = events
        repo = ChampionshipEventRepository(self.mock_kafka_consumer, None)
        c = repo.get(championship_id)
        assert c.current_state.status == 'deleted'

    def test_repository_get_championship_started(self):
        championship_id = uuid4()
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        name = 'Roborumble'
        events = [
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'championship_name': name,
                'robots': [str(r) for r in robots],
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipCreated'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipValidated'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipStarted'
            },
        ]
        self.mock_kafka_consumer.get_all_events.return_value = events
        repo = ChampionshipEventRepository(self.mock_kafka_consumer, None)
        c = repo.get(championship_id)
        assert c.current_state.status == 'started'

    def test_repository_get_championship_finished(self):
        championship_id = uuid4()
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        name = 'Roborumble'
        events = [
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'championship_name': name,
                'robots': [str(r) for r in robots],
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipCreated'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipValidated'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipStarted'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipFinished'
            },
        ]
        self.mock_kafka_consumer.get_all_events.return_value = events
        repo = ChampionshipEventRepository(self.mock_kafka_consumer, None)
        c = repo.get(championship_id)
        assert c.current_state.status == 'finished'

    def test_repository_save_flushes_event_queue(self):
        championship_id = uuid4()
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        name = 'Roborumble'
        events = [
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'championship_name': name,
                'robots': [str(r) for r in robots],
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipCreated'
            },
            {
                'id': str(uuid4()),
                'championship_id': str(championship_id),
                'created_at': datetime.now(timezone.utc).isoformat(),
                'event': 'ChampionshipValidated'
            },
        ]
        self.mock_kafka_consumer.get_all_events.return_value = events
        repo = ChampionshipEventRepository(self.mock_kafka_consumer, self.mock_kafka_producer)
        c = repo.get(championship_id)
        c.start()
        repo.save(c)
        assert self.mock_kafka_producer.send.called
