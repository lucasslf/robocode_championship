#!/usr/bin/env bash
# Host-side deploy, sent verbatim over SSM by .github/workflows/deploy.yml
# (the workflow checks out the CI-tested target SHA and embeds this
# file, so the script version always matches the deploy being run).
#
# Sequence: record previous SHA -> pre-deploy backup of ALL state ->
# checkout target -> compose up --build -> force-recreate caddy ->
# deep health check.
# On any failure after checkout, roll back to the previous SHA. If
# the failed deploy ran a DB migration (alembic revision differs
# from the backup manifest), the pre-deploy snapshots are restored
# first, so old code never runs against a new/half-applied schema;
# if no migration ran, live data written during the failed window
# is preserved and only the code rolls back. A failed rollback also
# exits 1, loudly; recovery is then manual (docs/aws-auto-deploy.md,
# which also documents the restore drill).
#
# State backed up (issue #151): MySQL (robot-service), championship
# SQLite, Mongo (battle-service, excluding battle_recordings --
# recordings live in S3 and that collection dwarfs everything
# else), robot jars volume, recordings volume. Not backed up: Kafka (transport only; the DBs above are
# authoritative, in-flight events may replay after a restore) and
# Caddy data (TLS certificates reissue automatically). Recordings
# in S3 are already durable and are not deleted on rollback.
#
# DEPLOY_HOST_LIB_ONLY=1 sources only the functions (used by
# scripts/test-deploy-host.sh, the stubbed-docker restore drill).
set -uo pipefail

DEPLOY_ROOT="${DEPLOY_ROOT:-/opt/robocode}"
BACKUP_ROOT="$DEPLOY_ROOT/backups"
# Total predeploy backups kept on disk, including the one about
# to be created. Pruned BEFORE the new backup: a deploy burst
# (many merges in a row) otherwise stacks a full snapshot per
# merge until the disk fills and mongodump/backup aborts.
BACKUP_KEEP="${DEPLOY_BACKUP_KEEP:-3}"
COMPOSE=(sudo -u ubuntu docker compose
  -f docker-compose.yml -f docker-compose.prod.yml)
DOCKER=(sudo -u ubuntu docker)
GIT=(sudo -u ubuntu git)

PREV_SHA=""
SHA=""
BACKUP_DIR=""
BACKUP_ROBOT_REV="unknown"
BACKUP_CHAMPIONSHIP_REV="unknown"

# Host path of a container mount, e.g. volume_source robot-service /var/files
volume_source() { # container destination
  "${DOCKER[@]}" inspect \
    -f "{{range .Mounts}}{{if eq .Destination \"$2\"}}{{.Source}}{{end}}{{end}}" \
    "$1" 2>/dev/null
}

# Alembic revision of each DB, or "unknown" if it cannot be read
# (table missing, service down). Unknown compares unequal to any
# real revision, so an unreadable DB on rollback forces a restore.
robot_revision() {
  local rev
  rev=$("${COMPOSE[@]}" exec -T database sh -c \
    'mysql -N -B -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE" \
       -e "SELECT version_num FROM alembic_version LIMIT 1"' \
    2>/dev/null | tr -d '[:space:]')
  echo "${rev:-unknown}"
}

# Host path of the championship SQLite file (volume mount), so
# revision reads and backups work even if the container is down.
championship_db_path() {
  local src
  src=$(volume_source championship-service /data)
  [ -n "$src" ] && echo "$src/championship.db"
}

championship_revision() {
  local rev db
  db=$(championship_db_path)
  if [ -n "$db" ] && [ -f "$db" ] && command -v python3 >/dev/null 2>&1; then
    rev=$(python3 -c '
import sqlite3, sys
try:
    conn = sqlite3.connect("file:%s?mode=ro" % sys.argv[1], uri=True)
    row = conn.execute(
        "SELECT version_num FROM alembic_version LIMIT 1").fetchone()
    print(row[0] if row else "unknown")
except Exception:
    print("unknown")' "$db" 2>/dev/null | tr -d '[:space:]')
  else
    rev=$("${COMPOSE[@]}" exec -T championship-service python3 -c '
import sqlite3
try:
    conn = sqlite3.connect("file:/data/championship.db?mode=ro", uri=True)
    row = conn.execute(
        "SELECT version_num FROM alembic_version LIMIT 1").fetchone()
    print(row[0] if row else "unknown")
except Exception:
    print("unknown")' 2>/dev/null | tr -d '[:space:]')
  fi
  echo "${rev:-unknown}"
}

# Tar a volume directory; exit 1 from tar means a file changed
# while reading (a live upload/recording), which still leaves a
# usable archive if it lists cleanly.
tar_volume() { # container destination outfile
  local src rc
  src=$(volume_source "$1" "$2")
  if [ -z "$src" ] || [ ! -d "$src" ]; then
    echo "backup: cannot find volume $1:$2 (source: '$src')" >&2
    return 1
  fi
  tar -czf "$3" -C "$src" . 2>/dev/null
  rc=$?
  if [ "$rc" -gt 1 ] || [ ! -s "$3" ] || ! tar -tzf "$3" >/dev/null 2>&1; then
    echo "backup: tar of $1:$2 failed (rc=$rc)" >&2
    return 1
  fi
}

# Delete all but the newest (BACKUP_KEEP - 1) predeploy backups,
# so creating the next one lands at BACKUP_KEEP total. Sorted by
# mtime, newest first; bundle tarballs left by a failed S3 copy
# count too. Best effort: a prune failure warns, the backup
# itself still runs (and fails loudly if the disk is truly full).
prune_old_backups() {
  local keep=$((BACKUP_KEEP - 1)) entry
  [ "$keep" -lt 0 ] && keep=0
  mkdir -p "$BACKUP_ROOT" || return 0
  find "$BACKUP_ROOT" -maxdepth 1 -name 'predeploy-*' \
      -printf '%T@ %p\n' 2>/dev/null \
    | sort -rn | tail -n "+$((keep + 1))" | cut -d' ' -f2- \
    | while IFS= read -r entry; do
        [ -n "$entry" ] || continue
        echo "backup: pruning old backup $entry"
        rm -rf "$entry" || echo "backup: WARNING prune of $entry failed" >&2
      done
}

# Caddy's config is a single-file bind mount (./Caddyfile). A git
# checkout can replace that file with a new inode while the running
# container keeps the old inode mounted, and compose does not
# recreate caddy merely because the host file changed. The result
# is a healthy-looking deploy still serving the previous Caddyfile
# (e.g. PATCH /robots/<id> kept 404ing after its route was added).
# Force-recreating caddy rebinds the checked-out file. Reloading
# inside the old container would only reread the stale inode.
recreate_caddy() {
  echo "deploy: force-recreating caddy to rebind Caddyfile"
  "${COMPOSE[@]}" up -d --force-recreate --no-deps caddy
}

# Best-effort restart of whatever is checked out, so a failed
# deploy/rollback never leaves the host with containers stopped.
ensure_running() {
  echo "deploy: attempting compose up to leave services running" >&2
  if "${COMPOSE[@]}" up -d; then
    recreate_caddy || \
      echo "deploy: WARNING caddy recreate failed; manual recovery needed" >&2
  else
    echo "deploy: WARNING compose up failed; manual recovery needed" >&2
  fi
}

# Record the deploy outcome for scripts/monitor-host.py
# (docs/monitoring-alerting.md): a failed deploy otherwise only
# exists in the GitHub Actions log, so nothing on the host can
# alert on "master is not deployed". Best effort and atomic
# (tmp + rename); never changes the deploy's exit code. SHAs are
# hex-validated before they enter the JSON.
write_deploy_status() { # status
  local sha_out="$SHA" prev_out="$PREV_SHA" tmp
  case "$sha_out" in *[!0-9a-f]*|'') sha_out="unknown" ;; esac
  case "$prev_out" in *[!0-9a-f]*|'') prev_out="unknown" ;; esac
  tmp="$DEPLOY_ROOT/.last-deploy.json.tmp.$$"
  if printf '{"status":"%s","sha":"%s","prev_sha":"%s","finished_utc":"%s"}\n' \
       "$1" "$sha_out" "$prev_out" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
       > "$tmp" 2>/dev/null; then
    mv -f "$tmp" "$DEPLOY_ROOT/.last-deploy.json" 2>/dev/null \
      || rm -f "$tmp"
  else
    rm -f "$tmp"
  fi
  return 0
}

# --- Pre-deploy backup of all state ---------------------------------
# Directory $BACKUP_ROOT/predeploy-<utc>-<prev-sha>-<pid>/ with
# mysql.sql.gz, championship.db, mongo.archive.gz,
# robot-files.tar.gz, recordings.tar.gz and manifest.txt (SHAs,
# alembic revisions, sha256 of every file). Old backups are
# pruned to BACKUP_KEEP total before the new one is created.
# Credentials stay inside containers, never on the host command
# line. If DEPLOY_BACKUP_S3_BUCKET is set in the host .env, a
# bundle tarball is also copied to s3://<bucket>/predeploy/ (best
# effort: the host copy is authoritative, an S3 failure warns but
# does not block the deploy). Any backup failure aborts the deploy
# before checkout: deploying without a restorable snapshot is how
# a bad migration becomes data loss.
backup_state() {
  local stamp
  prune_old_backups
  stamp=$(date -u +%Y%m%dT%H%M%SZ)
  BACKUP_DIR="$BACKUP_ROOT/predeploy-${stamp}-${PREV_SHA:0:12}-$$"
  mkdir -p "$BACKUP_DIR" || return 1
  BACKUP_ROBOT_REV=$(robot_revision)
  BACKUP_CHAMPIONSHIP_REV=$(championship_revision)
  echo "backup: $BACKUP_DIR (robot rev $BACKUP_ROBOT_REV," \
    "championship rev $BACKUP_CHAMPIONSHIP_REV)"

  echo "backup: mysqldump -> mysql.sql.gz"
  if ! "${COMPOSE[@]}" exec -T database sh -c \
      'mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" \
         --single-transaction --routines --triggers "$MYSQL_DATABASE"' \
      2>/tmp/mysqldump.err | gzip > "$BACKUP_DIR/mysql.sql.gz"; then
    echo "backup: mysqldump FAILED" >&2
    cat /tmp/mysqldump.err >&2 || true
    return 1
  fi

  echo "backup: championship SQLite (.backup) -> championship.db"
  # Online backup API, not a file copy: consistent under WAL and
  # concurrent writes. Host-side against the volume file when
  # possible (works even if the container is down); otherwise
  # streamed out of the container over exec stdout.
  local champ_db
  champ_db=$(championship_db_path)
  if [ -n "$champ_db" ] && [ -f "$champ_db" ] \
      && command -v python3 >/dev/null 2>&1; then
    if ! python3 -c '
import sqlite3, sys
src = sqlite3.connect("file:%s?mode=ro" % sys.argv[1], uri=True)
dst = sqlite3.connect(sys.argv[2])
src.backup(dst)
dst.close(); src.close()' "$champ_db" "$BACKUP_DIR/championship.db"; then
      echo "backup: championship SQLite backup FAILED" >&2
      return 1
    fi
  elif ! "${COMPOSE[@]}" exec -T championship-service python3 -c '
import sqlite3, sys
src = sqlite3.connect("file:/data/championship.db?mode=ro", uri=True)
dst = sqlite3.connect("/tmp/championship-backup.db")
src.backup(dst)
dst.close(); src.close()
sys.stdout.buffer.write(open("/tmp/championship-backup.db", "rb").read())' \
      > "$BACKUP_DIR/championship.db"; then
    echo "backup: championship SQLite backup FAILED" >&2
    return 1
  fi
  if command -v python3 >/dev/null 2>&1; then
    if ! python3 -c '
import sqlite3, sys
conn = sqlite3.connect("file:%s?mode=ro" % sys.argv[1], uri=True)
row = conn.execute("PRAGMA integrity_check").fetchone()
sys.exit(0 if row and row[0] == "ok" else 1)' \
        "$BACKUP_DIR/championship.db"; then
      echo "backup: championship.db integrity_check FAILED" >&2
      return 1
    fi
  fi

  echo "backup: mongodump -> mongo.archive.gz (excluding battle_recordings)"
  if ! "${COMPOSE[@]}" exec -T battle-service-mongo \
      mongodump --db battle-service \
        --excludeCollection=battle_recordings --archive --gzip \
      > "$BACKUP_DIR/mongo.archive.gz" 2>/tmp/mongodump.err; then
    echo "backup: mongodump FAILED" >&2
    cat /tmp/mongodump.err >&2 || true
    return 1
  fi

  echo "backup: robot jars -> robot-files.tar.gz"
  tar_volume robot-service /var/files "$BACKUP_DIR/robot-files.tar.gz" \
    || return 1
  echo "backup: recordings volume -> recordings.tar.gz"
  tar_volume battle-service /recordings "$BACKUP_DIR/recordings.tar.gz" \
    || return 1

  local f
  for f in mysql.sql.gz championship.db mongo.archive.gz \
           robot-files.tar.gz recordings.tar.gz; do
    if [ ! -s "$BACKUP_DIR/$f" ]; then
      echo "backup: $f missing or empty" >&2
      return 1
    fi
    case "$f" in
      *.gz) gzip -t "$BACKUP_DIR/$f" 2>/dev/null || {
        echo "backup: $f is corrupt" >&2; return 1; } ;;
    esac
  done

  {
    echo "created_utc=$stamp"
    echo "prev_sha=$PREV_SHA"
    echo "target_sha=$SHA"
    echo "robot_alembic_revision=$BACKUP_ROBOT_REV"
    echo "championship_alembic_revision=$BACKUP_CHAMPIONSHIP_REV"
    (cd "$BACKUP_DIR" && sha256sum mysql.sql.gz championship.db \
      mongo.archive.gz robot-files.tar.gz recordings.tar.gz)
  } > "$BACKUP_DIR/manifest.txt" || return 1
  echo "backup: ok ($(du -sh "$BACKUP_DIR" | cut -f1))"

  local bucket bundle
  bucket=$(grep -E '^DEPLOY_BACKUP_S3_BUCKET=' "$DEPLOY_ROOT/.env" 2>/dev/null \
    | tail -1 | cut -d= -f2- | tr -d '"'"'"' \r' || true)
  if [ -n "$bucket" ]; then
    bundle="$BACKUP_ROOT/$(basename "$BACKUP_DIR").tar.gz"
    if tar -czf "$bundle" -C "$BACKUP_ROOT" "$(basename "$BACKUP_DIR")" \
        && aws s3 cp "$bundle" "s3://$bucket/predeploy/" \
             --region ca-central-1 >/dev/null 2>&1; then
      echo "backup: copied to s3://$bucket/predeploy/"
    else
      echo "backup: WARNING S3 copy to $bucket failed; host copy kept" >&2
    fi
    rm -f "$bundle"
  fi
}

# --- Restore pre-deploy snapshots (rollback after a migration) ------
# Only DBs whose alembic revision moved are restored, plus the
# state tied to them (jars follow MySQL rows; Mongo/recordings
# follow either DB). App services are stopped first so nothing
# writes mid-restore; database/mongo/kafka stay up. The caller
# then checks out the previous SHA and compose-ups, which restarts
# everything stopped here. Data written by the failed deploy after
# a migration is discarded with its schema: that window is the
# price of a restorable rollback, and the failed deploy was not
# healthy while it ran.
restore_state() {
  local robot_rev championship_rev restore_mysql=0 restore_sqlite=0
  robot_rev=$(robot_revision)
  championship_rev=$(championship_revision)
  [ "$robot_rev" != "$BACKUP_ROBOT_REV" ] && restore_mysql=1
  [ "$championship_rev" != "$BACKUP_CHAMPIONSHIP_REV" ] && restore_sqlite=1
  if [ "$restore_mysql" = 0 ] && [ "$restore_sqlite" = 0 ]; then
    echo "rollback: no migration ran (robot rev $robot_rev," \
      "championship rev $championship_rev); live data preserved"
    return 0
  fi
  echo "rollback: migration ran (robot $BACKUP_ROBOT_REV->$robot_rev," \
    "championship $BACKUP_CHAMPIONSHIP_REV->$championship_rev);" \
    "restoring snapshots from $BACKUP_DIR" >&2
  if [ -z "$BACKUP_DIR" ] || [ ! -f "$BACKUP_DIR/manifest.txt" ]; then
    echo "rollback: backup manifest missing; cannot restore" >&2
    return 1
  fi
  (cd "$BACKUP_DIR" && grep -E '^[0-9a-f]{64} ' manifest.txt | sha256sum -c --quiet -) \
    || { echo "rollback: backup checksum verification FAILED" >&2; return 1; }

  "${COMPOSE[@]}" stop robot-service championship-service \
    battle-service battle-runner web caddy \
    || { echo "rollback: stopping app services FAILED" >&2; return 1; }

  if [ "$restore_mysql" = 1 ]; then
    echo "rollback: restoring MySQL"
    # Drop every table first: the dump only drops tables it
    # contains, so tables created by the failed migration would
    # otherwise survive into the old code's schema.
    "${COMPOSE[@]}" exec -T database sh -c '
      tables=$(mysql -N -B -uroot -p"$MYSQL_ROOT_PASSWORD" \
        "$MYSQL_DATABASE" -e "SELECT table_name FROM \
          information_schema.tables WHERE table_schema = DATABASE()")
      if [ -n "$tables" ]; then
        { echo "SET FOREIGN_KEY_CHECKS=0;"
          for t in $tables; do echo "DROP TABLE IF EXISTS \`$t\`;"; done
        } | mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE"
      fi' \
      || { echo "rollback: MySQL table drop FAILED" >&2; return 1; }
    gunzip -c "$BACKUP_DIR/mysql.sql.gz" \
      | "${COMPOSE[@]}" exec -T database sh -c \
          'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE"' \
      || { echo "rollback: MySQL restore FAILED" >&2; return 1; }
    echo "rollback: restoring robot jars"
    local jars_src
    jars_src=$(volume_source robot-service /var/files)
    [ -n "$jars_src" ] && [ -d "$jars_src" ] \
      || { echo "rollback: robot-files volume not found" >&2; return 1; }
    find "$jars_src" -mindepth 1 -delete \
      && tar -xzpf "$BACKUP_DIR/robot-files.tar.gz" -C "$jars_src" \
      || { echo "rollback: robot jars restore FAILED" >&2; return 1; }
  fi

  if [ "$restore_sqlite" = 1 ]; then
    echo "rollback: restoring championship SQLite"
    local data_src owner
    data_src=$(volume_source championship-service /data)
    [ -n "$data_src" ] && [ -d "$data_src" ] \
      || { echo "rollback: championship-data volume not found" >&2; return 1; }
    owner=$(stat -c '%u:%g' "$data_src/championship.db" 2>/dev/null || echo "")
    cp "$BACKUP_DIR/championship.db" "$data_src/championship.db.restore-tmp" \
      || { echo "rollback: SQLite copy FAILED" >&2; return 1; }
    [ -n "$owner" ] && chown "$owner" "$data_src/championship.db.restore-tmp" 2>/dev/null
    mv -f "$data_src/championship.db.restore-tmp" "$data_src/championship.db" \
      || { echo "rollback: SQLite replace FAILED" >&2; return 1; }
    rm -f "$data_src/championship.db-wal" "$data_src/championship.db-shm" \
      "$data_src/championship.db-journal"
  fi

  echo "rollback: restoring Mongo + recordings volume"
  # Drop every collection except battle_recordings: it is not in
  # the archive (recordings live in S3), so dropping the whole
  # database would destroy the Mongo fallback copies for good.
  "${COMPOSE[@]}" exec -T battle-service-mongo mongosh --quiet \
      --eval 'const d = db.getSiblingDB("battle-service");
        d.getCollectionNames()
          .filter(c => c !== "battle_recordings")
          .forEach(c => d[c].drop())' \
      >/dev/null \
    || { echo "rollback: Mongo drop FAILED" >&2; return 1; }
  "${COMPOSE[@]}" exec -T battle-service-mongo \
      mongorestore --archive --gzip --drop \
      < "$BACKUP_DIR/mongo.archive.gz" >/dev/null 2>&1 \
    || { echo "rollback: Mongo restore FAILED" >&2; return 1; }
  local rec_src
  rec_src=$(volume_source battle-service /recordings)
  [ -n "$rec_src" ] && [ -d "$rec_src" ] \
    || { echo "rollback: recordings volume not found" >&2; return 1; }
  find "$rec_src" -mindepth 1 -delete \
    && tar -xzpf "$BACKUP_DIR/recordings.tar.gz" -C "$rec_src" \
    || { echo "rollback: recordings restore FAILED" >&2; return 1; }
  echo "rollback: snapshots restored"
}

# --- IMDS firewall (#155) -------------------------------------------
# The metadata hop limit is 2 so battle-role containers can reach
# IMDS for instance-role S3 credentials. That also made IMDS
# reachable from any container with egress (web via the old
# non-internal frontend network; caddy via its ACME egress).
# Frontend is internal now, and this host firewall drops forwarded
# container traffic to the metadata addresses except from the
# battle egress network. DOCKER-USER is the FORWARD-path chain
# Docker reserves for this; host-originated traffic is unaffected.
# Idempotent: a dedicated chain is flushed and rebuilt each deploy
# (the egress subnet can change when networks are recreated).
install_imds_firewall() {
  local egress_subnet=""
  egress_subnet=$("${DOCKER[@]}" inspect \
      -f '{{json .NetworkSettings.Networks}}' battle-service \
      2>/dev/null | python3 -c '
import ipaddress, json, sys
try:
    networks = json.load(sys.stdin)
except Exception:
    sys.exit(0)
for name, net in networks.items():
    if name == "egress" or name.endswith("_egress"):
        gateway = net.get("Gateway") or ""
        prefix = net.get("IPPrefixLen") or 0
        if gateway and prefix:
            print(ipaddress.ip_network(
                f"{gateway}/{prefix}", strict=False))
        break' 2>/dev/null)
  if ! command -v iptables >/dev/null 2>&1; then
    echo "imds-firewall: WARNING iptables not found; IMDS not" \
      "firewalled from egress containers (caddy)" >&2
    return 1
  fi
  iptables -N ROBOCODE-IMDS 2>/dev/null || true
  iptables -F ROBOCODE-IMDS || return 1
  if [ -n "$egress_subnet" ]; then
    iptables -A ROBOCODE-IMDS -s "$egress_subnet" \
      -d 169.254.169.254/32 -j RETURN || return 1
  else
    echo "imds-firewall: WARNING egress subnet not found;" \
      "battle roles will also be blocked from IMDS" >&2
  fi
  iptables -A ROBOCODE-IMDS -d 169.254.169.254/32 -j DROP \
    || return 1
  iptables -A ROBOCODE-IMDS -j RETURN || return 1
  if ! iptables -C DOCKER-USER -j ROBOCODE-IMDS 2>/dev/null; then
    iptables -I DOCKER-USER 1 -j ROBOCODE-IMDS || return 1
  fi
  # IPv6 metadata address; best-effort (no v6 egress in compose).
  if command -v ip6tables >/dev/null 2>&1; then
    ip6tables -N ROBOCODE-IMDS 2>/dev/null || true
    if ip6tables -F ROBOCODE-IMDS 2>/dev/null; then
      ip6tables -A ROBOCODE-IMDS -d fd00:ec2::254/128 -j DROP \
        2>/dev/null || true
      ip6tables -A ROBOCODE-IMDS -j RETURN 2>/dev/null || true
      ip6tables -C DOCKER-USER -j ROBOCODE-IMDS 2>/dev/null \
        || ip6tables -I DOCKER-USER 1 -j ROBOCODE-IMDS \
             2>/dev/null || true
    fi
  fi
  echo "imds-firewall: container traffic to IMDS dropped" \
    "except from egress subnet ${egress_subnet:-unknown}"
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
  # IMDS must be unreachable from web (#155): any HTTP response
  # from the metadata address fails the deploy.
  "${COMPOSE[@]}" exec -T web node -e \
      "fetch('http://169.254.169.254/latest/meta-data/',{signal:AbortSignal.timeout(2000)}).then(()=>process.exit(1)).catch(()=>process.exit(0))" \
      >/dev/null 2>&1 \
    || { echo "health: web can reach IMDS"; return 1; }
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
  # Startup lines only: a runner that was not recreated by this
  # deploy (no-change redeploy) may have logged many battles
  # since boot, so a short tail can scroll the isolation lines
  # out and false-fail a healthy deploy into rollback.
  runner_logs=$("${COMPOSE[@]}" logs --no-color --tail 20000 battle-runner 2>/dev/null)
  grep -q 'SANDBOX ISOLATION: uid=10001-10064' <<<"$runner_logs" \
    || { echo "health: sandbox isolation line missing"; return 1; }
  grep -q 'required-controls=ok' <<<"$runner_logs" \
    || { echo "health: sandbox required controls not ok"; return 1; }
  grep -q 'seccomp=custom-profile' <<<"$runner_logs" \
    || { echo "health: custom seccomp profile not verified"; return 1; }
  grep -q 'SANDBOX FIREWALL: uid=10001-10064 OUTPUT DROP installed' <<<"$runner_logs" \
    || { echo "health: sandbox firewall line missing"; return 1; }
  # Live rule, not just the startup log line: the OUTPUT DROP
  # must still be installed in the runner's netns right now.
  "${COMPOSE[@]}" exec -T battle-runner iptables -C OUTPUT \
      -m owner --uid-owner 10001-10064 -j DROP >/dev/null 2>&1 \
    || { echo "health: sandbox firewall rule not installed"; return 1; }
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
  # NOTE (#248): images are still rebuilt on the host, so what
  # ships is not byte-for-byte what CI built. The scoped plan to
  # build in CI and deploy by digest is in
  # docs/aws-auto-deploy.md ("Digest-pinned deploys"); until
  # that lands, --build here is load-bearing -- do not drop it
  # without the registry/pull side in place.
  "${COMPOSE[@]}" up -d --build || return 1
  # Required, not best-effort: without this, caddy can keep serving
  # the previous checkout's Caddyfile through the stale bind mount.
  # deploy_sha is also the rollback path, so rollback rebinds too.
  recreate_caddy || return 1
  # Best-effort here; the health check verifies web cannot reach
  # IMDS either way, and a firewall failure is loud in the log.
  install_imds_firewall \
    || echo "deploy: WARNING IMDS firewall install failed" >&2
  health_check "$3" "$2"
}

rollback() {
  if restore_state && deploy_sha "$PREV_SHA" "rollback" 300; then
    echo "deploy: rollback to $PREV_SHA succeeded; $SHA NOT deployed" >&2
    return 0
  fi
  echo "deploy: ROLLBACK FAILED; manual recovery needed" >&2
  # restore_state stops app services before restoring; if it (or
  # the rollback deploy) failed midway, at least bring containers
  # back up on the current checkout instead of leaving prod down.
  ensure_running
  return 1
}

# --- Prune old per-SHA images ---------------------------------------
# Every deploy builds lucasslf/*:$SHA images and nothing removed
# them, so a merge burst fills the disk with stale images until
# backup/build fails (same failure class as unpruned backups).
# After a successful deploy keep only the current and previous
# SHA tags (previous = rollback target, no rebuild needed) plus
# dangling-image prune. Best effort: a prune failure warns, it
# must not fail an otherwise healthy deploy.
prune_old_images() {
  local img
  "${DOCKER[@]}" images --format '{{.Repository}}:{{.Tag}}' \
      --filter 'reference=lucasslf/*' 2>/dev/null \
    | while IFS= read -r img; do
        case "$img" in
          *":$SHA"|*":$PREV_SHA"|*":local"|*":<none>") ;;
          *) echo "deploy: pruning old image $img"
             "${DOCKER[@]}" rmi "$img" >/dev/null 2>&1 \
               || echo "deploy: WARNING could not remove $img" >&2 ;;
        esac
      done
  "${DOCKER[@]}" image prune -f >/dev/null 2>&1 \
    || echo "deploy: WARNING dangling image prune failed" >&2
  # Build cache is the bigger leak: image prune does not touch it,
  # and per-deploy compose builds grew it to 39 GB (disk alarm
  # 2026-12-10, 81% of 58 GB). Cap retained cache; best effort.
  "${DOCKER[@]}" builder prune -f --keep-storage 2GB >/dev/null 2>&1 \
    || "${DOCKER[@]}" builder prune -af >/dev/null 2>&1 \
    || echo "deploy: WARNING builder cache prune failed" >&2
}

main() {
  SHA="${1:?usage: deploy-host.sh <target-sha>}"
  cd "$DEPLOY_ROOT" || exit 1
  # Host-side deploy lock (issue #159): if the workflow job is
  # killed while this script keeps running under SSM, the freed
  # concurrency slot must not let a second deploy checkout/compose
  # concurrently with the orphan. Non-blocking: a concurrent deploy
  # fails loudly instead of queueing behind an unknown state.
  if command -v flock >/dev/null 2>&1; then
    exec 9>"$DEPLOY_ROOT/.deploy.lock"
    if ! flock -n 9; then
      echo "deploy: another deploy holds $DEPLOY_ROOT/.deploy.lock; aborting" >&2
      exit 1
    fi
  else
    echo "deploy: WARNING flock not found; deploy lock not held" >&2
  fi
  PREV_SHA=$("${GIT[@]}" rev-parse HEAD 2>/dev/null || echo "")
  echo "deploy: $PREV_SHA -> $SHA"

  if ! backup_state; then
    echo "deploy: ABORTED, pre-deploy backup failed; nothing changed" >&2
    write_deploy_status backup_aborted
    # A previous failed deploy may have left containers stopped;
    # restarting the current checkout is safe and may revive prod.
    ensure_running
    exit 1
  fi

  if deploy_sha "$SHA" "new" 300; then
    prune_old_images
    write_deploy_status success
    echo "deploy: SUCCESS $SHA"
    exit 0
  fi

  echo "deploy: FAILED for $SHA" >&2
  if [ -z "$PREV_SHA" ] || [ "$PREV_SHA" = "$SHA" ]; then
    echo "deploy: no previous SHA to roll back to" >&2
    write_deploy_status failed_no_rollback
    exit 1
  fi
  echo "deploy: rolling back to $PREV_SHA" >&2
  if rollback; then
    write_deploy_status failed_rolled_back
  else
    write_deploy_status rollback_failed
  fi
  exit 1
}

if [ "${DEPLOY_HOST_LIB_ONLY:-}" != "1" ]; then
  main "$@"
fi
