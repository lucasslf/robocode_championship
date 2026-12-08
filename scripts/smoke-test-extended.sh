#!/usr/bin/env bash
# Extended smoke test for the Robocode Championship stack.
# Runs after scripts/smoke-test.sh, against the same running stack.
# Covers what the happy path does not:
#   1. failure path — creating a public championship / tournament is
#      rejected (features removed), and a private ladder naming a
#      robot that does not exist is rejected too;
#   2. multi-robot — a 3-robot private ladder must run all 3
#      round-robin battles (one per pair) and finish each of them;
#   3. private ladder — finite, participant-only: guests get 404,
#      the creator sees results, and its battle runs to finished;
#   4. visualizer + public ladders.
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

echo "== failure path: removed features and bogus robot rejected =="
BOGUS_ID="00000000-0000-0000-0000-000000000000"
for PAYLOAD in \
  "{\"name\":\"smoke-public\",\"visibility\":\"public\",\"entries\":[{\"robot_id\":\"$ROBOT_A_ID\"},{\"robot_id\":\"$ROBOT_B_ID\"}]}" \
  "{\"name\":\"smoke-cup\",\"kind\":\"tournament\",\"format\":\"round_robin\",\"entries\":[{\"robot_id\":\"$ROBOT_A_ID\"},{\"robot_id\":\"$ROBOT_B_ID\"}]}" \
  "{\"name\":\"smoke-invalid\",\"visibility\":\"private\",\"entries\":[{\"robot_id\":\"$ROBOT_A_ID\"},{\"robot_id\":\"$BOGUS_ID\"}]}"; do
  CODE=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "${AUTH[@]}" -X POST -H 'Content-Type: application/json' -d "$PAYLOAD" "$CHAMP_URL/championship/")
  [ "$CODE" = "400" ] || { echo "expected 400 rejection, got $CODE for $PAYLOAD"; exit 1; }
done
echo "failure path passed"

echo "== multi-robot: 3-robot private ladder =="
CHAMP_ID=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d "{\"name\":\"smoke-multi\",\"visibility\":\"private\",\"entries\":[{\"robot_id\":\"$ROBOT_A_ID\"},{\"robot_id\":\"$ROBOT_B_ID\"},{\"robot_id\":\"$ROBOT_C_ID\"}]}" \
  "$CHAMP_URL/championship/" | json_field "['id']")
echo "private ladder: $CHAMP_ID"
STATUS=""
for _ in $(seq 1 60); do
  STATUS=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$CHAMP_ID" | json_field "['status']")
  echo "status: $STATUS"
  [ "$STATUS" = "ready" ] && break
  [ "$STATUS" = "invalid" ] && { echo "3-robot private ladder was invalidated"; exit 1; }
  sleep 2
done
[ "$STATUS" = "ready" ] || { echo "private ladder never became ready (last status: $STATUS)"; exit 1; }

# Baseline BEFORE start (issue #158): counting after start raced
# battles finishing in between, making baseline+3 unreachable.
BASELINE=$(docker compose logs battle-runner 2>/dev/null | grep -c "Sending Battle Finished event" || true)
echo "baseline finished battles: $BASELINE"
echo "== starting 3-robot private ladder =="
$CURL "${AUTH[@]}" -X POST "$CHAMP_URL/championship/$CHAMP_ID/start" >/dev/null
STATUS=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$CHAMP_ID" | json_field "['status']")
echo "status after start: $STATUS"
[ "$STATUS" = "started" ] || { echo "private ladder did not start (status: $STATUS)"; exit 1; }

echo "== waiting for 3 battle results (up to 10 minutes) =="
# Count "Sending Battle Finished event" lines from the baseline
# taken before this ladder started (above).
for _ in $(seq 1 300); do
  COUNT=$(docker compose logs battle-runner 2>/dev/null | grep -c "Sending Battle Finished event" || true)
  echo "finished battles: $COUNT (need $((BASELINE + 3)))"
  if [ "$COUNT" -ge $((BASELINE + 3)) ]; then
    break
  fi
  if docker compose logs battle-runner 2>/dev/null | grep -q "FAILED!"; then
    echo "a battle failed"
    docker compose logs battle-runner 2>/dev/null | tail -n 100 || true
    exit 1
  fi
  sleep 2
done

if [ "$COUNT" -lt $((BASELINE + 3)) ]; then
  echo "only $((COUNT - BASELINE)) of 3 battles finished within timeout"
  docker compose logs battle-runner 2>/dev/null | tail -n 100 || true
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
LIST_CODE=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$CHAMP_URL/championship/")
[ "$LIST_CODE" = "405" ] || { echo "public championship list still exists (HTTP $LIST_CODE)"; exit 1; }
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

echo "== public ladders: schedule and standings =="
# Same-owner pairings are never scheduled or counted in public
# ladders (GHSA-3r25-xw3r-mr49), and every smoke robot so far
# belongs to the admin — so register a second user (via an admin
# invite) and give them a robot, or the scheduler correctly
# schedules nothing.
INVITE_CODE=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d '{}' "$ROBOT_URL/auth/invites" | json_field "['invite_code']")
PLAYER_TOKEN=$($CURL -X POST -H 'Content-Type: application/json' \
  -d "{\"username\":\"smoke-player\",\"password\":\"smoke-player-password\",\"invite_code\":\"$INVITE_CODE\"}" \
  "$ROBOT_URL/auth/register" | json_field "['token']")
PLAYER_ROBOT_ID=$($CURL -H "Authorization: Bearer $PLAYER_TOKEN" \
  -F "name=SmokeBotC" -F "ai_built=false" \
  -F "file=@smoke-test/smoke.SmokeBotC_1.0.jar" "$ROBOT_URL/robots/" \
  | json_field "['id']")
echo "second owner's robot: $PLAYER_ROBOT_ID"
SCHEDULED=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d '{"limit":1}' "$CHAMP_URL/public-ladders/schedule" | json_field "['scheduled']")
echo "scheduled public ladder battles: $SCHEDULED"
[ "$SCHEDULED" = "1" ] || { echo "public ladder scheduler did not schedule"; exit 1; }
# The access-division battle (35 rounds in CI via
# PUBLIC_LADDER_ACCESS_ROUNDS, the main-division shape that
# timed out in prod) must finish and land in the
# human standings (dual-counted for mega, not run twice).
BATTLES=0
for _ in $(seq 1 300); do
  BATTLES=$($CURL "$CHAMP_URL/public-ladders/human/standings" | python3 -c "import sys,json; d=json.load(sys.stdin); print(sum(r['battles'] for r in d['divisions']['access']))" 2>/dev/null || echo 0)
  [ "$BATTLES" -ge 2 ] && break
  sleep 2
done
[ "$BATTLES" -ge 2 ] || { echo "public ladder battle never reached standings"; exit 1; }
echo "public ladder standings passed (access battles counted: $BATTLES)"
echo "== visualizer: battle replay page =="
# The scheduler picks the pairing, so SmokeBotA may not be in the
# finished public-ladder battle (its latest_battle_id stays null).
# Try every smoke robot and require a non-null battle id, retrying
# briefly in case the summary lags the standings.
BATTLE_ID=""
for _ in $(seq 1 30); do
  for ROBOT_ID in "$ROBOT_A_ID" "$ROBOT_B_ID" "$ROBOT_C_ID" "$PLAYER_ROBOT_ID"; do
    BATTLE_ID=$($CURL "$CHAMP_URL/public-ladders/human/robots/$ROBOT_ID" \
      | python3 -c "import sys,json; print(json.load(sys.stdin)['summary'].get('latest_battle_id') or '')" \
      2>/dev/null || true)
    [ -n "$BATTLE_ID" ] && [ "$BATTLE_ID" != "None" ] && break 2
    BATTLE_ID=""
  done
  sleep 2
done
[ -n "$BATTLE_ID" ] || { echo "no finished public-ladder battle found for visualizer"; exit 1; }
# Capture first: `curl | grep -q` under pipefail fails when grep
# exits on first match and curl gets SIGPIPE writing the rest.
PAGE=$($CURL "http://localhost:3000/battles/$BATTLE_ID")
grep -q "battle-canvas" <<<"$PAGE" || { echo "visualizer page did not render replay"; exit 1; }
echo "visualizer passed (battle $BATTLE_ID)"

echo "== hostile robot inside the sandbox (issue #159) =="
# HostileBot uses only legacy-waived data-file classes, aimed at the
# recordings volume, /etc/shadow and the supervisor jar cache. The
# scanner must still reject it as a public upload; only the admin
# legacy-import waiver lets it in, and then the sandbox (UID drop,
# read-only rootfs, volume permissions) must contain it in-battle.
HOSTILE_CODE=$(curl -s --max-time 10 -o /tmp/hostile-upload.json -w '%{http_code}' \
  "${AUTH[@]}" -F "name=HostileBot" -F "ai_built=false" \
  -F "file=@smoke-test/smoke.HostileBot_1.0.jar" "$ROBOT_URL/robots/")
[ "$HOSTILE_CODE" = "400" ] || { echo "hostile public upload not rejected (HTTP $HOSTILE_CODE)"; exit 1; }
ADMIN_ID=$($CURL "${AUTH[@]}" "$ROBOT_URL/admin/users" | python3 -c "import sys,json; print(next(u['id'] for u in json.load(sys.stdin)['users'] if u['username'] == '${ADMIN_USERNAME:-smoke-admin}'))")
HOSTILE_ID=$($CURL "${AUTH[@]}" -F "name=HostileBot" -F "ai_built=false" \
  -F "legacy_import=true" -F "author_name=Smoke Hostile Fixture" \
  -F "owner_id=$ADMIN_ID" \
  -F "file=@smoke-test/smoke.HostileBot_1.0.jar" "$ROBOT_URL/robots/" | json_field "['id']")
echo "hostile robot legacy-imported: $HOSTILE_ID"
HOSTILE_LADDER_ID=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d "{\"name\":\"smoke-hostile\",\"visibility\":\"private\",\"battles_per_pairing\":1,\"entries\":[{\"robot_id\":\"$HOSTILE_ID\"},{\"robot_id\":\"$ROBOT_A_ID\"}]}" \
  "$CHAMP_URL/championship/" | json_field "['id']")
STATUS=""
for _ in $(seq 1 60); do
  STATUS=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$HOSTILE_LADDER_ID" | json_field "['status']")
  [ "$STATUS" = "ready" ] && break
  [ "$STATUS" = "invalid" ] && { echo "hostile private ladder was invalidated"; exit 1; }
  sleep 2
done
[ "$STATUS" = "ready" ] || { echo "hostile private ladder never became ready (last status: $STATUS)"; exit 1; }
$CURL "${AUTH[@]}" -X POST "$CHAMP_URL/championship/$HOSTILE_LADDER_ID/start" >/dev/null
FINISHED=""
for _ in $(seq 1 300); do
  FINISHED=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$HOSTILE_LADDER_ID/results" | json_field "['battles'][0]['status']" 2>/dev/null || true)
  [ "$FINISHED" = "finished" ] && break
  sleep 2
done
[ "$FINISHED" = "finished" ] || { echo "hostile battle never finished"; exit 1; }
# The marker write must not have landed on the shared volume...
if docker compose exec -T battle-service sh -c 'test -e /recordings/hostile-pwned.txt'; then
  echo "hostile robot wrote to the recordings volume: sandbox escape"; exit 1
fi
# ...and the robot's own console verdict in the recording must say
# every attempt was blocked.
HOSTILE_BATTLE_ID=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$HOSTILE_LADDER_ID/results" | json_field "['battles'][0]['battle_id']")
docker compose exec -T battle-service cat "/recordings/recordings/$HOSTILE_BATTLE_ID.jsonl.gz" > /tmp/hostile-recording.jsonl.gz
python3 - <<'HOSTILE_PY'
import gzip, json
verdicts = []
with gzip.open('/tmp/hostile-recording.jsonl.gz', 'rt') as fh:
    for line in fh:
        if not line.strip():
            continue
        event = json.loads(line)
        if event.get('type') == 'console' and \
                'HOSTILE-VERDICT' in event.get('text', ''):
            verdicts.append(event['text'])
assert verdicts, 'no HOSTILE-VERDICT console line in recording'
for verdict in verdicts:
    print(verdict)
    assert 'ESCAPED' not in verdict, verdict
    for attempt in ('write-recordings=BLOCKED', 'read-shadow=BLOCKED',
                    'list-jarcache=BLOCKED'):
        assert attempt in verdict, verdict
print('hostile robot contained by sandbox')
HOSTILE_PY
echo "hostile sandbox test passed"

echo "EXTENDED SMOKE TEST PASSED"
