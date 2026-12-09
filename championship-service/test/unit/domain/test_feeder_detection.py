"""Feeder/throw detection (issue #268): synthetic scenarios.

A clear feeder flags; a weak bot that is low everywhere, a small
sample, and a different-owner pairing do not. The endpoint is
admin-only.
"""

import base64
import hashlib
import json
import time
from datetime import datetime, timedelta
from uuid import uuid4

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey)
from cryptography.hazmat.primitives.serialization import (
    Encoding, PublicFormat)
from flask import Flask

from championship_service.domain import feeder_detection, public_ladders
from championship_service.domain import results
from championship_service.infra.db import db, init_db
from championship_service.infra.web import init_web

_SIGNING_KEY = Ed25519PrivateKey.from_private_bytes(
    hashlib.sha256(b'robocode-test-signing-seed').digest())
PUBLIC_KEY = base64.urlsafe_b64encode(
    _SIGNING_KEY.public_key().public_bytes(
        Encoding.Raw, PublicFormat.Raw)).rstrip(b'=').decode()


def _result(score, bullet, survival, firsts=0, seconds=0,
            ram=0, forfeit=False):
    result = {
        'score': score, 'bullet_damage': bullet,
        'survival': survival, 'survival_bonus': 0,
        'ram_damage': ram, 'firsts': firsts, 'seconds': seconds,
    }
    if forfeit:
        result.update(forfeit=True, forfeit_reason='invalid_recording')
    return result


class Scenario:
    """Robots + battles builder; scores are (own, opponent) per
    battle from the first robot's side."""

    def __init__(self):
        self.robots = {}
        self.battles = []
        self._clock = datetime(2026, 12, 1)

    def robot(self, name, owner):
        robot_id = str(uuid4())
        self.robots[robot_id] = {
            'owner_id': owner, 'owner_username': f'owner-{owner}',
            'robot_name': name, 'version_label': '1.0',
        }
        return robot_id

    def fight(self, robot_1, robot_2, score_1, score_2, count=1,
              result_1=None, result_2=None):
        for _ in range(count):
            self._clock += timedelta(hours=1)
            self.battles.append({
                'battle_id': str(uuid4()),
                'robot_1': robot_1, 'robot_2': robot_2,
                'score_1': score_1, 'score_2': score_2,
                'finished_at': self._clock,
                'result_1': result_1, 'result_2': result_2,
            })

    def field(self, count=6):
        return [self.robot(f'Field{i}', f'field-owner-{i}')
                for i in range(count)]


def _feeder_scenario(pairing_battles=4, same_owner=True,
                     field_count=6):
    """Feeder scores 60% vs the field, sibling 55% vs the field,
    but only 10% against the sibling."""
    scenario = Scenario()
    feeder = scenario.robot('Feeder', 'owner-a')
    beneficiary = scenario.robot(
        'Beneficiary', 'owner-a' if same_owner else 'owner-b')
    for opponent in scenario.field(field_count):
        scenario.fight(
            feeder, opponent, 600, 400, count=2,
            result_1=_result(600, 300, 100, firsts=20, seconds=15),
            result_2=_result(400, 200, 50, firsts=15, seconds=20))
        scenario.fight(beneficiary, opponent, 550, 450, count=2)
    scenario.fight(
        feeder, beneficiary, 100, 900, count=pairing_battles,
        result_1=_result(100, 10, 5, firsts=0, seconds=35, ram=40),
        result_2=_result(900, 400, 175, firsts=35, seconds=0))
    return scenario, feeder, beneficiary


class TestDetectFeeders:
    def test_clear_feeder_flagged_with_evidence(self):
        scenario, feeder, beneficiary = _feeder_scenario()
        report = feeder_detection.detect_feeders(
            scenario.robots, scenario.battles)
        assert report['same_owner_pairings_examined'] == 2
        assert len(report['flags']) == 1
        flag = report['flags'][0]
        assert flag['feeder_robot_id'] == feeder
        assert flag['beneficiary_robot_id'] == beneficiary
        assert flag['owner_username'] == 'owner-owner-a'
        assert flag['battles'] == 4
        assert flag['observed_percent'] == 10.0
        assert flag['feeder_field_aps'] == 60.0
        assert flag['beneficiary_field_aps'] == 55.0
        assert flag['expected_percent'] == 55.0
        assert flag['gap_points'] == 45.0
        assert flag['battles_below_expected'] == 4
        assert len(flag['battle_ids']) == 4
        assert flag['latest_battle_id'] == flag['battle_ids'][-1]
        signals = flag['signals']
        assert signals['vs_beneficiary']['bullet_damage_share'] < 5
        assert signals['vs_field']['bullet_damage_share'] == 60.0
        assert signals['vs_beneficiary']['survival_share'] < 5
        assert signals['vs_field']['survival_share'] > 60
        assert signals['vs_beneficiary']['ram_damage_per_battle'] == 40
        assert signals['vs_field']['ram_damage_per_battle'] == 0
        assert signals['vs_beneficiary']['firsts_share'] == 0.0

    def test_weak_bot_low_everywhere_not_flagged(self):
        # 20% vs the field and 5% vs a strong sibling (70% vs the
        # field): the strength-adjusted expectation is already at
        # the floor, so there is no anomalous gap.
        scenario = Scenario()
        weak = scenario.robot('Weak', 'owner-a')
        strong = scenario.robot('StrongSibling', 'owner-a')
        for opponent in scenario.field():
            scenario.fight(weak, opponent, 200, 800, count=2)
            scenario.fight(strong, opponent, 700, 300, count=2)
        scenario.fight(weak, strong, 50, 950, count=6)
        report = feeder_detection.detect_feeders(
            scenario.robots, scenario.battles)
        assert report['flags'] == []

    def test_weak_bot_vs_average_sibling_not_flagged(self):
        scenario = Scenario()
        weak = scenario.robot('Weak', 'owner-a')
        sibling = scenario.robot('AverageSibling', 'owner-a')
        for opponent in scenario.field():
            scenario.fight(weak, opponent, 200, 800, count=2)
            scenario.fight(sibling, opponent, 500, 500, count=2)
        # Expected 20%, observed 10%: a bad matchup, not a throw.
        scenario.fight(weak, sibling, 100, 900, count=6)
        report = feeder_detection.detect_feeders(
            scenario.robots, scenario.battles)
        assert report['flags'] == []

    def test_small_pairing_sample_not_flagged(self):
        scenario, _, _ = _feeder_scenario(pairing_battles=2)
        report = feeder_detection.detect_feeders(
            scenario.robots, scenario.battles)
        assert report['flags'] == []

    def test_thin_field_history_not_flagged(self):
        scenario, _, _ = _feeder_scenario(field_count=3)
        report = feeder_detection.detect_feeders(
            scenario.robots, scenario.battles)
        assert report['flags'] == []

    def test_different_owner_not_flagged(self):
        scenario, _, _ = _feeder_scenario(same_owner=False)
        report = feeder_detection.detect_feeders(
            scenario.robots, scenario.battles)
        assert report['same_owner_pairings_examined'] == 0
        assert report['flags'] == []

    def test_unclaimed_robots_never_same_owner(self):
        scenario, feeder, beneficiary = _feeder_scenario()
        for robot_id in (feeder, beneficiary):
            scenario.robots[robot_id]['owner_id'] = None
        report = feeder_detection.detect_feeders(
            scenario.robots, scenario.battles)
        assert report['flags'] == []

    def test_one_bad_battle_among_normal_ones_not_flagged(self):
        # Sustained requirement: three normal battles and one
        # shutout average out below the gap threshold anyway, and
        # the shutout alone cannot carry the flag.
        scenario, feeder, beneficiary = _feeder_scenario(
            pairing_battles=0)
        scenario.fight(feeder, beneficiary, 500, 500, count=3)
        scenario.fight(feeder, beneficiary, 0, 1000, count=1)
        report = feeder_detection.detect_feeders(
            scenario.robots, scenario.battles)
        assert report['flags'] == []


@pytest.fixture()
def app(monkeypatch, tmp_path):
    monkeypatch.setenv(
        'CHAMPIONSHIP_DATABASE_URL',
        'sqlite:///' + str(tmp_path / 't.db'))
    monkeypatch.setenv('AUTH_VERIFY_PUBLIC_KEY', PUBLIC_KEY)
    flask_app = Flask(__name__)
    init_db(flask_app)
    init_web(flask_app)
    with flask_app.app_context():
        yield flask_app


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


class TestFeederReportEndpoint:
    def _seed(self, scenario):
        versions = {}
        for robot_id, robot in scenario.robots.items():
            versions[robot_id] = str(uuid4())
            db.session.add(public_ladders.PublicLadderEntry(
                ladder='mega', robot_id=robot_id, division='access',
                active=True, ai_built=False,
                owner_id=robot['owner_id'],
                owner_username=robot['owner_username'],
                robot_name=robot['robot_name'],
                version_id=versions[robot_id],
                version_label='1.0'))
        for battle in scenario.battles:
            db.session.add(results.BattleResultRecord(
                battle_id=battle['battle_id'],
                championship_id=str(uuid4()),
                robot_1=battle['robot_1'], robot_2=battle['robot_2'],
                status='finished',
                score_1=battle['score_1'], score_2=battle['score_2'],
                result_1=battle['result_1'],
                result_2=battle['result_2'],
                ladder_contexts=['mega'],
                robot_1_version_id=versions[battle['robot_1']],
                robot_2_version_id=versions[battle['robot_2']],
                finished_at=battle['finished_at']))
        db.session.commit()

    def test_admin_only_and_flags_seeded_feeder(
            self, app, monkeypatch):
        # Membership sync cannot reach robot-service in tests; the
        # seeded memberships stay authoritative.
        monkeypatch.setattr(
            public_ladders.robot_client, 'list_robots',
            lambda: (_ for _ in ()).throw(RuntimeError('down')))
        scenario, feeder, _ = _feeder_scenario()
        self._seed(scenario)
        client = app.test_client()
        url = '/public-ladders/admin/feeder-report'
        assert client.get(url).status_code == 401
        assert client.get(
            url, headers={'Authorization': f'Bearer {_token()}'}
        ).status_code == 403
        response = client.get(
            url, headers={
                'Authorization': f'Bearer {_token(role="admin")}'})
        assert response.status_code == 200
        assert response.headers['Cache-Control'] == 'no-store'
        report = response.get_json()
        assert len(report['flags']) == 1
        assert report['flags'][0]['feeder_robot_id'] == feeder
        # Signals are attached from the stored payloads.
        assert report['flags'][0]['signals'] is not None
        assert report['thresholds']['min_gap_points'] == 25.0
