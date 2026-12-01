#!/usr/bin/env bash
# Rebuild the committed scanner fixture jars from the Java sources here.
# The tests use the committed jars directly (the python-tests CI job has
# no JDK), so rebuild and commit the jars again after editing a source.
# Run from this directory.
set -euo pipefail

ROBOCODE_JAR=../../../battle-service/lib/robocode.jar

mkdir -p build jars
javac -cp "$ROBOCODE_JAR" -d build src/*.java

for src in src/*.java; do
    name=$(basename "$src" .java)
    cp "src/$name.properties" "build/fixtures/"
    (cd build && jar cf "../jars/$name.jar" "fixtures/$name.class" "fixtures/$name.properties")
done

# The three smoke robots are the benign fixtures: build them the same
# way the CI smoke-test job does.
SMOKE=../../../smoke-test
javac -cp "$ROBOCODE_JAR" -d build "$SMOKE/SmokeBotA.java" "$SMOKE/SmokeBotB.java" "$SMOKE/SmokeBotC.java"
for bot in SmokeBotA SmokeBotB SmokeBotC; do
    cp "$SMOKE/$bot.properties" build/smoke/
    (cd build && jar cf "../jars/smoke.${bot}_1.0.jar" "smoke/$bot.class" "smoke/$bot.properties")
done

ls -l jars/
