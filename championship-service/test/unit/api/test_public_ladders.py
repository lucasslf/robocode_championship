import base64
import hashlib
import json
import threading
import time
from datetime import timezone, timedelta
from uuid import uuid4

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey)
from cryptography.hazmat.primitives.serialization import (
    Encoding, PublicFormat)
from flask import Flask

from championship_service.api import public_ladders_api
from championship_service.data.events import BattleEvent
from championship_service.domain import public_ladders, results
from championship_service.domain.public_ladders import LadderConfig
from championship_service.infra.db import db, init_db
from championship_service.infra.web import init_web

# Test-only Ed25519 signing key; the service gets only the public
# half via AUTH_VERIFY_PUBLIC_KEY, exactly like production (#94).
_SIGNING_KEY = Ed25519PrivateKey.from_private_bytes(
    hashlib.sha256(b'robocode-test-signing-seed').digest())
PUBLIC_KEY = base64.urlsafe_b64encode(
    _SIGNING_KEY.public_key().public_bytes(
        Encoding.Raw, PublicFormat.Raw)).rstrip(b'=').decode()


@pytest.fixture()
def app(monkeypatch, tmp_path):
    # File-backed like prod: in-memory SQLite is per-connection,
    # so threaded requests would each see a different database.
    monkeypatch.setenv(
        'CHAMPIONSHIP_DATABASE_URL',
        'sqlite:///' + str(tmp_path / 't.db'))
    monkeypatch.setenv('AUTH_VERIFY_PUBLIC_KEY', PUBLIC_KEY)
    flask_app = Flask(__name__)
    init_db(flask_app)
    init_web(flask_app)
    with flask_app.app_context():
        yield flask_app


@pytest.fixture()
def client(app):
    return app.test_client()


def _token(role='player'):
    def encode(data):
        raw = json.dumps(data, separators=(',', ':')).encode()
        return base64.urlsafe_b64encode(raw).rstrip(b'=').decode()

    header = encode({'alg': 'EdDSA', 'typ': 'JWT'})
    payload = encode({'sub': str(uuid4()), 'username': 'tester',
                      'role': role, 'exp': int(time.time()) + 3600})
    signature = base64.urlsafe_b64encode(
        _SIGNING_KEY.sign(f'{header}.{payload}'.encode())
    ).rstrip(b'=').decode()
    return f'{header}.{payload}.{signature}'


def _robot(name, ai=False, participation=True, version_id=None):
    version_id = version_id or str(uuid4())
    return {
        'id': str(uuid4()), 'name': name, 'owner_id': str(uuid4()),
        'owner_username': 'owner-' + name, 'ai_built': ai,
        'ladder_participation': participation,
        'active_version_id': version_id,
        'active_version': {
            'id': version_id, 'version_label': '1.0',
            'jar_sha256': hashlib.sha256(name.encode()).hexdigest(),
            'url': f'http://robot-service:8080/_uploads/robots/{name}.jar',
            'is_active': True,
        },
    }


def _finish(battle, score_1=600, score_2=400, forfeit_reason=None):
    result_1 = {'robot_name': 'A', 'score': str(score_1),
                'survival': '80', 'survival_bonus': '20',
                'bullet_damage': '300'}
    result_2 = {'robot_name': 'B', 'score': str(score_2),
                'survival': '20', 'survival_bonus': '0',
                'bullet_damage': '100'}
    if forfeit_reason:
        # Double forfeit shape from battle-service: both sides
        # forfeit with the same reason, both score 0.
        for result in (result_1, result_2):
            result.update(forfeit=True,
                          forfeit_reason=forfeit_reason)
    event = BattleEvent(
        id=uuid4(), battle_id=battle['battle_id'] if isinstance(
            battle, dict) else battle.battle_id,
        championship_id=uuid4(),
        robot_1=battle['robot_1'] if isinstance(battle, dict)
        else battle.robot_1,
        robot_2=battle['robot_2'] if isinstance(battle, dict)
        else battle.robot_2,
        battle_result_robot_1=result_1,
        battle_result_robot_2=result_2,
        created_at=public_ladders._utcnow().replace(
            tzinfo=timezone.utc),
        event='BattleFinished')
    # battle_id/robot ids may be strings in the summary dict.
    from uuid import UUID
    event.battle_id = UUID(str(event.battle_id))
    event.robot_1 = UUID(str(event.robot_1))
    event.robot_2 = UUID(str(event.robot_2))
    results.record_battle_event(event)


class FakeProducer:
    def __init__(self):
        self.events = []

    def send(self, event):
        self.events.append(event)


class TestMembershipSync:
    def test_enters_specific_and_mega_access(self, app):
        human, ai, opted_out = _robot('H'), _robot('AI', ai=True), \
            _robot('Out', participation=False)
        summary = public_ladders.sync_memberships([human, ai, opted_out])
        assert summary['active_robots'] == 2
        standings = public_ladders.all_standings()
        by_ladder = {l['ladder']: l for l in standings['ladders']}
        assert [r['robot_name'] for r in
                by_ladder['human']['divisions']['access']] == ['H']
        assert [r['robot_name'] for r in
                by_ladder['ai']['divisions']['access']] == ['AI']
        assert len(by_ladder['mega']['divisions']['access']) == 2
        assert by_ladder['human']['divisions']['main'] == []
        row = by_ladder['human']['divisions']['access'][0]
        assert row['aps'] is None and row['provisional'] is True
        assert row['owner_username'] == 'owner-H'

    def test_unclaimed_legacy_robot_keeps_author_attribution(self, app):
        # docs/unclaimed-legacy.md: no owner account, but the
        # original author must stay clear in standings.
        legacy = _robot('Legacy')
        legacy['owner_id'] = None
        legacy['owner_username'] = None
        legacy['author_name'] = 'Original Author'
        legacy['unclaimed'] = True
        public_ladders.sync_memberships([legacy])
        standings = public_ladders.all_standings()
        by_ladder = {l['ladder']: l for l in standings['ladders']}
        row = by_ladder['human']['divisions']['access'][0]
        assert row['owner_id'] is None
        assert row['owner_username'] is None
        assert row['author_name'] == 'Original Author'
        assert row['unclaimed'] is True
        # Claiming it upstream syncs the owner without dropping
        # attribution.
        legacy['owner_id'] = str(uuid4())
        legacy['owner_username'] = 'claimer'
        legacy['unclaimed'] = False
        public_ladders.sync_memberships([legacy])
        standings = public_ladders.all_standings()
        by_ladder = {l['ladder']: l for l in standings['ladders']}
        row = by_ladder['human']['divisions']['access'][0]
        assert row['owner_username'] == 'claimer'
        assert row['author_name'] == 'Original Author'
        assert row['unclaimed'] is False

    def test_new_version_vacates_main_and_resets_record(self, app):
        robot_a, robot_b = _robot('A'), _robot('B')
        public_ladders.sync_memberships([robot_a, robot_b])
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=1)
        scheduled = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert scheduled['scheduled'] == 1  # human battle fills mega too
        battle = scheduled['battles'][0]
        # Pairing order is UUID-sorted; make A the winner either way.
        if battle['robot_1'] == robot_a['id']:
            _finish(battle, 600, 400)
        else:
            _finish(battle, 400, 600)
        # Promote A (winner) into main in human + mega.
        public_ladders.run_promotion(
            config=LadderConfig(main_cap=1, promotion_count=1),
            force=True, sync=False)
        entry = db.session.get(
            public_ladders.PublicLadderEntry, ('human', robot_a['id']))
        assert entry.division == 'main'

        robot_a['active_version'] = {
            'id': str(uuid4()), 'version_label': '2.0',
            'url': 'http://x/A2.jar', 'is_active': True}
        robot_a['active_version_id'] = robot_a['active_version']['id']
        summary = public_ladders.sync_memberships([robot_a, robot_b])
        assert summary['requalified'] == 2  # human + mega
        db.session.refresh(entry)
        assert entry.division == 'access'
        rows = public_ladders.ladder_standings('human')['divisions']['access']
        row_a = next(r for r in rows if r['robot_id'] == robot_a['id'])
        assert row_a['aps'] is None and row_a['battles'] == 0

    def test_malformed_sync_keeps_memberships(self, app):
        # A malformed robot list must not deactivate everyone:
        # sync validates before mutating and raises instead.
        robot = _robot('A')
        public_ladders.sync_memberships([robot])
        for bad in ({'robots': []}, [{'name': 'no id'}],
                    [{'id': str(uuid4()), 'active_version': 'x'}]):
            with pytest.raises(
                    public_ladders.robot_client.RobotServiceError):
                public_ladders.sync_memberships(bad)
        rows = public_ladders.ladder_standings(
            'human')['divisions']['access']
        assert [r['robot_name'] for r in rows] == ['A']

    def test_opt_out_deactivates(self, app):
        robot = _robot('A')
        public_ladders.sync_memberships([robot])
        robot['ladder_participation'] = False
        public_ladders.sync_memberships([robot])
        standings = public_ladders.ladder_standings('mega')
        assert standings['divisions']['access'] == []


class TestScheduler:
    def test_dual_counting_and_rounds(self, app):
        robots = [_robot('H1'), _robot('H2'), _robot('AI1', ai=True)]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=1, access_rounds=10)
        summary = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        # H1-H2 (human+mega), H1-AI1, H2-AI1 (mega): 3 battles, not 4.
        assert summary['scheduled'] == 3
        contexts = sorted(tuple(b['contexts']) for b in summary['battles'])
        assert contexts == [('human', 'mega'), ('mega',), ('mega',)]
        assert all(b['rounds'] == 10 for b in summary['battles'])
        assert all(e.rounds == 10 for e in producer.events)
        # Slice 3: recorded jar hashes travel with BattleCreated.
        hashes = {hashlib.sha256(r['name'].encode()).hexdigest()
                  for r in robots}
        for e in producer.events:
            assert e.robot_1_jar_sha256 in hashes
            assert e.robot_2_jar_sha256 in hashes
            assert e.robot_1_jar_sha256 != e.robot_2_jar_sha256
        # Nothing left to schedule at target 1 (pending counts).
        again = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert again['scheduled'] == 0
        # No sentinel championship projection for public battles.
        assert results.ChampionshipProjection.query.count() == 0

    def test_missing_pairings_first_and_limit(self, app):
        robots = [_robot(f'H{i}') for i in range(4)]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=3, scheduler_max_pending=100)
        first = public_ladders.schedule_battles(
            producer, config=config, limit=6, sync=False)
        assert first['scheduled'] == 6  # every pairing once
        second = public_ladders.schedule_battles(
            producer, config=config, limit=6, sync=False)
        assert second['scheduled'] == 6  # second battle per pairing
        pairings = [tuple(sorted((b['robot_1'], b['robot_2'])))
                    for b in first['battles'] + second['battles']]
        assert len(set(pairings)) == 6

    def test_no_score_pairing_gets_one_replacement(self, app):
        robots = [_robot('A'), _robot('B')]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=1,
                              scheduler_max_pending=100)
        first = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        _finish(first['battles'][0], 0, 0,
                forfeit_reason='invalid_recording')
        replacement = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert replacement['scheduled'] == 1
        _finish(replacement['battles'][0], 0, 0,
                forfeit_reason='invalid_recording')
        # Bounded: a second no-score battle satisfies the pairing.
        again = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert again['scheduled'] == 0

    def test_small_ladder_not_starved_by_large_ladder(self, app):
        # Regression: ladder-order tie-breaking scheduled every missing
        # human pairing before the first AI battle, so Bud/Hippo sat at
        # 0 battles while the human field filled in.
        robots = [_robot(f'H{i}') for i in range(6)] + \
            [_robot('AI1', ai=True), _robot('AI2', ai=True)]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=10,
                              scheduler_max_pending=100)
        summary = public_ladders.schedule_battles(
            producer, config=config, limit=15, sync=False)
        assert summary['scheduled'] == 15
        assert any('ai' in b['contexts'] for b in summary['battles'])

    def test_missing_pairings_spread_across_robots(self, app):
        # Regression: pairing-tuple tie-breaking filled missing
        # pairings row-by-row in robot-id order, so one robot
        # fought every early battle while others sat at zero.
        robots = [_robot(f'H{i}') for i in range(6)]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=10,
                              scheduler_max_pending=100)
        summary = public_ladders.schedule_battles(
            producer, config=config, limit=3, sync=False)
        fought = [robot_id for battle in summary['battles']
                  for robot_id in (battle['robot_1'],
                                   battle['robot_2'])]
        assert len(fought) == 6
        assert len(set(fought)) == 6  # three disjoint pairings

    def test_cross_division_robot_not_starved_by_division_load(
            self, app):
        # Regression (Cyanide): main in human, access in mega. Its
        # human pairings are covered by no mega-main battle, and
        # mega main's lower mean load starved it behind every mega
        # missing pairing (which dual-counts into human).
        robots = [_robot(f'H{i}') for i in range(6)]
        public_ladders.sync_memberships(robots)
        for entry in public_ladders.PublicLadderEntry.query.all():
            if entry.ladder == 'human':
                entry.division = 'main'
            elif entry.robot_id != robots[5]['id']:
                entry.division = 'main'
        for i in range(5):
            for j in range(i + 1, 5):
                if (i, j) == (0, 1):
                    continue
                for contexts, repeats in ((['human'], 3),
                                          (['mega'], 1)):
                    for _ in range(repeats):
                        db.session.add(results.BattleResultRecord(
                            battle_id=str(uuid4()),
                            championship_id=str(uuid4()),
                            robot_1=robots[i]['id'],
                            robot_2=robots[j]['id'],
                            status='finished', score_1=600,
                            score_2=400, ladder_contexts=contexts,
                            robot_1_version_id=robots[i][
                                'active_version_id'],
                            robot_2_version_id=robots[j][
                                'active_version_id']))
        db.session.commit()
        summary = public_ladders.schedule_battles(
            FakeProducer(),
            config=LadderConfig(battles_per_pairing=10,
                                scheduler_max_pending=100),
            limit=1, sync=False)
        assert summary['scheduled'] == 1
        battle = summary['battles'][0]
        assert battle['ladder'] == 'human'
        assert robots[5]['id'] in (battle['robot_1'],
                                   battle['robot_2'])

    def test_schedule_and_promotion_fail_closed_on_sync_error(
            self, app, monkeypatch):
        robots = [_robot('A'), _robot('B')]
        public_ladders.sync_memberships(robots)

        def boom():
            raise public_ladders.robot_client.RobotServiceError('down')
        monkeypatch.setattr(
            public_ladders.robot_client, 'list_robots', boom)
        producer = FakeProducer()
        summary = public_ladders.schedule_battles(
            producer, config=LadderConfig(battles_per_pairing=1))
        assert summary['scheduled'] == 0
        assert summary['reason'] == 'membership sync failed'
        assert producer.events == []
        # Promotion neither runs from stale memberships nor
        # advances the weekly clock.
        result = public_ladders.run_promotion(force=True)
        assert result == {'ran': False,
                          'reason': 'membership sync failed',
                          'changes': []}
        assert public_ladders.all_standings(
        )['last_promotion_at'] is None

    def test_scheduler_tops_up_only_to_max_pending(self, app):
        robots = [_robot(f'H{i}') for i in range(4)]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=10,
                              scheduler_max_pending=3)
        first = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert first['scheduled'] == 3
        second = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert second['scheduled'] == 0  # queue already full
        _finish(first['battles'][0], 500, 500)
        third = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert third['scheduled'] == 1  # one slot freed

    def test_concurrent_schedulers_respect_max_pending(self, app):
        robots = [_robot(f'H{i}') for i in range(4)]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=10,
                              scheduler_max_pending=3)
        barrier = threading.Barrier(2)
        summaries = [None, None]
        errors = []

        def run(index):
            try:
                with app.app_context():
                    barrier.wait(timeout=10)
                    summaries[index] = public_ladders.schedule_battles(
                        producer, config=config, sync=False)
            except Exception as error:
                errors.append(error)

        threads = [threading.Thread(target=run, args=(i,))
                   for i in range(2)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(timeout=30)
        assert not errors, errors
        assert sum(s['scheduled'] for s in summaries) == 3
        assert len(producer.events) == 3

    def test_stale_pending_expires_and_frees_cap(self, app):
        from datetime import datetime, timedelta, timezone
        from championship_service.domain.results import BattleResultRecord
        from championship_service.infra.db import db
        robots = [_robot(f'H{i}') for i in range(4)]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=10,
                              scheduler_max_pending=2)
        first = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert first['scheduled'] == 2
        old = datetime.now(timezone.utc).replace(tzinfo=None) \
            - timedelta(minutes=61)
        BattleResultRecord.query.update({'created_at': old})
        db.session.commit()
        second = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert second['scheduled'] == 2  # stale ones expired, cap freed
        statuses = [r.status for r in BattleResultRecord.query.all()]
        assert statuses.count('failed') == 2

    def test_pending_not_expired_before_sixty_minutes(self, app):
        # Regression: 30min expiry churned legit queued 35-round
        # battles (queue+run worst case ~24min, deadline cap
        # 875s) into 'failed'. Default expiry is 60min.
        from datetime import datetime, timedelta, timezone
        from championship_service.domain.results import BattleResultRecord
        from championship_service.infra.db import db
        robots = [_robot(f'H{i}') for i in range(4)]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=10,
                              scheduler_max_pending=2)
        assert config.scheduler_pending_expiry_minutes == 60
        first = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert first['scheduled'] == 2
        old = datetime.now(timezone.utc).replace(tzinfo=None) \
            - timedelta(minutes=31)
        BattleResultRecord.query.update({'created_at': old})
        db.session.commit()
        second = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert second['scheduled'] == 0  # still pending, cap full
        statuses = [r.status for r in BattleResultRecord.query.all()]
        assert statuses.count('pending') == 2
        # A shorter configured expiry still frees the cap.
        short = LadderConfig(battles_per_pairing=10,
                             scheduler_max_pending=2,
                             scheduler_pending_expiry_minutes=30)
        third = public_ladders.schedule_battles(
            producer, config=short, sync=False)
        assert third['scheduled'] == 2

    def test_pending_expiry_env_config(self, monkeypatch):
        monkeypatch.setenv(
            'PUBLIC_LADDER_SCHEDULER_PENDING_EXPIRY_MINUTES', '45')
        config = LadderConfig.from_env()
        assert config.scheduler_pending_expiry_minutes == 45
        assert config.to_dict()['scheduler_pending_expiry_minutes'] == 45
        monkeypatch.setenv(
            'PUBLIC_LADDER_SCHEDULER_PENDING_EXPIRY_MINUTES', 'soon')
        assert LadderConfig.from_env(
        ).scheduler_pending_expiry_minutes == 60

    def test_standings_aps_pairings_provisional(self, app):
        robots = [_robot('A'), _robot('B'), _robot('C')]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=1)
        summary = public_ladders.schedule_battles(
            producer, config=config, limit=1, sync=False)
        _finish(summary['battles'][0], 750, 250)
        rows = public_ladders.ladder_standings('human')['divisions']['access']
        assert rows[0]['aps'] == 75.0
        assert rows[0]['pairings'] == 1 and rows[0]['battles'] == 1
        # Half coverage: rank score shrunk toward 50, not provisional.
        assert rows[0]['pairings_possible'] == 2
        assert rows[0]['coverage'] == 0.5
        assert rows[0]['rank_score'] == 62.5
        assert rows[0]['provisional'] is False
        assert rows[-1]['aps'] is None
        assert rows[-1]['provisional'] is True

    def test_cross_division_battles_do_not_inflate_pairings(self, app):
        # Regression: pairings counted every opponent in the ladder
        # while the denominator was the division size, so an access
        # robot could show 10/8 pairings and lose its provisional
        # flag on cross-division battles alone.
        robots = [_robot(name) for name in 'ABCDEFGH']
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        summary = public_ladders.schedule_battles(
            producer,
            config=LadderConfig(battles_per_pairing=1,
                                scheduler_max_pending=100),
            sync=False)
        by_pair = {frozenset((b['robot_1'], b['robot_2'])): b
                   for b in summary['battles']}
        a = robots[0]['id']
        # A beats B, C (stays access) and F, G, H (moved to main).
        for opponent in (robots[1], robots[2], robots[5],
                         robots[6], robots[7]):
            battle = by_pair[frozenset((a, opponent['id']))]
            if battle['robot_1'] == a:
                _finish(battle, 750, 250)
            else:
                _finish(battle, 250, 750)
        for opponent in (robots[5], robots[6], robots[7]):
            entry = db.session.get(
                public_ladders.PublicLadderEntry,
                ('human', opponent['id']))
            entry.division = 'main'
        db.session.commit()

        divisions = public_ladders.ladder_standings(
            'human')['divisions']
        access = {r['robot_id']: r for r in divisions['access']}
        main = {r['robot_id']: r for r in divisions['main']}
        # Access has 5 robots: A faced 2 of 4 division opponents
        # (exactly half, so not provisional), not 5/4. APS/battles
        # still cover all 5 counted battles.
        row_a = access[a]
        assert row_a['pairings'] == 2
        assert row_a['pairings_possible'] == 4
        assert row_a['coverage'] == 0.5
        assert row_a['aps'] == 75.0 and row_a['battles'] == 5
        # Split lines up with pairings: 2 division + 3 cross.
        assert row_a['division_battles'] == 2
        assert row_a['cross_division_battles'] == 3
        assert row_a['scored_pairings'] == 2
        assert row_a['no_score_pairings'] == 0
        assert row_a['cross_division_pairings'] == 3
        assert row_a['scored_cross_division_pairings'] == 3
        assert row_a['rank_score'] == 62.5
        assert row_a['provisional'] is False
        # B faced only A in its division: under half, provisional.
        row_b = access[robots[1]['id']]
        assert row_b['pairings'] == 1
        assert row_b['pairings_possible'] == 4
        assert row_b['provisional'] is True
        # F's only battle is cross-division: 0/2 division pairings,
        # still provisional with coverage 0 despite a known APS.
        row_f = main[robots[5]['id']]
        assert row_f['pairings'] == 0
        assert row_f['pairings_possible'] == 2
        assert row_f['coverage'] == 0.0
        assert row_f['aps'] == 25.0 and row_f['rank_score'] == 50.0
        assert row_f['battles'] == 1
        assert row_f['division_battles'] == 0
        assert row_f['cross_division_battles'] == 1
        # Cross-only scored pairing: APS is known while the
        # division-scoped scored count stays 0.
        assert row_f['scored_pairings'] == 0
        assert row_f['no_score_pairings'] == 0
        assert row_f['cross_division_pairings'] == 1
        assert row_f['scored_cross_division_pairings'] == 1
        assert row_f['provisional'] is True
        # In mega everyone is still access, so all 5 opponents are
        # division opponents there.
        mega = public_ladders.ladder_standings('mega')['divisions']
        mega_a = next(r for r in mega['access']
                      if r['robot_id'] == a)
        assert mega_a['pairings'] == 5
        assert mega_a['pairings_possible'] == 7
        assert mega_a['division_battles'] == 5
        assert mega_a['cross_division_battles'] == 0

    def test_robot_details_opponent_breakdown(self, app):
        robots = [_robot('A'), _robot('B'), _robot('C')]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        summary = public_ladders.schedule_battles(
            producer, config=LadderConfig(battles_per_pairing=1),
            limit=1, sync=False)
        battle = summary['battles'][0]
        _finish(battle, 750, 250)
        details = public_ladders.robot_details(
            'human', battle['robot_1'])
        assert details['robot']['aps'] == 75.0
        assert details['summary']['pwin'] == 100.0
        assert details['summary']['survival'] == 83.33
        assert details['summary']['bullet_damage'] == 75.0
        assert len(details['opponents']) == 1
        opponent = details['opponents'][0]
        assert opponent['robot_id'] == battle['robot_2']
        assert opponent['aps'] == 75.0
        assert opponent['opponent_aps'] == 25.0
        assert opponent['battles'] == 1
        assert opponent['latest_battle_id'] == battle['battle_id']
        assert details['summary']['latest_battle_id'] == battle['battle_id']
        assert public_ladders.robot_details('ai', battle['robot_1']) is None

    def test_mega_robot_details_tag_ai_opponent(self, app):
        # Opponent rows carry ai_built so the mixed mega surface
        # can dot AI-built robots without a catalog lookup.
        human, ai = _robot('H'), _robot('AI', ai=True)
        public_ladders.sync_memberships([human, ai])
        producer = FakeProducer()
        summary = public_ladders.schedule_battles(
            producer, config=LadderConfig(battles_per_pairing=1),
            sync=False)
        assert len(summary['battles']) == 1  # cross battle, mega only
        _finish(summary['battles'][0], 600, 400)
        details = public_ladders.robot_details('mega', human['id'])
        assert details['robot']['ai_built'] is False
        assert len(details['opponents']) == 1
        assert details['opponents'][0]['robot_id'] == ai['id']
        assert details['opponents'][0]['ai_built'] is True
        ai_details = public_ladders.robot_details('mega', ai['id'])
        assert ai_details['robot']['ai_built'] is True
        assert ai_details['opponents'][0]['ai_built'] is False

    def test_standings_and_detail_agree_including_zero_zero(self, app):
        # Shared fixture (#91): one scored pairing + one 0-0 pairing.
        robots = [_robot('A'), _robot('B'), _robot('C')]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        summary = public_ladders.schedule_battles(
            producer, config=LadderConfig(battles_per_pairing=1),
            sync=False)
        by_pair = {frozenset((b['robot_1'], b['robot_2'])): b
                   for b in summary['battles']}
        a, b, c = (r['id'] for r in robots)
        scored = by_pair[frozenset((a, b))]
        _finish(scored, 750, 250)
        _finish(by_pair[frozenset((a, c))], 0, 0)
        expected = 75.0 if scored['robot_1'] == a else 25.0
        rows = public_ladders.ladder_standings('human')['divisions']['access']
        row_a = next(r for r in rows if r['robot_id'] == a)
        details = public_ladders.robot_details('human', a)
        # 0-0 excluded everywhere: APS is just the scored pairing.
        assert row_a['aps'] == expected
        assert details['robot']['aps'] == row_a['aps']
        assert details['robot']['rank'] == row_a['rank']
        assert details['summary']['pwin'] == (
            100.0 if expected > 50 else 0.0)
        opponent_aps = {o['robot_id']: o['aps']
                        for o in details['opponents']}
        assert opponent_aps[c] is None
        assert opponent_aps[b] == expected

    def test_all_double_forfeits_read_as_no_score_not_no_battles(
            self, app):
        # Bud 1.1 regression: every counted battle finished 0-0
        # (double forfeit), so APS/rank_score are None at full
        # pairing coverage. Standings must say no-score explicitly
        # and detail must surface the forfeit attribution/reason
        # stored in the result payloads.
        robots = [_robot('A'), _robot('B'), _robot('C')]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        summary = public_ladders.schedule_battles(
            producer, config=LadderConfig(battles_per_pairing=1),
            sync=False)
        by_pair = {frozenset((b['robot_1'], b['robot_2'])): b
                   for b in summary['battles']}
        a, b, c = (r['id'] for r in robots)
        _finish(by_pair[frozenset((a, b))], 0, 0,
                forfeit_reason='redelivered_after_start')
        _finish(by_pair[frozenset((a, c))], 0, 0,
                forfeit_reason='redelivered_after_start')
        _finish(by_pair[frozenset((b, c))], 750, 250)
        rows = public_ladders.ladder_standings(
            'human')['divisions']['access']
        row_a = next(r for r in rows if r['robot_id'] == a)
        assert row_a['battles'] == 2
        assert row_a['pairings'] == 2
        assert row_a['pairings_possible'] == 2
        assert row_a['aps'] is None and row_a['rank_score'] is None
        # Unscored: unranked (null), not a position; scored
        # robots keep contiguous 1..N ranks.
        assert row_a['rank'] is None
        assert sorted(r['rank'] for r in rows
                      if r['rank'] is not None) == [1, 2]
        assert row_a['total_score'] == 0
        assert row_a['scored_pairings'] == 0
        assert row_a['no_score_pairings'] == 2
        assert row_a['no_score_battles'] == 2
        # Provisional for lack of a scored pairing, not coverage.
        assert row_a['provisional'] is True
        details = public_ladders.robot_details('human', a)
        assert details['robot']['no_score_battles'] == 2
        for opponent in details['opponents']:
            assert opponent['aps'] is None
            assert opponent['no_score_battles'] == 1
            assert opponent['forfeits'] == 1
            assert opponent['opponent_forfeits'] == 1
            assert opponent['forfeit_reasons'] == [
                'redelivered_after_start']

    def test_heap_exhaustion_battles_tracked_per_version(self, app):
        # F2 / GHSA-569m-fg9g-3mh7: heap_exhaustion involvement
        # is counted per current robot version in robot details
        # (summary + per opponent), so a version repeatedly
        # involved in shared-heap deaths is visible.
        robots = [_robot('A'), _robot('B'), _robot('C')]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        summary = public_ladders.schedule_battles(
            producer, config=LadderConfig(battles_per_pairing=1),
            sync=False)
        by_pair = {frozenset((b['robot_1'], b['robot_2'])): b
                   for b in summary['battles']}
        a, b, c = (r['id'] for r in robots)
        _finish(by_pair[frozenset((a, b))], 0, 0,
                forfeit_reason='heap_exhaustion')
        _finish(by_pair[frozenset((a, c))], 750, 250)
        _finish(by_pair[frozenset((b, c))], 750, 250)
        details = public_ladders.robot_details('human', a)
        assert details['summary']['heap_exhaustion_battles'] == 1
        by_opponent = {o['robot_id']: o
                       for o in details['opponents']}
        assert by_opponent[b]['heap_exhaustion_battles'] == 1
        assert by_opponent[c]['heap_exhaustion_battles'] == 0
        details_c = public_ladders.robot_details('human', c)
        assert details_c['summary']['heap_exhaustion_battles'] == 0


class TestSameOwnerPairings:
    """GHSA-3r25-xw3r-mr49: same-owner feeder robots must not be
    scheduled against their owner's main robot, and already-fought
    same-owner battles must not count toward APS/standings/
    promotion/coverage. Unclaimed robots (owner null) pair and
    count normally, including against each other."""

    def _field(self, feeders=2):
        owner = str(uuid4())
        main = _robot('Main')
        main['owner_id'] = owner
        feeder_robots = []
        for index in range(feeders):
            feeder = _robot(f'Feeder{index}')
            feeder['owner_id'] = owner
            feeder_robots.append(feeder)
        rival = _robot('Rival')
        robots = [main, *feeder_robots, rival]
        public_ladders.sync_memberships(robots)
        return main, feeder_robots, rival

    def _record(self, robot_1, robot_2, score_1, score_2):
        battle_id = str(uuid4())
        now = public_ladders._utcnow()
        db.session.add(results.BattleResultRecord(
            battle_id=battle_id, championship_id=str(uuid4()),
            robot_1=robot_1['id'], robot_2=robot_2['id'],
            status='finished', score_1=score_1, score_2=score_2,
            result_1={'score': str(score_1)},
            result_2={'score': str(score_2)},
            ladder_contexts=['human', 'mega'],
            robot_1_version_id=robot_1['active_version_id'],
            robot_2_version_id=robot_2['active_version_id'],
            created_at=now, finished_at=now))
        db.session.commit()
        return battle_id

    def test_scheduler_never_plans_same_owner_pairings(self, app):
        main, feeders, rival = self._field()
        producer = FakeProducer()
        config = LadderConfig(battles_per_pairing=1,
                              scheduler_max_pending=100)
        summary = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        # Only the three pairings against the rival (human+mega
        # dual-counted); the three same-owner pairings among
        # Main/Feeder0/Feeder1 are never planned.
        assert summary['scheduled'] == 3
        own_ids = {main['id'], *(f['id'] for f in feeders)}
        for battle in summary['battles']:
            assert rival['id'] in (battle['robot_1'],
                                   battle['robot_2'])
            assert not {battle['robot_1'],
                        battle['robot_2']} <= own_ids
        # Nothing same-owner left to top up either.
        again = public_ladders.schedule_battles(
            producer, config=config, sync=False)
        assert again['scheduled'] == 0

    def test_historical_feeder_results_do_not_count(self, app):
        main, feeders, rival = self._field(feeders=3)
        feeder_battles = [
            self._record(main, feeder, 1000, 0) for feeder in feeders]
        rival_battle = self._record(main, rival, 500, 500)
        rows = {row['robot_id']: row for row in
                public_ladders.ladder_standings(
                    'human')['divisions']['access']}
        # Even against the only honest rival: APS 50, not ~99.9
        # from three thrown feeder games.
        row_main = rows[main['id']]
        assert row_main['aps'] == 50.0
        assert row_main['battles'] == 1
        assert row_main['pairings'] == 1
        # Denominator excludes the owner's other robots: the
        # rival is the only division opponent Main can ever face.
        assert row_main['pairings_possible'] == 1
        assert row_main['coverage'] == 1.0
        assert row_main['rank_score'] == 50.0
        assert row_main['provisional'] is False
        # Feeders have no counted battles; their only possible
        # opponent is likewise the rival.
        for feeder in feeders:
            row = rows[feeder['id']]
            assert row['aps'] is None and row['battles'] == 0
            assert row['pairings_possible'] == 1
        assert rows[rival['id']]['pairings_possible'] == 4
        # Mega applies the same exclusion (dual-counted battles).
        mega = {row['robot_id']: row for row in
                public_ladders.ladder_standings(
                    'mega')['divisions']['access']}
        assert mega[main['id']]['aps'] == 50.0
        assert mega[main['id']]['pairings_possible'] == 1
        # Robot details and Watch-link retention agree: feeders
        # are not opponents and their recordings are not linked.
        details = public_ladders.robot_details('human', main['id'])
        assert [o['robot_id'] for o in details['opponents']] == [
            rival['id']]
        linked = public_ladders.linked_recording_battle_ids()
        assert rival_battle in linked
        assert not set(feeder_battles) & set(linked)

    def test_feeder_results_do_not_promote(self, app):
        main, feeders, rival = self._field(feeders=3)
        for feeder in feeders:
            self._record(main, feeder, 1000, 0)
        # Main honestly loses to the rival; counting the thrown
        # feeder games would promote Main instead.
        self._record(main, rival, 400, 600)
        result = public_ladders.run_promotion(
            config=LadderConfig(main_cap=1, promotion_count=1),
            force=True, sync=False)
        human = [c for c in result['changes']
                 if c['ladder'] == 'human' and c['to'] == 'main']
        assert [c['robot_id'] for c in human] == [rival['id']]

    def test_pairing_counts_consistent_with_cross_division(self, app):
        # Same-owner trio + two division rivals + one cross-
        # division rival. Every pairing/battle count must line
        # up: scored + no-score == pairings <= possible (same-
        # owner mates excluded from both), cross-division
        # opponents/battles reported separately, and the
        # historical same-owner battle counted nowhere.
        owner = str(uuid4())
        main, sibling_1, sibling_2 = (
            _robot(name) for name in ('Main', 'Sibling1', 'Sibling2'))
        for robot in (main, sibling_1, sibling_2):
            robot['owner_id'] = owner
        rival_a, rival_b, cross = (
            _robot(name) for name in ('RivalA', 'RivalB', 'Cross'))
        public_ladders.sync_memberships(
            [main, sibling_1, sibling_2, rival_a, rival_b, cross])
        self._record(main, sibling_1, 1000, 0)  # never counts
        self._record(main, rival_a, 600, 400)   # scored division
        self._record(main, rival_b, 0, 0)       # no-score division
        self._record(main, cross, 700, 300)     # scored cross
        self._record(main, cross, 600, 400)
        for ladder in ('human', 'mega'):
            entry = db.session.get(
                public_ladders.PublicLadderEntry,
                (ladder, cross['id']))
            entry.division = 'main'
        db.session.commit()

        divisions = public_ladders.ladder_standings(
            'mega')['divisions']
        access = {r['robot_id']: r for r in divisions['access']}
        row = access[main['id']]
        # Access holds the trio + both rivals; Main's eligible
        # division opponents are only the two rivals.
        assert row['pairings'] == 2
        assert row['pairings_possible'] == 2
        assert row['scored_pairings'] == 1
        assert row['scored_division_pairings'] == 1
        assert row['no_score_pairings'] == 1
        assert row['scored_pairings'] + row['no_score_pairings'] \
            == row['pairings']
        assert row['cross_division_pairings'] == 1
        assert row['scored_cross_division_pairings'] == 1
        assert row['coverage'] == 0.5
        assert row['battles'] == 4
        assert row['division_battles'] == 2
        assert row['cross_division_battles'] == 2
        assert row['no_score_battles'] == 1
        # APS covers the scored division (60) and cross (65)
        # pairings; the 0-0 and same-owner battles add nothing.
        assert row['aps'] == 62.5
        assert row['provisional'] is False
        # Siblings: same denominator, no counted battles at all.
        for sibling in (sibling_1, sibling_2):
            sibling_row = access[sibling['id']]
            assert sibling_row['pairings'] == 0
            assert sibling_row['pairings_possible'] == 2
            assert sibling_row['scored_pairings'] == 0
            assert sibling_row['no_score_pairings'] == 0
            assert sibling_row['cross_division_pairings'] == 0
            assert sibling_row['battles'] == 0
            assert sibling_row['aps'] is None
        # Cross rival alone in main: only cross-division counts.
        cross_row = divisions['main'][0]
        assert cross_row['robot_id'] == cross['id']
        assert cross_row['pairings'] == 0
        assert cross_row['pairings_possible'] == 0
        assert cross_row['scored_pairings'] == 0
        assert cross_row['no_score_pairings'] == 0
        assert cross_row['cross_division_pairings'] == 1
        assert cross_row['scored_cross_division_pairings'] == 1
        assert cross_row['battles'] == 2
        assert cross_row['division_battles'] == 0
        assert cross_row['cross_division_battles'] == 2
        assert cross_row['aps'] == 35.0
        # Robot detail agrees: opponents are the two rivals plus
        # the cross rival, never a sibling.
        details = public_ladders.robot_details('mega', main['id'])
        assert {o['robot_id'] for o in details['opponents']} == {
            rival_a['id'], rival_b['id'], cross['id']}
        assert details['robot']['scored_pairings'] == 1

    def test_unclaimed_robots_are_not_same_owner(self, app):
        robots = [_robot('LegacyA'), _robot('LegacyB')]
        for robot in robots:
            robot['owner_id'] = None
            robot['owner_username'] = None
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        summary = public_ladders.schedule_battles(
            producer, config=LadderConfig(battles_per_pairing=1),
            sync=False)
        assert summary['scheduled'] == 1
        _finish(summary['battles'][0], 750, 250)
        rows = public_ladders.ladder_standings(
            'human')['divisions']['access']
        assert sorted(row['aps'] for row in rows) == [25.0, 75.0]
        assert all(row['pairings_possible'] == 1 for row in rows)
        assert all(row['battles'] == 1 for row in rows)


class TestPromotion:
    def _field(self, count=4):
        robots = [_robot(f'H{i}') for i in range(count)]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        summary = public_ladders.schedule_battles(
            producer, config=LadderConfig(battles_per_pairing=1),
            sync=False)
        for battle in summary['battles']:
            _finish(battle, 900, 100)
        return robots

    def test_vacancies_filled_then_swap(self, app):
        self._field()
        config = LadderConfig(main_cap=2, promotion_count=1)
        result = public_ladders.run_promotion(
            config=config, force=True, sync=False)
        assert result['ran'] is True
        main = public_ladders.ladder_standings('human')['divisions']['main']
        assert len(main) == 2  # vacancies filled in one cycle
        # Full main: next cycle swaps one up, one down.
        result = public_ladders.run_promotion(
            config=config, force=True, sync=False)
        human_changes = [c for c in result['changes']
                         if c['ladder'] == 'human']
        assert {c['to'] for c in human_changes} == {'main', 'access'}
        main = public_ladders.ladder_standings('human')['divisions']['main']
        assert len(main) == 2

    def test_interval_gate(self, app):
        self._field(2)
        config = LadderConfig(main_cap=1, promotion_count=1,
                              promotion_interval_days=7)
        # No clock yet: next promotion unknown, not guessed.
        assert public_ladders.all_standings(
            config=config)['next_promotion_at'] is None
        first = public_ladders.run_promotion(config=config, sync=False)
        assert first['ran'] is False  # clock starts, no instant promote
        standings = public_ladders.all_standings(config=config)
        last = standings['last_promotion_at']
        assert last is not None
        # Next due = anchor + interval, same gate run_promotion
        # uses; exposed on all-standings and per-ladder payloads.
        from datetime import datetime
        expected = (datetime.fromisoformat(last.removesuffix('Z'))
                    + timedelta(days=7)).isoformat() + 'Z'
        assert standings['next_promotion_at'] == expected
        ladder = public_ladders.ladder_standings(
            'human', config=config)
        assert ladder['next_promotion_at'] == expected
        assert ladder['last_promotion_at'] == last
        later = public_ladders._utcnow() + timedelta(days=8)
        second = public_ladders.run_promotion(
            config=config, now=later, sync=False)
        assert second['ran'] is True


class TestApi:
    def test_guest_standings_and_admin_triggers(self, app, client,
                                                 monkeypatch):
        robots = [_robot('A'), _robot('B')]
        monkeypatch.setattr(
            public_ladders.robot_client, 'list_robots', lambda: robots)
        producer = FakeProducer()
        monkeypatch.setattr(
            public_ladders_api, 'championship_message_sender', producer)

        response = client.get('/public-ladders/')
        assert response.status_code == 200
        ladders = {l['ladder']: l for l in response.get_json()['ladders']}
        assert len(ladders['human']['divisions']['access']) == 2
        assert client.get('/public-ladders/nope/standings').status_code == 404

        player = {'Authorization': f"Bearer {_token('player')}"}
        admin = {'Authorization': f"Bearer {_token('admin')}"}
        assert client.post('/public-ladders/schedule',
                           json={}).status_code == 401
        assert client.post('/public-ladders/schedule', json={},
                           headers=player).status_code == 403
        response = client.post('/public-ladders/schedule',
                               json={'limit': 1}, headers=admin)
        assert response.status_code == 200
        assert response.get_json()['scheduled'] == 1
        assert len(producer.events) == 1
        response = client.post('/public-ladders/promote',
                               json={'force': True}, headers=admin)
        assert response.status_code == 200
        assert response.get_json()['ran'] is True


class TestQueryPerformance:
    """Issue #98: bounded/indexed standings+scheduler queries."""

    def test_battle_result_indexes_exist(self, app):
        from sqlalchemy import inspect as sa_inspect
        names = {i['name'] for i in sa_inspect(db.engine).get_indexes(
            'battle_result')}
        assert {'ix_battle_result_status_robot_1',
                'ix_battle_result_status_robot_2',
                'ix_battle_result_status_created',
                'ix_battle_result_champ_status'} <= names

    def test_ladder_query_excludes_stale_and_private(self, app):
        robots = [_robot('A'), _robot('B')]
        public_ladders.sync_memberships(robots)
        producer = FakeProducer()
        public_ladders.schedule_battles(
            producer, config=LadderConfig(), limit=1, sync=False)
        _finish(producer.events[0])
        # Noise: stale-version ladder battle + private battle.
        for contexts, version in ((['human', 'mega'], 'stale'),
                                  (None, robots[0]['active_version_id'])):
            db.session.add(results.BattleResultRecord(
                battle_id=str(uuid4()), championship_id=str(uuid4()),
                robot_1=robots[0]['id'], robot_2=robots[1]['id'],
                status='finished', score_1=9999, score_2=0,
                result_1={'score': '9999'}, result_2={},
                # Omit ladder_contexts for private battles, as the
                # projection does (SQL NULL, not JSON null).
                **({'ladder_contexts': contexts} if contexts else {}),
                robot_1_version_id=version,
                robot_2_version_id=version))
        db.session.commit()
        db.session.expire_all()

        records = public_ladders._ladder_battle_query(
            ('finished',)).all()
        assert len(records) == 1
        # Result payloads are not loaded by the light query.
        from sqlalchemy import inspect as sa_inspect
        assert 'result_1' in sa_inspect(records[0]).unloaded
        standings = public_ladders.ladder_standings('human')
        rows = standings['divisions']['access']
        assert sum(row['battles'] for row in rows) == 2


class TestStandingsReadPath:
    """#157: no write on GET, no cache stampede, cheap 404s."""

    def test_unchanged_sync_does_not_rewrite_rows(self, app):
        robot = _robot('A')
        public_ladders.sync_memberships([robot])
        entry = db.session.get(
            public_ladders.PublicLadderEntry, ('human', robot['id']))
        before = entry.updated_at
        summary = public_ladders.sync_memberships([robot])
        assert summary['entered'] == 0
        assert summary['deactivated'] == 0
        db.session.expire_all()
        entry = db.session.get(
            public_ladders.PublicLadderEntry, ('human', robot['id']))
        assert entry.updated_at == before

    def test_try_sync_swallows_db_errors(self, app, monkeypatch):
        def boom(robots=None):
            raise RuntimeError('db down')
        monkeypatch.setattr(public_ladders, 'sync_memberships', boom)
        assert public_ladders.try_sync_memberships() is None

    def test_cache_builds_once_under_concurrency(self, app):
        import threading
        public_ladders_api.clear_standings_cache()
        builds = []

        def build():
            builds.append(1)
            time.sleep(0.05)
            return {'ok': True}

        def run():
            with app.app_context():
                public_ladders_api._cached_json('k', build)

        threads = [threading.Thread(target=run) for _ in range(8)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        assert len(builds) == 1
        public_ladders_api.clear_standings_cache()

    def test_negative_result_cached(self, app):
        public_ladders_api.clear_standings_cache()
        builds = []

        def build():
            builds.append(1)
            return None

        assert public_ladders_api._cached_json('missing', build) is None
        assert public_ladders_api._cached_json('missing', build) is None
        assert len(builds) == 1
        public_ladders_api.clear_standings_cache()

    def test_robot_details_unknown_robot_is_cheap_none(self, app):
        robot = _robot('A')
        public_ladders.sync_memberships([robot])
        assert public_ladders.robot_details(
            'human', str(uuid4())) is None
        assert public_ladders.robot_details(
            'human', robot['id']) is not None


class TestLinkedRecordings:
    """Watch-link retention: latest per pairing is protected, and
    a purged linked recording's Watch link is hidden."""

    def _record(self, robot_1, robot_2, days_ago, version_1=None,
                version_2=None):
        battle_id = str(uuid4())
        finished = public_ladders._utcnow() - timedelta(days=days_ago)
        db.session.add(results.BattleResultRecord(
            battle_id=battle_id, championship_id=str(uuid4()),
            robot_1=robot_1['id'], robot_2=robot_2['id'],
            status='finished', score_1=600, score_2=400,
            result_1={'score': '600', 'survival': '80',
                      'bullet_damage': '300'},
            result_2={'score': '400', 'survival': '20',
                      'bullet_damage': '100'},
            ladder_contexts=['human', 'mega'],
            robot_1_version_id=version_1
            or robot_1['active_version_id'],
            robot_2_version_id=version_2
            or robot_2['active_version_id'],
            created_at=finished, finished_at=finished))
        db.session.commit()
        return battle_id

    def test_latest_per_pairing_newest_first_with_limit(self, app):
        a, b, c = _robot('A'), _robot('B'), _robot('C')
        public_ladders.sync_memberships([a, b, c])
        self._record(a, b, days_ago=90)          # superseded
        self._record(b, a, days_ago=50)          # same pairing, older
        latest_ab = self._record(a, b, days_ago=40)
        latest_ac = self._record(a, c, days_ago=60)
        # Dual-counted human+mega battles appear once, newest
        # first; only the latest battle per pairing is linked.
        assert public_ladders.linked_recording_battle_ids() == [
            latest_ab, latest_ac]
        assert public_ladders.linked_recording_battle_ids(
            limit=1) == [latest_ab]

    def test_stale_version_and_inactive_memberships(self, app):
        a, b, c = _robot('A'), _robot('B'), _robot('C')
        public_ladders.sync_memberships([a, b, c])
        linked = self._record(a, b, days_ago=40)
        # Stale-version battle is not counted, so never linked.
        self._record(a, c, days_ago=1, version_2=str(uuid4()))
        assert public_ladders.linked_recording_battle_ids() == [linked]
        # Opponent left: A's details page still links it.
        for ladder in ('human', 'mega'):
            entry = db.session.get(
                public_ladders.PublicLadderEntry, (ladder, b['id']))
            entry.active = False
        db.session.commit()
        assert public_ladders.linked_recording_battle_ids() == [linked]
        # Both sides gone: no reachable Watch link remains.
        for ladder in ('human', 'mega'):
            entry = db.session.get(
                public_ladders.PublicLadderEntry, (ladder, a['id']))
            entry.active = False
        db.session.commit()
        assert public_ladders.linked_recording_battle_ids() == []

    def test_endpoint_and_purged_link_hidden(self, app, client,
                                             monkeypatch):
        robots = [_robot('A'), _robot('B')]
        public_ladders.sync_memberships(robots)
        linked = self._record(robots[0], robots[1], days_ago=40)
        monkeypatch.setattr(
            public_ladders.robot_client, 'list_robots',
            lambda: robots)

        response = client.get('/public-ladders/linked-recordings')
        assert response.status_code == 200
        assert response.get_json()['battle_ids'] == [linked]
        assert client.get(
            '/public-ladders/linked-recordings?limit=0'
        ).status_code == 400

        details_url = (f"/public-ladders/human/robots/"
                       f"{robots[0]['id']}")
        # Recording purged: Watch links hidden, date kept.
        monkeypatch.setattr(
            public_ladders_api.battle_client, 'existing_recordings',
            lambda ids: set())
        public_ladders_api.clear_standings_cache()
        details = client.get(details_url).get_json()
        assert details['summary']['latest_battle_id'] is None
        assert details['summary']['latest_battle_at'] is not None
        assert details['opponents'][0]['latest_battle_id'] is None

        # Recording present: links stay.
        monkeypatch.setattr(
            public_ladders_api.battle_client, 'existing_recordings',
            lambda ids: {linked})
        public_ladders_api.clear_standings_cache()
        details = client.get(details_url).get_json()
        assert details['summary']['latest_battle_id'] == linked
        assert details['opponents'][0]['latest_battle_id'] == linked

        # Battle-service unreachable: fail open, links stay.
        monkeypatch.setattr(
            public_ladders_api.battle_client, 'existing_recordings',
            lambda ids: None)
        public_ladders_api.clear_standings_cache()
        details = client.get(details_url).get_json()
        assert details['summary']['latest_battle_id'] == linked
        public_ladders_api.clear_standings_cache()
