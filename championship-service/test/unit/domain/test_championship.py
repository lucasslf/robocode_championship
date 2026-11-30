from datetime import datetime, timezone
from unittest import TestCase
from uuid import uuid4


from championship_service.data.events import ChampionshipEvent
from championship_service.domain.championship import Championship


class TestChampionshipDomain(TestCase):

    def test_create_championship(self):
        championship_id = uuid4()
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        name = 'Roborumble'
        c = Championship.create(championship_id, name, robots)
        assert len(c.events) == 1
        assert c.events[0].event == 'ChampionshipCreated'
        assert c.events[0].robots == robots
        assert c.current_state.id == championship_id
        assert c.current_state.name == name
        assert c.current_state.status == 'pending'

    def test_domain_event_started(self):
        championship_id = uuid4()
        name = 'Roborumble'
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        event_list = [
            ChampionshipEvent.championship_created(championship_id, 'Roborumble', robots),
            ChampionshipEvent.decode(
                {
                    'id': str(uuid4()),
                    'championship_id': str(championship_id),
                    'created_at': datetime.now(timezone.utc).isoformat(),
                    'event': 'ChampionshipValidated'
                }
            ),
            ChampionshipEvent.championship_started(championship_id, robots)
        ]
        c = Championship(championship_id)
        for e in event_list:
            c.add_event(e)
        assert len(c.events) == 3
        assert c.events[0].event == 'ChampionshipCreated'
        assert c.events[1].event == 'ChampionshipValidated'
        assert c.events[2].event == 'ChampionshipStarted'
        assert c.current_state.status == 'started'

    def test_workflow(self):
        championship_id = uuid4()
        name = 'Roborumble'
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        event_list = [
            ChampionshipEvent.championship_created(championship_id, 'Roborumble', robots),
            ChampionshipEvent.decode(
                {
                    'id': str(uuid4()),
                    'championship_id': str(championship_id),
                    'created_at': datetime.now(timezone.utc).isoformat(),
                    'event': 'ChampionshipValidated'
                }
            ),
        ]
        c = Championship(championship_id)
        for e in event_list:
            c.add_event(e)
        assert len(c.events) == 2
        assert c.events[0].event == 'ChampionshipCreated'
        assert c.events[1].event == 'ChampionshipValidated'
        assert c.current_state.id == championship_id
        assert c.current_state.name == name
        assert c.current_state.status == 'ready'

    def test_workflow_invalid_championship(self):
        championship_id = uuid4()
        name = 'Roborumble'
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        event_list = [
            ChampionshipEvent.championship_created(championship_id, 'Roborumble', robots),
            ChampionshipEvent.decode(
                {
                    'id': str(uuid4()),
                    'championship_id': str(championship_id),
                    'created_at': datetime.now(timezone.utc).isoformat(),
                    'event': 'ChampionshipInvalidated'
                }
            ),
        ]
        c = Championship(championship_id)
        for e in event_list:
            c.add_event(e)
        assert len(c.events) == 2
        assert c.events[0].event == 'ChampionshipCreated'
        assert c.events[1].event == 'ChampionshipInvalidated'
        assert c.current_state.status == 'invalid'

    def test_start(self):
        championship_id = uuid4()
        name = 'Roborumble'
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        c = Championship.create(championship_id, name, robots)
        c.start()
        assert len(c.events) == 2
        assert c.events[0].event == 'ChampionshipCreated'
        assert c.events[1].event == 'ChampionshipStarted'
        assert c.events[1].created_at == datetime.now(timezone.utc).isoformat()
        assert c.current_state.status == 'started'

    def test_finish(self):
        championship_id = uuid4()
        name = 'Roborumble'
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        c = Championship.create(championship_id, name, robots)
        c.start()
        c.finish()
        assert len(c.events) == 3
        assert c.events[0].event == 'ChampionshipCreated'
        assert c.events[1].event == 'ChampionshipStarted'
        assert c.events[2].event == 'ChampionshipFinished'
        assert c.events[2].created_at == datetime.now(timezone.utc).isoformat()
        assert c.current_state.status == 'finished'

    def test_delete(self):
        championship_id = uuid4()
        name = 'Roborumble'
        robots = [uuid4(), uuid4(), uuid4(), uuid4(), uuid4()]
        c = Championship.create(championship_id, name, robots)
        c.delete()
        assert len(c.events) == 2
        assert c.events[0].event == 'ChampionshipCreated'
        assert c.events[1].event == 'ChampionshipDeleted'
        assert c.events[1].created_at == datetime.now(timezone.utc).isoformat()
        assert c.current_state.status == 'deleted'
