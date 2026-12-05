#!/bin/sh
# Build + self-test battle-engine with plain javac/java (no Maven
# downloads needed). Used locally and by CI.
# Usage: sh battle-engine/build.sh [test|demo]
set -e
cd "$(dirname "$0")"

MAIN_OUT=build/classes
TEST_OUT=build/test-classes

mkdir -p "$MAIN_OUT" "$TEST_OUT"

echo "== compiling battle-engine (main) =="
find src/main/java -name '*.java' > build/main-sources.txt
javac --release 21 -d "$MAIN_OUT" @build/main-sources.txt

echo "== compiling battle-engine (self-test) =="
find src/test/java -name '*.java' > build/test-sources.txt
javac --release 21 -cp "$MAIN_OUT" -d "$TEST_OUT" @build/test-sources.txt

if [ "$1" = "demo" ]; then
    echo "== demo battle: SmokeBotA vs SmokeBotB (full defaults) =="
    exec java -cp "$MAIN_OUT" lucasslf.battle_engine.DemoBattle \
        00000000-0000-0000-0000-000000000001 \
        ../reference-battles/smoke.SmokeBotA_1.0.jar \
        ../reference-battles/smoke.SmokeBotB_1.0.jar \
        --recording build/demo-recording.jsonl
fi

echo "== running EngineSelfTest =="
# PHASE2_ROBOTS_ENABLED=true for this test process only: the Phase 2
# protocol conformance checks need the kill-switch on (default off
# everywhere else; the gate checks spawn child JVMs with it
# unset/false/invalid to prove the off state blocks). Phase 1
# checks do not read the flag.
PHASE2_ROBOTS_ENABLED=true exec java -cp "$MAIN_OUT:$TEST_OUT" lucasslf.battle_engine.EngineSelfTest
