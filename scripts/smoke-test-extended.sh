#!/usr/bin/env bash
# Extended smoke test for the Robocode Championship stack.
# Runs after scripts/smoke-test.sh, against the same running stack.
# Covers what the happy path does not:
#   1. failure path — a championship naming a robot that does not exist
#      must end up "invalid", not stuck or started;
#   2. multi-robot — a 3-robot championship must run all 3 round-robin
#      battles (one per pair) and finish each of them.
set -euo pipefail

CURL="curl -fsS --max-time 10"

ROBOT_URL="${ROBOT_URL:-http://localhost:8080}"
CHAMP_URL="${CHAMP_URL:-http://localhost:8081}"

json_field() { python3 -c "import sys,json; print(json.load(sys.stdin)$1)"; }

# Robot uploads require auth: log in as the seeded smoke admin
# (ADMIN_USERNAME/ADMIN_PASSWORD in .env; defaults match CI).
TOKEN=$($CURL -X POST -H 'Content-Type: application/json' \
  -d "{\"username\":\"${ADMIN_USERNAME:-smoke-admin}\",\"password\":\"${ADMIN_PASSWORD:-smoke-admin-password}\"}" \
  "$ROBOT_URL/auth/login" | json_field "['token']")
AUTH=(-H "Authorization: Bearer $TOKEN")

echo "== looking up the smoke robots uploaded by the base test =="
# The base smoke test already uploaded SmokeBotA and SmokeBotB to this
# stack; re-uploading the same names is rejected with 400, so look their
# IDs up by name instead. Only the third robot is a fresh upload.
robot_id_by_name() { $CURL "$ROBOT_URL/robots/" | python3 -c "import sys,json; print(next(r['id'] for r in json.load(sys.stdin) if r['name'] == sys.argv[1]))" "$1"; }
ROBOT_A_ID=$(robot_id_by_name SmokeBotA)
ROBOT_B_ID=$(robot_id_by_name SmokeBotB)
echo "== uploading the third robot for the multi-robot test =="
ROBOT_C_ID=$($CURL "${AUTH[@]}" -F "name=SmokeBotC" -F "ai_built=false" -F "file=@smoke-test/smoke.SmokeBotC_1.0.jar" "$ROBOT_URL/robots/" | json_field "['id']")
echo "robots: $ROBOT_A_ID $ROBOT_B_ID $ROBOT_C_ID"

echo "== failure path: championship with a bogus robot =="
BOGUS_ID="00000000-0000-0000-0000-000000000000"
BAD_CHAMP_ID=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d "{\"name\":\"smoke-invalid\",\"robots\":[\"$ROBOT_A_ID\",\"$BOGUS_ID\"]}" \
  "$CHAMP_URL/championship/" | json_field "['id']")
echo "championship: $BAD_CHAMP_ID"
STATUS=""
for _ in $(seq 1 60); do
  STATUS=$($CURL "$CHAMP_URL/championship/$BAD_CHAMP_ID" | json_field "['status']")
  echo "status: $STATUS"
  [ "$STATUS" = "invalid" ] && break
  [ "$STATUS" = "ready" ] && { echo "championship with a bogus robot became ready"; exit 1; }
  sleep 2
done
[ "$STATUS" = "invalid" ] || { echo "championship never became invalid (last status: $STATUS)"; exit 1; }
echo "failure path passed: bogus robot invalidates the championship"

echo "== multi-robot: 3-robot championship =="
CHAMP_ID=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d "{\"name\":\"smoke-multi\",\"robots\":[\"$ROBOT_A_ID\",\"$ROBOT_B_ID\",\"$ROBOT_C_ID\"]}" \
  "$CHAMP_URL/championship/" | json_field "['id']")
echo "championship: $CHAMP_ID"
STATUS=""
for _ in $(seq 1 60); do
  STATUS=$($CURL "$CHAMP_URL/championship/$CHAMP_ID" | json_field "['status']")
  echo "status: $STATUS"
  [ "$STATUS" = "ready" ] && break
  [ "$STATUS" = "invalid" ] && { echo "3-robot championship was invalidated"; exit 1; }
  sleep 2
done
[ "$STATUS" = "ready" ] || { echo "championship never became ready (last status: $STATUS)"; exit 1; }

echo "== starting 3-robot championship =="
$CURL "${AUTH[@]}" -X POST "$CHAMP_URL/championship/$CHAMP_ID/start" >/dev/null
STATUS=$($CURL "$CHAMP_URL/championship/$CHAMP_ID" | json_field "['status']")
echo "status after start: $STATUS"
[ "$STATUS" = "started" ] || { echo "championship did not start (status: $STATUS)"; exit 1; }

echo "== waiting for 3 battle results (up to 10 minutes) =="
# Count "Sending Battle Finished event" lines; the happy-path smoke test
# already ran one battle against this stack, so count from a baseline
# taken before this championship started.
BASELINE=$(docker compose logs battle-service 2>/dev/null | grep -c "Sending Battle Finished event" || true)
echo "baseline finished battles: $BASELINE"
for _ in $(seq 1 300); do
  COUNT=$(docker compose logs battle-service 2>/dev/null | grep -c "Sending Battle Finished event" || true)
  echo "finished battles: $COUNT (need $((BASELINE + 3)))"
  if [ "$COUNT" -ge $((BASELINE + 3)) ]; then
    echo "EXTENDED SMOKE TEST PASSED"
    exit 0
  fi
  if docker compose logs battle-service 2>/dev/null | grep -q "FAILED!"; then
    echo "a battle failed"
    docker compose logs battle-service 2>/dev/null | tail -n 100 || true
    exit 1
  fi
  sleep 2
done

echo "only $((COUNT - BASELINE)) of 3 battles finished within timeout"
docker compose logs battle-service 2>/dev/null | tail -n 100 || true
exit 1
