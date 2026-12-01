# Smoke test robots

Three minimal robots (`SmokeBotA`, `SmokeBotB`, `SmokeBotC`, package
`smoke`) used only by the smoke tests. A and B move, spin their guns,
and fire on scan; C patrols in a square and fires power 2. Nothing
more.

They are compiled by the CI workflow against the engine's `robocode.*`
API (`battle-engine/build/classes`, produced by `build.sh`) and jarred
as `smoke.SmokeBotA_1.0.jar` / `smoke.SmokeBotB_1.0.jar` /
`smoke.SmokeBotC_1.0.jar`. The jar name matters: the engine reads the
robot class from the jar's `.properties` file, and battle-service
derives the robot name from the file name up to the first `_`, so
`smoke.SmokeBotA_1.0.jar` becomes `smoke.SmokeBotA`.

Run the smoke test locally with Docker:

```sh
# build the robot jars (needs a JDK on PATH; build.sh compiles the
# engine classes the robots link against)
sh battle-engine/build.sh
mkdir -p smoke-test/build
javac -cp battle-engine/build/classes -d smoke-test/build smoke-test/SmokeBotA.java smoke-test/SmokeBotB.java smoke-test/SmokeBotC.java
cp smoke-test/SmokeBotA.properties smoke-test/build/smoke/
cp smoke-test/SmokeBotB.properties smoke-test/build/smoke/
cp smoke-test/SmokeBotC.properties smoke-test/build/smoke/
(cd smoke-test/build && jar cf ../smoke.SmokeBotA_1.0.jar smoke/SmokeBotA.class smoke/SmokeBotA.properties)
(cd smoke-test/build && jar cf ../smoke.SmokeBotB_1.0.jar smoke/SmokeBotB.class smoke/SmokeBotB.properties)
(cd smoke-test/build && jar cf ../smoke.SmokeBotC_1.0.jar smoke/SmokeBotC.class smoke/SmokeBotC.properties)
# Each jar must contain its .properties file next to the class, or the
# engine rejects the robot as having no robot.classname.
# .env must match the DB credentials hardcoded in
# robot-service/robot_service/infra/db.py (see the CI workflow for how)
docker compose up -d --build
bash scripts/smoke-test.sh
docker compose down -v
```
