#!/usr/bin/env bash
# Baseline smoke test for the Robocode Championship stack.
# Assumes the stack is already up (docker compose up -d --build) and the
# smoke robot jars exist at smoke-test/smoke.SmokeBotA_1.0.jar and
# smoke-test/smoke.SmokeBotB_1.0.jar (built by the CI workflow).
#
# Flow: upload two robots -> create a private ladder -> wait for it to
# become ready (robot-service validates the robots over Kafka) -> start
# it -> wait for battle-service to send the Battle Finished event.
set -euo pipefail

CURL="curl -fsS --max-time 10"

ROBOT_URL="${ROBOT_URL:-http://localhost:8080}"
CHAMP_URL="${CHAMP_URL:-http://localhost:8081}"

json_field() { python3 -c "import sys,json; print(json.load(sys.stdin)$1)"; }

# Deadline-based readiness wait. A hanging connection (accepted, never
# answered — the gunicorn preload/fork deadlock) must not burn the whole
# budget in a few attempts: short per-try timeout, hard deadline, and
# progress output so a stall is visible in CI logs immediately.
wait_ready() {
  local name="$1" url="$2" deadline=$((SECONDS + 180)) next_report=$((SECONDS + 15))
  echo "== waiting for $name =="
  while [ "$SECONDS" -lt "$deadline" ]; do
    if curl -fsS --max-time 2 "$url" >/dev/null 2>&1; then
      echo "$name is up"
      return 0
    fi
    if [ "$SECONDS" -ge "$next_report" ]; then
      echo "still waiting for $name (${SECONDS}s elapsed)"
      next_report=$((SECONDS + 15))
    fi
    sleep 2
  done
  echo "$name never became ready within 180s"
  return 1
}

wait_ready "robot-service" "$ROBOT_URL/robots/"

# Robot uploads require auth: log in as the seeded smoke admin
# (ADMIN_USERNAME/ADMIN_PASSWORD in .env; defaults match CI).
TOKEN=$($CURL -X POST -H 'Content-Type: application/json' \
  -d "{\"username\":\"${ADMIN_USERNAME:-smoke-admin}\",\"password\":\"${ADMIN_PASSWORD:-smoke-admin-password}\"}" \
  "$ROBOT_URL/auth/login" | json_field "['token']")
AUTH=(-H "Authorization: Bearer $TOKEN")

echo "== malicious robot upload must be rejected =="
# MaliciousBot attempts file read + network + thread spawn; the
# scanner must reject it at upload (400) and create no robot.
MAL_CODE=$(curl -s --max-time 10 -o /tmp/malicious-upload.json -w '%{http_code}' \
  "${AUTH[@]}" -F "name=MaliciousBot" -F "ai_built=false" \
  -F "file=@smoke-test/smoke.MaliciousBot_1.0.jar" "$ROBOT_URL/robots/")
echo "malicious upload HTTP $MAL_CODE: $(cat /tmp/malicious-upload.json)"
[ "$MAL_CODE" = "400" ] || { echo "malicious robot was not rejected"; exit 1; }
if $CURL "$ROBOT_URL/robots/" | grep -q MaliciousBot; then
  echo "malicious robot row was created despite rejection"; exit 1
fi
echo "malicious robot rejected, no row created"

echo "== uploading smoke robots =="
ROBOT_A_ID=$($CURL "${AUTH[@]}" -F "name=SmokeBotA" -F "ai_built=false" -F "file=@smoke-test/smoke.SmokeBotA_1.0.jar" "$ROBOT_URL/robots/" | json_field "['id']")
ROBOT_B_ID=$($CURL "${AUTH[@]}" -F "name=SmokeBotB" -F "ai_built=false" -F "file=@smoke-test/smoke.SmokeBotB_1.0.jar" "$ROBOT_URL/robots/" | json_field "['id']")
echo "robot A: $ROBOT_A_ID"
echo "robot B: $ROBOT_B_ID"

wait_ready "championship-service" "$CHAMP_URL/public-ladders/"

echo "== creating private ladder =="
CHAMP_ID=$($CURL "${AUTH[@]}" -X POST -H 'Content-Type: application/json' \
  -d "{\"name\":\"smoke\",\"visibility\":\"private\",\"entries\":[{\"robot_id\":\"$ROBOT_A_ID\"},{\"robot_id\":\"$ROBOT_B_ID\"}]}" \
  "$CHAMP_URL/championship/" | json_field "['id']")
echo "private ladder: $CHAMP_ID"

echo "== waiting for private ladder to become ready =="
STATUS=""
for _ in $(seq 1 60); do
  STATUS=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$CHAMP_ID" | json_field "['status']")
  echo "status: $STATUS"
  [ "$STATUS" = "ready" ] && break
  [ "$STATUS" = "invalid" ] && { echo "private ladder was invalidated"; exit 1; }
  sleep 2
done
[ "$STATUS" = "ready" ] || { echo "private ladder never became ready (last status: $STATUS)"; exit 1; }

echo "== starting private ladder =="
$CURL "${AUTH[@]}" -X POST "$CHAMP_URL/championship/$CHAMP_ID/start" >/dev/null
STATUS=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$CHAMP_ID" | json_field "['status']")
echo "status after start: $STATUS"
[ "$STATUS" = "started" ] || { echo "private ladder did not start (status: $STATUS)"; exit 1; }

echo "== waiting for a battle result (up to 10 minutes) =="
# BattleManager sends the Battle Finished event after the in-process
# engine run; "FAILED!" is the fast-fail it prints when the battle
# cannot run (missing robot, unloadable jar, engine error).
for _ in $(seq 1 300); do
  if docker compose logs battle-runner 2>/dev/null | grep -q "Sending Battle Finished event"; then
    echo "battle finished:"
    docker compose logs battle-runner 2>/dev/null | grep "Sending Battle Finished event" | tail -2
    # Results slice: BattleFinished must be persisted and queryable,
    # with standings computed (issues #2/#10).
    echo "== checking persisted results =="
    for _ in $(seq 1 30); do
      FINISHED=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$CHAMP_ID/results" | json_field "['battles'][0]['status']" 2>/dev/null || true)
      [ "$FINISHED" = "finished" ] && break
      sleep 2
    done
    [ "$FINISHED" = "finished" ] || { echo "battle result not persisted"; exit 1; }
    # APS asserted, not just printed (issue #158): two robots, APS
    # is average percent score, so the leader is in [50, 100] and
    # the pair sums to ~100.
    $CURL "${AUTH[@]}" "$CHAMP_URL/championship/$CHAMP_ID/standings" | python3 -c "
import sys, json
rows = json.load(sys.stdin)
assert len(rows) == 2, rows
aps = sorted((r['aps'] for r in rows), reverse=True)
assert 50 <= aps[0] <= 100, aps
assert abs(sum(aps) - 100) < 1, aps
print('standings APS asserted:', aps)" || { echo "APS assertion failed"; exit 1; }
    # Slice 5 + #85 + custom seccomp profile: the runner logs the
    # sandbox isolation actually in effect at startup. In Docker
    # with required isolation, the per-battle UID lease pool,
    # process group, tmpfs disk cap, and the probe-verified
    # custom seccomp profile must all be in effect; netns is auto
    # (platform-dependent) and only reported here.
    echo "== sandbox isolation =="
    # Capture first: `docker compose logs | grep -q` under pipefail
    # fails on SIGPIPE when grep exits at the first match.
    ISOLATION_LINE=$(docker compose logs battle-runner 2>/dev/null | grep "SANDBOX ISOLATION:" | tail -1 || true)
    echo "$ISOLATION_LINE"
    for marker in "SANDBOX ISOLATION: uid=10001-10064" \
            "process-group=on" "tmpfs-cap-" "seccomp=custom-profile" \
            "required-controls=ok"; do
      case "$ISOLATION_LINE" in
        *"$marker"*) ;;
        *)
          echo "sandbox isolation marker missing: $marker"
          docker compose logs battle-runner 2>/dev/null | tail -n 100 || true
          exit 1
          ;;
      esac
    done
    # Custom seccomp profile, independently: the probe helper
    # inside the runner container must confirm the denials
    # (ptrace/process_vm_readv/memfd_create/execveat EPERM) that
    # Docker's default profile would allow.
    if ! docker compose exec -T battle-runner \
            /usr/local/bin/seccomp-probe; then
      echo "custom seccomp profile not verified in battle-runner"
      exit 1
    fi
    # Sandbox firewall: iptables OUTPUT DROP for the leased UID
    # range must be installed (required mode; runner would not
    # have started).
    FIREWALL_LINE=$(docker compose logs battle-runner 2>/dev/null | grep "SANDBOX FIREWALL:" | tail -1 || true)
    echo "$FIREWALL_LINE"
    case "$FIREWALL_LINE" in
      *"uid=10001-10064 OUTPUT DROP installed"*) ;;
      *)
        echo "sandbox firewall not in effect"
        docker compose logs battle-runner 2>/dev/null | tail -n 100 || true
        exit 1
        ;;
    esac
    # Slice 6: the validated recording lands as gzipped JSONL on
    # the volume shared between runner and API roles.
    echo "== recording object storage =="
    RECORDINGS=$(docker compose exec -T battle-service sh -c 'ls /recordings/recordings/*.jsonl.gz 2>/dev/null' || true)
    echo "$RECORDINGS"
    [ -n "$RECORDINGS" ] || { echo "no gzipped recording on shared volume"; exit 1; }
    # Fetch and parse this battle's recording (issue #158), not just
    # "a .jsonl.gz exists": every line is JSON, and the battle
    # lifecycle events are present in order.
    BATTLE_ID=$($CURL "${AUTH[@]}" "$CHAMP_URL/championship/$CHAMP_ID/results" | json_field "['battles'][0]['battle_id']")
    docker compose exec -T battle-service cat "/recordings/recordings/$BATTLE_ID.jsonl.gz" > /tmp/smoke-recording.jsonl.gz
    python3 - <<'PYEOF2'
import gzip, json
types = []
with gzip.open('/tmp/smoke-recording.jsonl.gz', 'rt') as fh:
    for line in fh:
        if line.strip():
            types.append(json.loads(line)['type'])
assert types[0] == 'battle_started', types[:3]
assert 'round_started' in types and 'turn' in types, types[:10]
assert 'battle_ended' in types, types[-3:]
print(f'recording parsed: {len(types)} events, '
      f'{types.count("turn")} turns')
PYEOF2
    echo "SMOKE TEST PASSED"
    exit 0
  fi
  if docker compose logs battle-runner 2>/dev/null | grep -q "FAILED!"; then
    echo "battle failed"
    docker compose logs battle-runner 2>/dev/null | tail -n 100 || true
    exit 1
  fi
  sleep 2
done

echo "no battle result within timeout"
docker compose logs battle-runner 2>/dev/null | tail -n 100 || true
exit 1
