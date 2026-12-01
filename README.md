# robocode_championship
This is a side project to practice different concepts. It is a system to manage Robocode tournaments. 

Currently only backend. 


## robot-service

API - Basic CRUD - Relational DB - Kafka - Python

Responsible for the robot catalog.
Sends events after changing robot states

Next steps:

- Add robot states
- Add ELO Rating


## championship-service

API - Event sourcing - Kafka - Python

Responsible for Championships capabilities.
* Set up a Championship
1. robot-service validate robots after championship created event
2. championship is ready to be started after "Championship Validated" event
* Start a Championship

Next steps:

- Add current state projection stored in mongodb
- Trigger championship finished event when last battle finishes
- Add queries for chapionship results and statistics
- Add battle state projection stored in mongodb 

## battle-service

Event driven - Document DB - Kafka - Spring/spring-boot - Java

Responsible for running battles on the lean in-process engine
(`battle-engine`). It runs a battle at a time when it detects a battle
created event. It downloads the Robots to store them locally when it
detects a Robot Created event. Every battle produces a replayable
recording, stored in MongoDB (`battle_recordings` collection, one
document per event).

Next steps:

- Error handling
- Send robot downloaded event

## battle-engine

Pure Java 21, zero dependencies — the lean Robocode-core replacement
(Phase 4). It runs battles in-process (loaded by battle-service), so
there is no separate runner process and no Robocode jar left in the
system. Existing Java robot jars keep working: the engine provides
the `robocode.*` base classes they were compiled against. Battles
are recorded turn by turn as JSON Lines; see
`battle-engine/README.md` and the `RecordingReader` replay tool.

---

## Testing and CI

Every PR runs `.github/workflows/smoke-test.yml` (workflow "Smoke test"),
four jobs in parallel:

| Job | What it runs |
| --- | --- |
| Python tests | pytest for robot-service and championship-service, with coverage, plus `ruff check --select F` (pyflakes rules only) |
| Battle-engine self-test | `sh battle-engine/build.sh` — the engine's plain-Java self-test |
| Battle-service tests | `mvn -f battle-service/pom.xml test` — JUnit 5 + Mockito |
| Smoke test | Full stack from docker-compose: the happy path (`scripts/smoke-test.sh`), then the failure path and the 3-robot case (`scripts/smoke-test-extended.sh`) |

Run the suites locally:

```bash
# Python (from the repo root; each service has its own requirements.txt)
python -m pytest robot-service/test -q
python -m pytest championship-service/test -q

# Battle engine (no dependencies, plain javac/java)
sh battle-engine/build.sh

# Battle-service unit tests need the engine installed first, and
# Maven Central, which the dev VM cannot reach (Java HTTP clients
# are blocked from the egress proxy there). They run in CI; see the
# workflow for the exact commands.
mvn -B -f battle-engine/pom.xml install -DskipTests
mvn -B -f battle-service/pom.xml test

Robot uploads are scanned for malicious code at submission time (see
`robot-service/robot_service/infra/scanner.py`): the scan rejects jars
that reference dangerous APIs or break structural limits, before the
robot is saved or announced. Already-stored jars are not re-checked on
upload — audit them with the read-only backfill
`python robot-service/scripts/scan_stored_robots.py`, which reports
hits and never deletes anything.
```

Known limits: battle-service's `BattleManager` happy path (running a
battle in-process on the engine) is covered by a unit test that
compiles two test robots, jars them, runs a short fixed-seed battle
and checks the BattleFinished event plus a replayable recording —
but a full 50-round battle is still covered only by the end-to-end
smoke test. Two tests in `battle-service/src/test` need a real local
HTTP server and fail on the dev VM, where Java TCP is blocked; they
pass in CI.

General roadmap:

- Ranking Service: general ranking independent of championship with general statistics about the robots
- Possibly add a frontend
- Users and auth?
