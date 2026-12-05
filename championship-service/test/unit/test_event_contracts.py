import json
from pathlib import Path

from championship_service.data.events import decode_message

CONTRACTS = Path(__file__).resolve().parents[3] / "contracts"


def load(name):
    return json.loads((CONTRACTS / name).read_text())


def test_battle_created_contract():
    event = decode_message(load("battle-created.json"))
    assert event.event == "BattleCreated"
    assert event.rounds == 35
    assert event.attempt == 2
    assert event.robot_1_name == "A"
    assert len(event.robot_1_jar_sha256) == 64


def test_battle_finished_contract():
    event = decode_message(load("battle-finished.json"))
    assert event.event == "BattleFinished"
    assert event.battle_result_robot_1["score"] == 100
    assert event.battle_result_robot_2["robot_name"] == "B"


def test_battle_failed_contract():
    event = decode_message(load("battle-failed.json"))
    assert event.event == "BattleFailed"
    assert event.attempt == 1
    assert event.failure_reason == "queue_full"
