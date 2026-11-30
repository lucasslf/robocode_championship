# Smoke test robots

Two minimal Robocode robots (`SmokeBotA`, `SmokeBotB`, package `smoke`)
used only by the baseline smoke test. They move, spin their guns, and fire
on scan — nothing more.

They are compiled by the CI workflow against
`battle-service/lib/robocode.jar` and jarred as
`smoke.SmokeBotA_1.0.jar` / `smoke.SmokeBotB_1.0.jar`. The jar name matters:
battle-service derives the Robocode robot name from the file name up to the
first `_`, so `smoke.SmokeBotA_1.0.jar` becomes `smoke.SmokeBotA`.

Run the smoke test locally with Docker:

```sh
cd battle-service && mvn -q -B package -DskipTests && cd ..
# (the repo's mvnw is broken — its .mvn/wrapper/ files were never committed —
# so use a system Maven install instead)
# build the robot jars (needs a JDK on PATH)
mkdir -p smoke-test/build
javac -cp battle-service/lib/robocode.jar -d smoke-test/build smoke-test/SmokeBotA.java smoke-test/SmokeBotB.java
cp smoke-test/SmokeBotA.properties smoke-test/build/smoke/
cp smoke-test/SmokeBotB.properties smoke-test/build/smoke/
(cd smoke-test/build && jar cf ../smoke.SmokeBotA_1.0.jar smoke/SmokeBotA.class smoke/SmokeBotA.properties)
(cd smoke-test/build && jar cf ../smoke.SmokeBotB_1.0.jar smoke/SmokeBotB.class smoke/SmokeBotB.properties)
# Each jar must contain its .properties file next to the class, or Robocode
# rejects the robot as invalid.
# .env must match the DB credentials hardcoded in
# robot-service/robot_service/infra/db.py (see the CI workflow for how)
docker compose up -d --build
bash scripts/smoke-test.sh
docker compose down -v
```
