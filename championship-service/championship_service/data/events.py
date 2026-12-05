from datetime import datetime, timezone
from dataclasses import dataclass, field
from logging import getLogger
from typing import Optional
from uuid import NAMESPACE_URL, UUID, uuid4, uuid5


def private_ladder_battle_id(championship_id, entry_id_1, entry_id_2,
                             index):
    """Deterministic battle id for one private-ladder pairing
    (issue #150): retrying or redelivering ChampionshipStarted
    re-emits the same ids, which the recorder and battle-service
    dedupe. Entry ids are sorted so entry order cannot mint a
    second battle for the same pairing. The start endpoint also
    pre-creates pending records under these ids as its budget
    reservation, so both sides must derive them identically."""
    entry_ids = sorted([str(entry_id_1), str(entry_id_2)])
    return uuid5(
        NAMESPACE_URL,
        'private-ladder-battle:{}:{}:{}:{}'.format(
            championship_id, entry_ids[0], entry_ids[1], index))


@dataclass
class BattleEvent:
    id: UUID
    battle_id: UUID
    championship_id: UUID
    robot_1: UUID
    robot_2: UUID
    battle_result_robot_1: Optional[dict]
    battle_result_robot_2: Optional[dict]
    created_at: datetime
    event: str
    # Additive (slice 5): when a battle entry is a specific robot
    # version, robot_1/robot_2 carry the entry (version) id and these
    # fields tell battle-service which jar to run. Absent for legacy
    # battles, where battle-service looks the robot up as before.
    robot_1_url: Optional[str] = field(default=None)
    robot_2_url: Optional[str] = field(default=None)
    robot_1_name: Optional[str] = field(default=None)
    robot_2_name: Optional[str] = field(default=None)
    # Additive (slice 6, public ladders): per-battle rounds (access
    # divisions run fewer), the ladders this battle counts for, and
    # the exact robot versions fighting. Absent on older events.
    rounds: Optional[int] = field(default=None)
    ladder_contexts: Optional[list] = field(default=None)
    robot_1_version_id: Optional[str] = field(default=None)
    robot_2_version_id: Optional[str] = field(default=None)
    # Additive (battle-runner slice 3): SHA-256 of each side's jar
    # as recorded by robot-service at upload; battle-service
    # verifies the jar bytes against it before running. Absent on
    # older events / legacy robots without a recorded hash.
    robot_1_jar_sha256: Optional[str] = field(default=None)
    robot_2_jar_sha256: Optional[str] = field(default=None)
    # Additive (private-ladder battle retry): 1-based attempt
    # number on BattleCreated. A bounded retry of a battle that
    # failed before it started re-emits the SAME battle_id with
    # attempt+1; battle-service fences on it so a duplicate or
    # superseded attempt can never rerun (no reroll after start).
    # On BattleFailed (battle-service -> here, infra failure
    # before start only) it names the attempt that failed.
    # Absent on older events: attempt 1.
    attempt: Optional[int] = field(default=None)
    # BattleFailed only: short machine-readable infra reason
    # (queue_full, jar_unavailable, infra_before_start, ...).
    failure_reason: Optional[str] = field(default=None)

    @classmethod
    def battle_created(cls, championship_id: UUID, robot_1: UUID, robot_2: UUID,
                       robot_1_url=None, robot_2_url=None,
                       robot_1_name=None, robot_2_name=None,
                       rounds=None, ladder_contexts=None,
                       robot_1_version_id=None, robot_2_version_id=None,
                       robot_1_jar_sha256=None, robot_2_jar_sha256=None,
                       battle_id=None, attempt=1):
        # Issue #150: private-ladder battles pass a deterministic
        # battle_id (derived from championship + pairing + index)
        # so a retried/redelivered ChampionshipStarted re-emits the
        # SAME battles and every downstream dedupe (results recorder
        # on battle_id, battle-service seenBattles) collapses them
        # instead of running duplicates. The event id derives from
        # it too, so replays are recognisable as the same event.
        # Public-ladder battles keep fresh random ids: each
        # scheduling decision is a genuinely new battle.
        return cls(
            id=(uuid5(NAMESPACE_URL, f'battle-created:{battle_id}')
                if battle_id is not None else uuid4()),
            battle_id=battle_id if battle_id is not None else uuid4(),
            championship_id=championship_id,
            robot_1=robot_1,
            robot_2=robot_2,
            battle_result_robot_1=None,
            battle_result_robot_2=None,
            created_at=datetime.now(timezone.utc),
            event='BattleCreated',
            robot_1_url=robot_1_url,
            robot_2_url=robot_2_url,
            robot_1_name=robot_1_name,
            robot_2_name=robot_2_name,
            rounds=rounds,
            ladder_contexts=ladder_contexts,
            robot_1_version_id=robot_1_version_id,
            robot_2_version_id=robot_2_version_id,
            robot_1_jar_sha256=robot_1_jar_sha256,
            robot_2_jar_sha256=robot_2_jar_sha256,
            attempt=attempt,
        )

    @classmethod
    def decode(cls, message):
        return cls(
            id=UUID(message['id']),
            battle_id=UUID(message['battle_id']),
            championship_id=UUID(message['championship_id']),
            robot_1=UUID(message['robot_1']),
            robot_2=UUID(message['robot_2']),
            battle_result_robot_1=message[
                'battle_result_robot_1'] if 'battle_result_robot_1' in message else None,
            battle_result_robot_2=message[
                'battle_result_robot_2'] if 'battle_result_robot_2' in message else None,
            created_at=datetime.fromisoformat(message['created_at']),
            event=message['event'],
            robot_1_url=message.get('robot_1_url'),
            robot_2_url=message.get('robot_2_url'),
            robot_1_name=message.get('robot_1_name'),
            robot_2_name=message.get('robot_2_name'),
            rounds=message.get('rounds'),
            ladder_contexts=message.get('ladder_contexts'),
            robot_1_version_id=message.get('robot_1_version_id'),
            robot_2_version_id=message.get('robot_2_version_id'),
            robot_1_jar_sha256=message.get('robot_1_jar_sha256'),
            robot_2_jar_sha256=message.get('robot_2_jar_sha256'),
            attempt=message.get('attempt'),
            failure_reason=message.get('failure_reason'),
        )


@dataclass
class ChampionshipEvent:
    id: UUID
    championship_id: UUID
    championship_name: Optional[str]
    robots: Optional[list]
    created_at: datetime
    event: str
    # Additive (slice 5, private ladders): entries snapshot the chosen
    # robot versions; visibility/owner travel with the event so a
    # replayed ChampionshipCreated can never resurrect a private
    # ladder as public. All absent on pre-slice-5 events.
    entries: Optional[list] = field(default=None)
    battles_per_pairing: Optional[int] = field(default=None)
    visibility: Optional[str] = field(default=None)
    owner_id: Optional[str] = field(default=None)
    # Legacy tournament fields (feature removed 2026-12-04): kept so
    # old events still decode during replay; never written anymore.
    kind: Optional[str] = field(default=None)
    format: Optional[str] = field(default=None)

    @classmethod
    def championship_created(cls, championship_id: UUID, championship_name: str,
                             robots: list, entries=None,
                             battles_per_pairing=None, visibility=None,
                             owner_id=None, kind=None, format=None):

        return cls(
            id=uuid4(),
            championship_id=championship_id,
            championship_name=championship_name,
            robots=robots,
            created_at=datetime.now(timezone.utc),
            event='ChampionshipCreated',
            entries=entries,
            battles_per_pairing=battles_per_pairing,
            visibility=visibility,
            owner_id=str(owner_id) if owner_id else None,
            kind=kind,
            format=format,
        )

    @classmethod
    def championship_started(cls, championship_id: UUID, robots: list,
                             entries=None, battles_per_pairing=None,
                             kind=None, format=None):

        return cls(
            id=uuid4(),
            championship_id=championship_id,
            championship_name=None,
            robots=robots,
            created_at=datetime.now(timezone.utc),
            event='ChampionshipStarted',
            entries=entries,
            battles_per_pairing=battles_per_pairing,
            kind=kind,
            format=format,
        )

    @classmethod
    def championship_deleted(cls, championship_id: UUID):

        return cls(
            id=uuid4(),
            championship_id=championship_id,
            championship_name=None,
            robots=None,
            created_at=datetime.now(timezone.utc),
            event='ChampionshipDeleted',
        )

    @classmethod
    def decode(cls, message):
        return cls(
            id=UUID(message['id']),
            championship_id=UUID(message['championship_id']),
            championship_name=(
                message['championship_name'] if 'championship_name' in message else None
            ),
            robots=(
                [UUID(robot_id) for robot_id in message['robots']]
                if message.get('robots') else None
            ),
            created_at=datetime.fromisoformat(message['created_at']),
            event=message['event'],
            entries=message.get('entries'),
            battles_per_pairing=message.get('battles_per_pairing'),
            visibility=message.get('visibility'),
            owner_id=message.get('owner_id'),
            kind=message.get('kind'),
            format=message.get('format'),
        )


def decode_message(message):
    try:
        if 'Battle' in message['event']:
            return BattleEvent.decode(message)
        elif 'Championship' in message['event']:
            return ChampionshipEvent.decode(message)
    except Exception:
        # Poison/legacy message: log with traceback, return None so
        # the supervised consumer skips it instead of dying.
        getLogger(__name__).exception(
            'Failed to decode message: %r', message)
        return None
