from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Optional
from uuid import UUID as PyUUID, uuid4


@dataclass
class RobotEvent:
    id: PyUUID
    robot_id: PyUUID
    robot_name: str
    robot_url: str
    created_at: datetime
    event: str
    # Additive fields (app slice 2). Existing consumers read
    # robot_id/robot_name/robot_url/event and ignore the rest.
    owner_id: Optional[str] = field(default=None)
    ai_built: Optional[bool] = field(default=None)
    version_id: Optional[str] = field(default=None)
    version_label: Optional[str] = field(default=None)
    # Battle-runner slice 3: SHA-256 of the active version's jar,
    # recorded at upload; battle-service verifies the downloaded
    # jar against it before running. Null only for pre-slice-3
    # versions whose stored jar could not be re-hashed.
    jar_sha256: Optional[str] = field(default=None)
    # Phase 1.5 runtime declaration of the active version
    # (docs/phase-1.5-agentic.md). Additive: consumers that do
    # not know them ignore them; Phase 2 scheduling/runner
    # slices will read them instead of assuming java/jvm.
    language: Optional[str] = field(default=None)
    runtime: Optional[str] = field(default=None)
    protocol_version: Optional[str] = field(default=None)

    @classmethod
    def robot_created(cls, robot):
        """robot is a Robot model."""
        data = robot.serialize()
        active = data.get('active_version') or {}
        return cls(
            id=uuid4(),
            robot_id=PyUUID(str(data['id'])),
            robot_name=data['name'],
            robot_url=data['url'],
            created_at=datetime.now(timezone.utc),
            event='RobotCreated',
            owner_id=data.get('owner_id'),
            ai_built=data.get('ai_built'),
            version_id=active.get('id'),
            version_label=active.get('version_label'),
            jar_sha256=active.get('jar_sha256'),
            language=active.get('language'),
            runtime=active.get('runtime'),
            protocol_version=active.get('protocol_version'),
        )


@dataclass
class ChampionshipEvent:
    id: PyUUID
    championship_id: PyUUID
    created_at: datetime
    event: str

    @classmethod
    def championship_invalidated(cls, championship_id):
        return cls(
            id=uuid4(),
            championship_id=championship_id,
            created_at=datetime.now(timezone.utc),
            event='ChampionshipInvalidated',
        )

    @classmethod
    def championship_validated(cls, championship_id):
        return cls(
            id=uuid4(),
            championship_id=championship_id,
            created_at=datetime.now(timezone.utc),
            event='ChampionshipValidated',
        )
