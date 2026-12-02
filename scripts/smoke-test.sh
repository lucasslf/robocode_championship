#!/usr/bin/env bash
# Baseline smoke test for the Robocode Championship stack.
# Assumes the stack is already up (docker compose up -d --build) and the
# smoke robot jars exist at smoke-test/smoke.SmokeBotA_1.0.jar and
# smoke-test/smoke.SmokeBotB_1.0.jar (built by the CI workflow).
#
# Flow: upload two robots -> create a championship -> wait for it to become
# ready (robot-service validates the robots over Kafka) -> start it -> wait
# for battle-service to send the Battle Finished event.
set -euo pipefail

CURL="curl -fsS --max-time 10"

ROBOT_URL="${ROBOT_URL:-http://localhost:8080}"
CHAMP_URL="${CHAMP_URL:-http://localhost:8081}"

json_field() { python3 -c "import sys,json; print(json.load(sys.stdin)$1)"; }


echo "== waiting for robot-service =="
for _ in $(seq 1 60); do
  if $CURL "$ROBOT_URL/robots/" >/dev/null 2>&1; then break; fi
  sleep 2
done
$CURL "$ROBOT_URL/robots/" >/dev/null || { echo "robot-service never became ready"; exit 1; }
echo "robot-service is up"

# Robot uploads require auth: log in as the seeded smoke admin
# (ADMIN_USERNAME/ADMIN_PASSWORD in .env; defaults match CI).
TOKEN=$($CURL -X POST -H 'Content-Type: application/json' \
  -d "{\"username\":\"${ADMIN_USERNAME:-smoke-admin}\",\"password\":\"${ADMIN_PASSWORD:-smoke-admin-password}\"}" \
  "$ROBOT_URL/auth/login" | json_field "['token']")
AUTH=(-H "Authorization: Bearer $TOKEN")

echo "== uploading smoke robots =="
ROBOT_A_ID=$($CURL "${AUTH[@]}" -F "name=SmokeBotA" -F "ai_built=false" -F "file=@smoke-test/smoke.SmokeBotA_1.0.jar" "$ROBOT_URL/robots/" | json_field "['id']")
ROBOT_B_ID=$($CURL "${AUTH[@]}" -F "name=SmokeBotB" -F "ai_built=false" -F "file=@smoke-test/smoke.SmokeBotB_1.0.jar" "$ROBOT_URL/robots/" | json_field "['id']")
echo "robot A: $ROBOT_A_ID"
echo "robot B: $ROBOT_B_ID"

echo "== waiting for championship-service =="
# Any HTTP response (even a 404 for a bogus id) proves the service is up;
# curl without -f exits 0 on any response, non-zero on connection failure.
for _ in $(seq 1 60); do
  if curl -s --max-time 5 -o /dev/null "$CHAMP_URL/championship/00000000-0000-0000-0000-000000000000"; then break; fi
  sleep 2
done
curl -s --max-time 5 -o /dev/null "$CHAMP_URL/championship/00000000-0000-0000-0000-000000000000" || { echo "championship-service never became ready"; exit 1; }
echo "championship-service is up"

echo "== creating championship =="
CHAMP_ID=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d "{\"name\":\"smoke\",\"robots\":[\"$ROBOT_A_ID\",\"$ROBOT_B_ID\"]}" \
  "$CHAMP_URL/championship/" | json_field "['id']")
echo "championship: $CHAMP_ID"

echo "== waiting for championship to become ready =="
STATUS=""
for _ in $(seq 1 60); do
  STATUS=$($CURL "$CHAMP_URL/championship/$CHAMP_ID" | json_field "['status']")
  echo "status: $STATUS"
  [ "$STATUS" = "ready" ] && break
  [ "$STATUS" = "invalid" ] && { echo "championship was invalidated"; exit 1; }
  sleep 2
done
[ "$STATUS" = "ready" ] || { echo "championship never became ready (last status: $STATUS)"; exit 1; }

echo "== starting championship =="
$CURL "${AUTH[@]}" -X POST "$CHAMP_URL/championship/$CHAMP_ID/start" >/dev/null
STATUS=$($CURL "$CHAMP_URL/championship/$CHAMP_ID" | json_field "['status']")
echo "status after start: $STATUS"
[ "$STATUS" = "started" ] || { echo "championship did not start (status: $STATUS)"; exit 1; }

echo "== waiting for a battle result (up to 10 minutes) =="
# BattleManager sends the Battle Finished event after the in-process
# engine run; "FAILED!" is the fast-fail it prints when the battle
# cannot run (missing robot, unloadable jar, engine error).
for _ in $(seq 1 300); do
  if docker compose logs battle-service 2>/dev/null | grep -q "Sending Battle Finished event"; then
    echo "battle finished:"
    docker compose logs battle-service 2>/dev/null | grep "Sending Battle Finished event" | tail -2
    # Results slice: BattleFinished must be persisted and queryable,
    # with standings computed (issues #2/#10).
    echo "== checking persisted results =="
    for _ in $(seq 1 30); do
      FINISHED=$($CURL "$CHAMP_URL/championship/$CHAMP_ID/results" | json_field "['battles'][0]['status']" 2>/dev/null || true)
      [ "$FINISHED" = "finished" ] && break
      sleep 2
    done
    [ "$FINISHED" = "finished" ] || { echo "battle result not persisted"; exit 1; }
    APS=$($CURL "$CHAMP_URL/championship/$CHAMP_ID/standings" | json_field "[0]['aps']")
    echo "standings leader APS: $APS"
    echo "SMOKE TEST PASSED"
    exit 0
  fi
  if docker compose logs battle-service 2>/dev/null | grep -q "FAILED!"; then
    echo "battle failed"
    docker compose logs battle-service 2>/dev/null | tail -n 100 || true
    exit 1
  fi
  sleep 2
done

echo "no battle result within timeout"
docker compose logs battle-service 2>/dev/null | tail -n 100 || true
exit 1
