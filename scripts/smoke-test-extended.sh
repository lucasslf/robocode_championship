#!/usr/bin/env bash
# Extended smoke test for the Robocode Championship stack.
# Runs after scripts/smoke-test.sh, against the same running stack.
# Covers what the happy path does not:
#   1. failure path — a championship naming a robot that does not exist
#      must end up "invalid", not stuck or started;
#   2. multi-robot — a 3-robot championship must run all 3 round-robin
#      battles (one per pair) and finish each of them;
#   3. private ladder — finite, participant-only: guests get 404,
#      the creator sees results, and its battle runs to finished;
#   4. tournament — public round-robin: guests see it, it runs once
#      and declares a winner.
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
    break
  fi
  if docker compose logs battle-service 2>/dev/null | grep -q "FAILED!"; then
    echo "a battle failed"
    docker compose logs battle-service 2>/dev/null | tail -n 100 || true
    exit 1
  fi
  sleep 2
done

if [ "$COUNT" -lt $((BASELINE + 3)) ]; then
  echo "only $((COUNT - BASELINE)) of 3 battles finished within timeout"
  docker compose logs battle-service 2>/dev/null | tail -n 100 || true
  exit 1
fi
echo "multi-robot passed: all 3 battles finished"

echo "== private ladder: create, visibility, run =="
LADDER_ID=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d "{\"name\":\"smoke-private\",\"visibility\":\"private\",\"battles_per_pairing\":1,\"entries\":[{\"robot_id\":\"$ROBOT_A_ID\"},{\"robot_id\":\"$ROBOT_B_ID\"}]}" \
  "$CHAMP_URL/championship/" | json_field "['id']")
echo "private ladder: $LADDER_ID"
# Guests and the public list must not see it; the creator must.
GUEST_STATUS=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$CHAMP_URL/championship/$LADDER_ID/results")
[ "$GUEST_STATUS" = "404" ] || { echo "guest could see private ladder (HTTP $GUEST_STATUS)"; exit 1; }
if $CURL "$CHAMP_URL/championship/" | grep -q "$LADDER_ID"; then
  echo "private ladder leaked into public list"; exit 1
fi
$CURL "${AUTH[@]}" "$CHAMP_URL/championship/mine" | grep -q "$LADDER_ID" || { echo "private ladder missing from creator's list"; exit 1; }
echo "private ladder visibility passed"
STATUS=""
for _ in $(seq 1 60); do
  STATUS=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$LADDER_ID" | json_field "['status']")
  echo "status: $STATUS"
  [ "$STATUS" = "ready" ] && break
  [ "$STATUS" = "invalid" ] && { echo "private ladder was invalidated"; exit 1; }
  sleep 2
done
[ "$STATUS" = "ready" ] || { echo "private ladder never became ready (last status: $STATUS)"; exit 1; }
$CURL "${AUTH[@]}" -X POST "$CHAMP_URL/championship/$LADDER_ID/start" >/dev/null
FINISHED=""
for _ in $(seq 1 300); do
  FINISHED=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$LADDER_ID/results" | json_field "['battles'][0]['status']" 2>/dev/null || true)
  [ "$FINISHED" = "finished" ] && break
  sleep 2
done
[ "$FINISHED" = "finished" ] || { echo "private ladder battle never finished"; exit 1; }

echo "== tournament: create public, run, winner =="
TOURNAMENT_ID=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d "{\"name\":\"smoke-cup\",\"kind\":\"tournament\",\"format\":\"round_robin\",\"visibility\":\"public\",\"battles_per_pairing\":1,\"entries\":[{\"robot_id\":\"$ROBOT_A_ID\"},{\"robot_id\":\"$ROBOT_B_ID\"}]}" \
  "$CHAMP_URL/championship/" | json_field "['id']")
echo "tournament: $TOURNAMENT_ID"
# Public: guests can see it and it is in the tournament list.
$CURL "$CHAMP_URL/championship/$TOURNAMENT_ID/results" >/dev/null
$CURL "$CHAMP_URL/championship/?kind=tournament" | grep -q "$TOURNAMENT_ID" || { echo "tournament missing from public tournament list"; exit 1; }
STATUS=""
for _ in $(seq 1 60); do
  STATUS=$($CURL "$CHAMP_URL/championship/$TOURNAMENT_ID" | json_field "['status']")
  echo "status: $STATUS"
  [ "$STATUS" = "ready" ] && break
  [ "$STATUS" = "invalid" ] && { echo "tournament was invalidated"; exit 1; }
  sleep 2
done
[ "$STATUS" = "ready" ] || { echo "tournament never became ready (last status: $STATUS)"; exit 1; }
$CURL "${AUTH[@]}" -X POST "$CHAMP_URL/championship/$TOURNAMENT_ID/start" >/dev/null
WINNER=""
for _ in $(seq 1 300); do
  WINNER=$($CURL "$CHAMP_URL/championship/$TOURNAMENT_ID/results" | python3 -c "import sys,json; d=json.load(sys.stdin); print((d['championship'].get('winner') or {}).get('robot_name') or '')" 2>/dev/null || true)
  [ -n "$WINNER" ] && break
  sleep 2
done
[ -n "$WINNER" ] || { echo "tournament never declared a winner"; exit 1; }
echo "tournament winner: $WINNER"
echo "== visualizer: battle replay page =="
BATTLE_ID=$($CURL "$CHAMP_URL/championship/$TOURNAMENT_ID/results" | json_field "['battles'][0]['battle_id']")
$CURL "http://localhost:3000/battles/$BATTLE_ID" | grep -q "battle-canvas" || { echo "visualizer page did not render replay"; exit 1; }
echo "visualizer passed (battle $BATTLE_ID)"
echo "== public ladders: schedule and standings =="
SCHEDULED=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d '{"limit":1}' "$CHAMP_URL/public-ladders/schedule" | json_field "['scheduled']")
echo "scheduled public ladder battles: $SCHEDULED"
[ "$SCHEDULED" = "1" ] || { echo "public ladder scheduler did not schedule"; exit 1; }
# The access-division battle (10 rounds) must finish and land in the
# human standings (dual-counted for mega, not run twice).
BATTLES=0
for _ in $(seq 1 300); do
  BATTLES=$($CURL "$CHAMP_URL/public-ladders/human/standings" | python3 -c "import sys,json; d=json.load(sys.stdin); print(sum(r['battles'] for r in d['divisions']['access']))" 2>/dev/null || echo 0)
  [ "$BATTLES" -ge 2 ] && break
  sleep 2
done
[ "$BATTLES" -ge 2 ] || { echo "public ladder battle never reached standings"; exit 1; }
echo "public ladder standings passed (access battles counted: $BATTLES)"

echo "EXTENDED SMOKE TEST PASSED"
