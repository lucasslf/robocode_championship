#!/usr/bin/env bash
# Host-side deploy, sent verbatim over SSM by .github/workflows/deploy.yml
# (the workflow checks out the target SHA and embeds this file, so the
# script version always matches the deploy being run).
#
# Sequence: record previous SHA -> pre-deploy mysqldump backup ->
# checkout target -> compose up --build -> deep health check.
# On any failure after checkout, roll back to the previous SHA
# (checkout + compose up --build + health check) and exit 1.
# A failed rollback also exits 1, loudly; recovery is then manual
# (docs/aws-auto-deploy.md).
set -uo pipefail

SHA="${1:?usage: deploy-host.sh <target-sha>}"
cd /opt/robocode || exit 1
COMPOSE=(sudo -u ubuntu docker compose
  -f docker-compose.yml -f docker-compose.prod.yml)
GIT=(sudo -u ubuntu git)

PREV_SHA=$("${GIT[@]}" rev-parse HEAD 2>/dev/null || echo "")
echo "deploy: $PREV_SHA -> $SHA"

# --- Pre-deploy DB backup -------------------------------------------
# mysqldump from inside the database container (credentials stay in
# the container env, never on the host command line), gzipped to
# /opt/robocode/backups/predeploy-<utc>-<prev-sha>.sql.gz, pruned
# after 14 days. If DEPLOY_BACKUP_S3_BUCKET is set in the host .env,
# the dump is also copied to s3://<bucket>/predeploy/ (best effort:
# the host copy is authoritative, an S3 failure warns but does not
# block the deploy). A failed dump aborts the deploy before checkout.
backup_db() {
  local stamp file
  stamp=$(date -u +%Y%m%dT%H%M%SZ)
  file="/opt/robocode/backups/predeploy-${stamp}-${PREV_SHA:0:12}.sql.gz"
  sudo -u ubuntu mkdir -p /opt/robocode/backups || return 1
  echo "backup: mysqldump -> $file"
  if ! "${COMPOSE[@]}" exec -T database sh -c \
      'mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" \
         --single-transaction --routines --triggers "$MYSQL_DATABASE"' \
      2>/tmp/mysqldump.err | gzip | sudo -u ubuntu tee "$file" >/dev/null; then
    echo "backup: mysqldump FAILED" >&2
    cat /tmp/mysqldump.err >&2 || true
    return 1
  fi
  if [ ! -s "$file" ] || ! gzip -t "$file" 2>/dev/null; then
    echo "backup: dump missing or corrupt: $file" >&2
    return 1
  fi
  echo "backup: ok ($(du -h "$file" | cut -f1))"
  find /opt/robocode/backups -name 'predeploy-*.sql.gz' \
    -mtime +14 -delete 2>/dev/null || true
  local bucket
  bucket=$(grep -E '^DEPLOY_BACKUP_S3_BUCKET=' .env 2>/dev/null \
    | tail -1 | cut -d= -f2- | tr -d '"'"'"' \r' || true)
  if [ -n "$bucket" ]; then
    if aws s3 cp "$file" "s3://$bucket/predeploy/" \
        --region ca-central-1 >/dev/null 2>&1; then
      echo "backup: copied to s3://$bucket/predeploy/"
    else
      echo "backup: WARNING S3 copy to $bucket failed; host copy kept" >&2
    fi
  fi
}

# --- Deep health check ----------------------------------------------
# Not just web 200: every long-running service running, API
# round-trips inside the compose network, MySQL/Kafka/Mongo
# connectivity, and the battle-runner sandbox isolation + firewall
# startup lines. Retries until the deadline (services need time to
# boot after compose up).
http_ok() { # service url
  "${COMPOSE[@]}" exec -T "$1" python3 -c "
import sys, urllib.request
try:
    with urllib.request.urlopen('$2', timeout=5) as r:
        sys.exit(0 if r.status == 200 else 1)
except Exception:
    sys.exit(1)" >/dev/null 2>&1
}

health_once() {
  local running svc
  running=$("${COMPOSE[@]}" ps --status running --services 2>/dev/null)
  for svc in kafka database battle-service-mongo robot-service \
             championship-service web battle-service battle-runner caddy; do
    grep -qx "$svc" <<<"$running" || { echo "health: $svc not running"; return 1; }
  done
  http_ok robot-service http://localhost:8080/robots/ \
    || { echo "health: robot-service API not answering"; return 1; }
  http_ok championship-service http://localhost:8081/public-ladders/ \
    || { echo "health: championship-service API not answering"; return 1; }
  "${COMPOSE[@]}" exec -T web node -e \
      "fetch('http://localhost:3000/').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))" \
      >/dev/null 2>&1 \
    || { echo "health: web not answering"; return 1; }
  # Battle API role: any HTTP response proves the server is up
  # (there is no unauthenticated 200 endpoint to assert on).
  "${COMPOSE[@]}" exec -T battle-service bash -c \
      'exec 3<>/dev/tcp/localhost/8082 && printf "GET / HTTP/1.0\r\n\r\n" >&3 && head -c 64 <&3 | grep -q "^HTTP/"' \
      >/dev/null 2>&1 \
    || { echo "health: battle-service API not answering"; return 1; }
  "${COMPOSE[@]}" exec -T database sh -c \
      'mysqladmin -uroot -p"$MYSQL_ROOT_PASSWORD" ping' >/dev/null 2>&1 \
    || { echo "health: MySQL not answering"; return 1; }
  "${COMPOSE[@]}" exec -T kafka /opt/kafka/bin/kafka-topics.sh \
      --bootstrap-server robot-championship-kafka:9092 --list 2>/dev/null \
      | grep -qx 'robot-championship.battles' \
    || { echo "health: Kafka/battles topic not answering"; return 1; }
  "${COMPOSE[@]}" exec -T battle-service-mongo mongosh --quiet \
      --eval 'db.adminCommand("ping").ok' 2>/dev/null | grep -qx '1' \
    || { echo "health: Mongo not answering"; return 1; }
  local runner_logs
  runner_logs=$("${COMPOSE[@]}" logs --no-color --tail 500 battle-runner 2>/dev/null)
  grep -q 'SANDBOX ISOLATION: uid=10001-10064' <<<"$runner_logs" \
    || { echo "health: sandbox isolation line missing"; return 1; }
  grep -q 'required-controls=ok' <<<"$runner_logs" \
    || { echo "health: sandbox required controls not ok"; return 1; }
  grep -q 'seccomp=custom-profile' <<<"$runner_logs" \
    || { echo "health: custom seccomp profile not verified"; return 1; }
  grep -q 'SANDBOX FIREWALL: uid=10001-10064 OUTPUT DROP installed' <<<"$runner_logs" \
    || { echo "health: sandbox firewall line missing"; return 1; }
  return 0
}

health_check() { # deadline-seconds label
  local deadline=$((SECONDS + $1))
  echo "health: checking ($2, up to $1s)"
  while [ "$SECONDS" -lt "$deadline" ]; do
    if health_once; then
      echo "health: OK ($2)"
      return 0
    fi
    sleep 10
  done
  echo "health: FAILED ($2)" >&2
  "${COMPOSE[@]}" ps || true
  for svc in robot-service championship-service battle-service battle-runner web; do
    echo "--- $svc (last 50 lines) ---"
    "${COMPOSE[@]}" logs --no-color --tail 50 "$svc" 2>/dev/null || true
  done
  return 1
}

deploy_sha() { # sha label health-deadline
  echo "deploy: checkout $1 ($2)"
  "${GIT[@]}" fetch origin master || return 1
  "${GIT[@]}" checkout -f "$1" || return 1
  export IMAGE_TAG="$1"
  "${COMPOSE[@]}" up -d --build || return 1
  health_check "$3" "$2"
}

if ! backup_db; then
  echo "deploy: ABORTED, pre-deploy backup failed; nothing changed" >&2
  exit 1
fi

if deploy_sha "$SHA" "new" 300; then
  echo "deploy: SUCCESS $SHA"
  exit 0
fi

echo "deploy: FAILED for $SHA" >&2
if [ -z "$PREV_SHA" ] || [ "$PREV_SHA" = "$SHA" ]; then
  echo "deploy: no previous SHA to roll back to" >&2
  exit 1
fi
echo "deploy: rolling back to $PREV_SHA" >&2
if deploy_sha "$PREV_SHA" "rollback" 300; then
  echo "deploy: rollback to $PREV_SHA succeeded; $SHA NOT deployed" >&2
else
  echo "deploy: ROLLBACK FAILED; manual recovery needed" >&2
fi
exit 1
