#!/usr/bin/env bash
# Restore drill for scripts/deploy-host.sh (issue #151), run in CI
# (python-tests job). Docker/sudo/git/aws are stubbed against a
# temp state dir, so the real backup_state/restore_state functions
# run end to end: back up all state, mutate it as a failed
# migration deploy would, roll back, and assert every snapshot is
# restored. Also asserts a no-migration rollback preserves live
# data, and a failed backup aborts.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
STATE="$TMP/state"
BIN="$TMP/bin"
mkdir -p "$STATE/volumes/robot-files" "$STATE/volumes/recordings" \
  "$STATE/volumes/championship-data" "$BIN" "$TMP/opt"
export STUB_STATE="$STATE"

# --- stubs -----------------------------------------------------------
cat > "$BIN/sudo" <<'EOF'
#!/usr/bin/env bash
[ "$1" = "-u" ] && shift 2
exec "$@"
EOF
cat > "$BIN/git" <<'EOF'
#!/usr/bin/env bash
echo "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
EOF
cat > "$BIN/aws" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF
cat > "$BIN/docker" <<'EOF'
#!/usr/bin/env bash
# Stub docker: inspect (volume source) + compose exec/stop against
# $STUB_STATE files simulating MySQL/SQLite/Mongo contents.
set -uo pipefail
S="$STUB_STATE"
if [ "$1" = "inspect" ]; then
  fmt="$3"; container="$4"
  case "$fmt" in
    *NetworkSettings*)
      echo '{"robocode_egress":{"Gateway":"172.20.0.1","IPPrefixLen":16},"robocode_backend":{"Gateway":"172.21.0.1","IPPrefixLen":16}}'
      exit 0 ;;
  esac
  dest=$(printf '%s' "$fmt" | grep -o 'Destination "[^"]*"' | cut -d'"' -f2)
  case "$container:$dest" in
    robot-service:/var/files) echo "$S/volumes/robot-files" ;;
    championship-service:/data) echo "$S/volumes/championship-data" ;;
    battle-service:/recordings) echo "$S/volumes/recordings" ;;
    *) echo "" ;;
  esac
  exit 0
fi
case "$1" in
  images) printf '%s\n' \
      "lucasslf/web:$STUB_SHA_CUR" "lucasslf/web:$STUB_SHA_PREV" \
      "lucasslf/web:deadbeefdeadbeef" "lucasslf/robot-service:local" ;;
  rmi) echo "rmi $2" >> "$S/rmi.log" ;;
  image) echo "image $*" >> "$S/rmi.log" ;;
  builder) echo "builder $*" >> "$S/rmi.log" ;;
  compose) ;;
  *) exit 1 ;;
esac
[ "$1" = "compose" ] || exit 0
shift
while [ "$1" = "-f" ]; do shift 2; done
sub="$1"; shift
case "$sub" in
  stop) echo "stop $*" >> "$S/stopped.log"; exit 0 ;;
  up) echo "up $*" >> "$S/up.log"; exit 0 ;;
  exec)
    [ "$1" = "-T" ] && shift
    svc="$1"; shift
    cmd="$*"
    case "$svc" in
      database)
        case "$cmd" in
          *mysqldump*)
            [ -f "$S/fail-mysqldump" ] && exit 1
            cat "$S/mysql.state" ;;
          *"SELECT version_num"*) cat "$S/mysql.rev" ;;
          *"information_schema"*) echo "dropped" > "$S/mysql.state" ;;
          *mysql*) cat > "$S/mysql.state" ;;
          *) exit 1 ;;
        esac ;;
      championship-service)
        case "$cmd" in
          *backup*) cat "$S/volumes/championship-data/championship.db" ;;
          *"version_num"*) cat "$S/sqlite.rev" ;;
          *) exit 1 ;;
        esac ;;
      battle-service-mongo)
        case "$cmd" in
          mongodump*) echo "$cmd" >> "$S/mongodump.args"
                      gzip -c "$S/mongo.state" ;;
          mongorestore*) gunzip -c > "$S/mongo.state" ;;
          mongosh*) echo "$cmd" >> "$S/mongosh.args"
                    echo "dropped" > "$S/mongo.state" ;;
          *) exit 1 ;;
        esac ;;
      *) exit 1 ;;
    esac ;;
  *) exit 1 ;;
esac
EOF
cat > "$BIN/iptables" <<'EOF'
#!/usr/bin/env bash
echo "iptables $*" >> "$STUB_STATE/iptables.log"
# -C (check rule exists) fails so the jump gets inserted.
[ "$1" = "-C" ] && exit 1
exit 0
EOF
cat > "$BIN/ip6tables" <<'EOF'
#!/usr/bin/env bash
echo "ip6tables $*" >> "$STUB_STATE/iptables.log"
[ "$1" = "-C" ] && exit 1
exit 0
EOF
chmod +x "$BIN"/*
export PATH="$BIN:$PATH"

# --- seed live state (v1) --------------------------------------------
echo "mysql rows v1" > "$STATE/mysql.state"
echo "0001" > "$STATE/mysql.rev"
echo "0001" > "$STATE/sqlite.rev"
echo "mongo docs v1" > "$STATE/mongo.state"
echo "jar v1" > "$STATE/volumes/robot-files/robot.jar"
echo "recording v1" > "$STATE/volumes/recordings/battle1.jsonl.gz"
make_sqlite() { # path value alembic-revision
  python3 -c '
import sqlite3, sys
conn = sqlite3.connect(sys.argv[1])
conn.execute("DROP TABLE IF EXISTS t")
conn.execute("CREATE TABLE t (v TEXT)")
conn.execute("INSERT INTO t VALUES (?)", (sys.argv[2],))
conn.execute("DROP TABLE IF EXISTS alembic_version")
conn.execute("CREATE TABLE alembic_version (version_num TEXT)")
conn.execute("INSERT INTO alembic_version VALUES (?)", (sys.argv[3],))
conn.commit(); conn.close()' "$1" "$2" "$3"
}
sqlite_value() {
  python3 -c '
import sqlite3, sys
print(sqlite3.connect(sys.argv[1]).execute("SELECT v FROM t").fetchone()[0])' "$1"
}
make_sqlite "$STATE/volumes/championship-data/championship.db" "sqlite v1" "0001"

failures=0
check() { # label expected actual
  if [ "$2" = "$3" ]; then
    echo "ok: $1"
  else
    echo "FAIL: $1: expected '$2', got '$3'" >&2
    failures=$((failures + 1))
  fi
}

export DEPLOY_ROOT="$TMP/opt"
export DEPLOY_HOST_LIB_ONLY=1
# shellcheck disable=SC1091
source "$ROOT/scripts/deploy-host.sh"
PREV_SHA="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
SHA="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

# --- drill 1: backup, failed-migration mutation, restore -------------
backup_state || { echo "FAIL: backup_state" >&2; exit 1; }
for f in mysql.sql.gz championship.db mongo.archive.gz \
         robot-files.tar.gz recordings.tar.gz manifest.txt; do
  [ -s "$BACKUP_DIR/$f" ] || { echo "FAIL: missing $f" >&2; failures=$((failures+1)); }
done
check "manifest robot rev" "robot_alembic_revision=0001" \
  "$(grep '^robot_alembic_revision=' "$BACKUP_DIR/manifest.txt")"

echo "mysql rows v2 (half-migrated)" > "$STATE/mysql.state"
echo "0002" > "$STATE/mysql.rev"
echo "0002" > "$STATE/sqlite.rev"
echo "mongo docs v2" > "$STATE/mongo.state"
echo "jar v2" > "$STATE/volumes/robot-files/robot.jar"
echo "jar uploaded during failed deploy" > "$STATE/volumes/robot-files/new.jar"
echo "recording v2" > "$STATE/volumes/recordings/battle1.jsonl.gz"
make_sqlite "$STATE/volumes/championship-data/championship.db" "sqlite v2" "0002"

restore_state || { echo "FAIL: restore_state" >&2; exit 1; }
check "mysql restored" "mysql rows v1" "$(cat "$STATE/mysql.state")"
check "sqlite restored" "sqlite v1" \
  "$(sqlite_value "$STATE/volumes/championship-data/championship.db")"
check "mongo restored" "mongo docs v1" "$(cat "$STATE/mongo.state")"
check "jar restored" "jar v1" "$(cat "$STATE/volumes/robot-files/robot.jar")"
check "failed-deploy jar removed" "absent" \
  "$([ -e "$STATE/volumes/robot-files/new.jar" ] && echo present || echo absent)"
check "recording restored" "recording v1" \
  "$(cat "$STATE/volumes/recordings/battle1.jsonl.gz")"
check "app services stopped for restore" "yes" \
  "$([ -s "$STATE/stopped.log" ] && echo yes || echo no)"

# --- drill 2: no migration -> live data preserved --------------------
echo "0001" > "$STATE/mysql.rev"
echo "0001" > "$STATE/sqlite.rev"
backup_state || { echo "FAIL: backup_state (2)" >&2; exit 1; }
echo "mysql rows written during failed window" > "$STATE/mysql.state"
echo "jar uploaded during failed window" > "$STATE/volumes/robot-files/new.jar"
restore_state || { echo "FAIL: restore_state (2)" >&2; exit 1; }
check "no-migration mysql preserved" \
  "mysql rows written during failed window" "$(cat "$STATE/mysql.state")"
check "no-migration jar preserved" "present" \
  "$([ -e "$STATE/volumes/robot-files/new.jar" ] && echo present || echo absent)"

# --- drill 3: failed backup aborts -----------------------------------
touch "$STATE/fail-mysqldump"
if backup_state 2>/dev/null; then
  echo "FAIL: backup_state succeeded despite mysqldump failure" >&2
  failures=$((failures + 1))
else
  echo "ok: failed backup aborts"
fi

# --- drill 4: prune old backups before creating a new one ------------
rm -f "$STATE/fail-mysqldump"
for i in 1 2 3 4 5; do
  mkdir -p "$BACKUP_ROOT/predeploy-old$i"
  touch -t "2020010${i}0000" "$BACKUP_ROOT/predeploy-old$i"
done
# sleep: backup dir names are timestamp+sha+pid, same process here
sleep 1
backup_state || { echo "FAIL: backup_state (4)" >&2; exit 1; }
check "backups pruned to keep total" "3" \
  "$(find "$BACKUP_ROOT" -maxdepth 1 -name 'predeploy-*' | wc -l | tr -d ' ')"
check "oldest backups pruned" "absent" \
  "$([ -e "$BACKUP_ROOT/predeploy-old1" ] && echo present || echo absent)"
check "mongodump excludes battle_recordings" "yes" \
  "$(grep -q 'excludeCollection=battle_recordings' "$STATE/mongodump.args" \
     && echo yes || echo no)"

# --- drill 5: restore keeps battle_recordings collection -------------
echo "0002" > "$STATE/mysql.rev"
restore_state || { echo "FAIL: restore_state (5)" >&2; exit 1; }
check "restore drops collections except battle_recordings" "yes" \
  "$(grep -q 'battle_recordings' "$STATE/mongosh.args" \
     && ! grep -q 'dropDatabase' "$STATE/mongosh.args" && echo yes || echo no)"
echo "0001" > "$STATE/mysql.rev"

# --- drill 6: failed rollback still attempts compose up --------------
BACKUP_DIR="$TMP/no-such-backup"
BACKUP_ROBOT_REV="0001"
BACKUP_CHAMPIONSHIP_REV="0001"
echo "0002" > "$STATE/mysql.rev"
rm -f "$STATE/up.log"
if rollback 2>/dev/null; then
  echo "FAIL: rollback succeeded despite missing backup" >&2
  failures=$((failures + 1))
else
  echo "ok: failed rollback reports failure"
fi
check "failed rollback attempts compose up" "yes" \
  "$([ -s "$STATE/up.log" ] && echo yes || echo no)"
echo "0001" > "$STATE/mysql.rev"

# --- drill 7: backup abort attempts compose up -----------------------
touch "$STATE/fail-mysqldump"
rm -f "$STATE/up.log"
( main "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ) 2>/dev/null
check "backup abort exits 1" "1" "$?"
check "backup abort attempts compose up" "yes" \
  "$([ -s "$STATE/up.log" ] && echo yes || echo no)"
# The monitor (scripts/monitor-host.py) alerts on this file.
check "backup abort records last-deploy status" "yes" \
  "$(grep -q '"status":"backup_aborted"' \
     "$DEPLOY_ROOT/.last-deploy.json" && echo yes || echo no)"
rm -f "$STATE/fail-mysqldump"

# --- drill 8: IMDS firewall rules (#155) ----------------------------
rm -f "$STATE/iptables.log"
install_imds_firewall >/dev/null 2>&1
check "imds firewall allows egress subnet" "yes" \
  "$(grep -q 'ROBOCODE-IMDS -s 172.20.0.0/16 -d 169.254.169.254/32 -j RETURN' \
     "$STATE/iptables.log" && echo yes || echo no)"
check "imds firewall drops other container IMDS traffic" "yes" \
  "$(grep -q 'ROBOCODE-IMDS -d 169.254.169.254/32 -j DROP' \
     "$STATE/iptables.log" && echo yes || echo no)"
check "imds firewall hooked into DOCKER-USER" "yes" \
  "$(grep -q 'DOCKER-USER 1 -j ROBOCODE-IMDS' \
     "$STATE/iptables.log" && echo yes || echo no)"
check "imds firewall drops IPv6 metadata" "yes" \
  "$(grep -q 'fd00:ec2::254' "$STATE/iptables.log" \
     && echo yes || echo no)"

# --- drill 9: prune old per-SHA images, keep current+previous -----
export STUB_SHA_CUR="$SHA" STUB_SHA_PREV="$PREV_SHA"
rm -f "$STATE/rmi.log"
prune_old_images >/dev/null 2>&1
check "old image pruned" "yes" \
  "$(grep -q 'rmi lucasslf/web:deadbeefdeadbeef' "$STATE/rmi.log" \
     && echo yes || echo no)"
check "current/previous/local images kept" "no" \
  "$(grep -Eq "rmi lucasslf/.*:($SHA|$PREV_SHA|local)" "$STATE/rmi.log" \
     && echo yes || echo no)"
check "dangling images pruned" "yes" \
  "$(grep -q 'image prune -f' "$STATE/rmi.log" && echo yes || echo no)"
check "builder cache pruned with cap" "yes" \
  "$(grep -q 'builder prune -f --keep-storage 2GB' "$STATE/rmi.log" && echo yes || echo no)"

# --- drill 10: caddy recreated after compose up ---------------------
# The prod Caddyfile is a single-file bind mount; checkout can swap
# its inode while the running container keeps serving the old file.
# Both a normal deploy and rollback (which shares deploy_sha) must
# force-recreate caddy after compose up.
health_check() { return 0; }
install_imds_firewall() { return 0; }
rm -f "$STATE/up.log"
deploy_sha "$SHA" "new" 1 >/dev/null 2>&1 \
  || { echo "FAIL: deploy_sha (caddy drill)" >&2; failures=$((failures+1)); }
check "deploy force-recreates caddy after compose up" \
  "up -d --build
up -d --force-recreate --no-deps caddy" \
  "$(cat "$STATE/up.log")"

# No migration ran, so rollback preserves data and redeploys PREV_SHA.
BACKUP_ROBOT_REV="0001"
BACKUP_CHAMPIONSHIP_REV="0001"
echo "0001" > "$STATE/mysql.rev"
echo "0001" > "$STATE/sqlite.rev"
rm -f "$STATE/up.log"
rollback >/dev/null 2>&1 \
  || { echo "FAIL: rollback (caddy drill)" >&2; failures=$((failures+1)); }
check "rollback force-recreates caddy after compose up" \
  "up -d --build
up -d --force-recreate --no-deps caddy" \
  "$(cat "$STATE/up.log")"

if [ "$failures" -gt 0 ]; then
  echo "test-deploy-host: $failures failure(s)" >&2
  exit 1
fi
echo "test-deploy-host: all drills passed"
