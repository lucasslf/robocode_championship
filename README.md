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

Responsible for running battles on Robocode. It runs a battle at a time when it detects a battle created event.
It downloads the Robots to store them in the Robocode local storage when it detects a Robot Created event.

Next steps:

- Error handling
- Send robot downloaded event

## robocode-battle-runner

Pure Java - Robocode

Wrapper around Robocode, it is necessary because Robocode needs to run as a stand alone process due to it having its own classloader and it not working well with spring-boot's class loader.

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

# Battle-service unit tests need Maven Central, which the dev VM cannot
# reach (Java HTTP clients are blocked from the egress proxy there).
# They run in CI; see the workflow for the exact command.

Robot uploads are scanned for malicious code at submission time (see
`robot-service/robot_service/infra/scanner.py`): the scan rejects jars
that reference dangerous APIs or break structural limits, before the
robot is saved or announced. Already-stored jars are not re-checked on
upload — audit them with the read-only backfill
`python robot-service/scripts/scan_stored_robots.py`, which reports
hits and never deletes anything.
```

Known limits: battle-service's `BattleManager` happy path (spawning the
Robocode runner process) is covered only by the end-to-end smoke test —
there is no seam to unit-test the process spawn. Two `@Disabled` tests in
`battle-service/src/test` document real bugs found while writing this
suite instead of fixing them here: `BattleManager` throws
NullPointerException when a robot is missing from the repository, and
`RobotDownloader` never creates the `robots/` directory, so a download
fails silently when the directory does not exist.

General roadmap:

- Ranking Service: general ranking independent of championship with general statistics about the robots
- Possibly add a frontend
- Users and auth?
