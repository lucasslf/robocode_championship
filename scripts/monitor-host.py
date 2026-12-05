#!/usr/bin/env python3
"""Host monitoring checks for the single-host production deploy.

Run periodically on the robocode host (systemd timer templates in
deploy/monitoring/, runbook in docs/monitoring-alerting.md). This
covers what deploy-time health cannot: the stack degrading *between*
deploys. Checks, each ok/warn/crit:

- disk: filesystem + inode use of the deploy root.
- backup_age: newest pre-deploy backup under backups/ (backups are
  pre-deploy only, so age grows whenever deploys stop).
- battles: pending depth / oldest pending / last finished from the
  championship SQLite read model -- a battle stall (runner or Kafka
  consumer dead) shows up as pending battles aging without finishes.
- containers: every long-running compose service running and not
  unhealthy, plus restart-count deltas since the previous run
  (restart loops; state kept in .monitor-state.json).
- service_health: robot/championship /health inside the compose
  network (503 when a Kafka consumer thread is dead, which the
  public site does not reveal).
- public_http: the public site (MONITOR_PUBLIC_URL, else
  https://$DOMAIN from the host .env -- only the DOMAIN line is
  read, no other value is parsed or printed).
- last_deploy: .last-deploy.json written by scripts/deploy-host.sh;
  a failed deploy stays crit until a later deploy succeeds.

Alerting: if MONITOR_ALERT_WEBHOOK_URL is set (environment only,
never a CLI argument, never printed), warn/crit results are POSTed
as JSON {"text": ..., "content": ..., "checks": [...]} -- the text
field fits Slack-style webhooks, content fits Discord-style ones.
Alerts are deduplicated by the set of failing checks with a
cooldown re-alert, and a recovery message is sent when everything
returns to ok. Without a webhook the results go to stdout/journal
only and the exit code carries the signal: 0 ok, 1 warn, 2 crit.

Stdlib only; read-only against production state (SQLite opened
mode=ro, docker inspect/ps/exec GETs). While a deploy holds
.deploy.lock the run skips alerting entirely (containers are
expected to be mid-recreation) and exits 0.
"""

import argparse
import dataclasses
import datetime
import fcntl
import json
import os
import pathlib
import re
import shlex
import shutil
import sqlite3
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

OK, WARN, CRIT, SKIP = 'ok', 'warn', 'crit', 'skip'
_SEVERITY = {OK: 0, SKIP: 0, WARN: 1, CRIT: 2}

EXPECTED_SERVICES = (
    'kafka', 'database', 'battle-service-mongo', 'robot-service',
    'championship-service', 'web', 'battle-service', 'battle-runner',
    'caddy',
)
# Internal /health endpoints (service -> port). Both report Kafka
# consumer liveness; battle roles have no HTTP health endpoint and
# are covered by the containers + battles checks.
HEALTH_ENDPOINTS = {'robot-service': 8080, 'championship-service': 8081}


@dataclasses.dataclass
class Check:
    name: str
    status: str
    detail: str

    def to_dict(self):
        return {'name': self.name, 'status': self.status,
                'detail': self.detail}


def _env_float(name, default):
    try:
        return float(os.environ[name])
    except (KeyError, ValueError):
        return default


def _env_int(name, default):
    try:
        return int(os.environ[name])
    except (KeyError, ValueError):
        return default


# --- disk ------------------------------------------------------------

def evaluate_disk(used_percent, inode_percent, warn=80.0, crit=90.0):
    worst = max(used_percent, inode_percent or 0.0)
    detail = f'{used_percent:.1f}% of filesystem used'
    if inode_percent is not None:
        detail += f', {inode_percent:.1f}% of inodes used'
    if worst >= crit:
        return Check('disk', CRIT, detail + f' (crit >= {crit:.0f}%)')
    if worst >= warn:
        return Check('disk', WARN, detail + f' (warn >= {warn:.0f}%)')
    return Check('disk', OK, detail)


def check_disk(path, warn, crit):
    try:
        usage = shutil.disk_usage(path)
        inode_percent = None
        try:
            stat = os.statvfs(path)
            if stat.f_files:
                inode_percent = 100.0 * (1 - stat.f_favail / stat.f_files)
        except OSError:
            pass
        return evaluate_disk(100.0 * usage.used / usage.total,
                             inode_percent, warn, crit)
    except OSError as error:
        return Check('disk', CRIT, f'cannot stat {path}: {error}')


# --- backup age ------------------------------------------------------

def newest_backup(backup_root):
    """(path, mtime) of the newest predeploy-* backup, or None.

    The manifest mtime is the backup completion time; fall back to
    the directory mtime for a backup that died before its manifest.
    """
    root = pathlib.Path(backup_root)
    if not root.is_dir():
        return None
    newest = None
    for entry in root.glob('predeploy-*'):
        if not entry.is_dir():
            continue
        manifest = entry / 'manifest.txt'
        try:
            mtime = (manifest if manifest.is_file() else entry).stat().st_mtime
        except OSError:
            continue
        if newest is None or mtime > newest[1]:
            newest = (entry, mtime)
    return newest


def evaluate_backup_age(age_hours, has_manifest, warn_hours=72.0,
                        crit_hours=168.0):
    if age_hours is None:
        return Check('backup_age', CRIT,
                     'no pre-deploy backup found under backups/')
    detail = f'newest backup is {age_hours:.1f}h old'
    if not has_manifest:
        detail += ' and has no manifest.txt (incomplete?)'
    if age_hours >= crit_hours:
        return Check('backup_age', CRIT,
                     detail + f' (crit >= {crit_hours:.0f}h; backups are '
                     'pre-deploy only -- deploy or add a scheduled backup)')
    if age_hours >= warn_hours or not has_manifest:
        return Check('backup_age', WARN,
                     detail + f' (warn >= {warn_hours:.0f}h)')
    return Check('backup_age', OK, detail)


def check_backup_age(deploy_root, now, warn_hours, crit_hours):
    found = newest_backup(pathlib.Path(deploy_root) / 'backups')
    if found is None:
        return evaluate_backup_age(None, False, warn_hours, crit_hours)
    entry, mtime = found
    return evaluate_backup_age(
        max(0.0, (now - mtime) / 3600.0),
        (entry / 'manifest.txt').is_file(), warn_hours, crit_hours)


# --- battle stall ----------------------------------------------------

def parse_timestamp(value):
    """SQLite/SQLAlchemy timestamp -> epoch seconds (naive = UTC)."""
    if value is None:
        return None
    if isinstance(value, (int, float)):
        return float(value)
    text = str(value).strip().replace('Z', '+00:00')
    try:
        parsed = datetime.datetime.fromisoformat(text)
    except ValueError:
        return None
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=datetime.timezone.utc)
    return parsed.timestamp()


def evaluate_battles(pending, oldest_pending_at, last_finished_at,
                     failed_last_hour, now, stall_minutes=30.0,
                     failed_warn=5):
    detail = f'{pending} pending'
    if last_finished_at is not None:
        detail += (f', last finished '
                   f'{(now - last_finished_at) / 60.0:.0f}m ago')
    else:
        detail += ', no finished battle recorded'
    if failed_last_hour:
        detail += f', {failed_last_hour} failed in the last hour'
    if pending > 0 and oldest_pending_at is not None:
        oldest_age = (now - oldest_pending_at) / 60.0
        detail += f', oldest pending {oldest_age:.0f}m old'
        no_finish = (last_finished_at is None
                     or (now - last_finished_at) / 60.0 >= stall_minutes)
        # Stall = pending aging AND finishes stopped. A deep but
        # draining queue (big private ladder) only warns; a single
        # battle pending past 2x the stall window crits even while
        # others finish (lost/poison battle; stale-pending expiry
        # should have failed it by then).
        if (oldest_age >= stall_minutes and no_finish) \
                or oldest_age >= 2 * stall_minutes \
                or (no_finish and oldest_age >= 10):
            return Check(
                'battles', CRIT,
                detail + f' (stall: pending battles aging past '
                f'{stall_minutes:.0f}m without finishing; check '
                'battle-runner and the Kafka consumers)')
        if oldest_age >= stall_minutes:
            return Check(
                'battles', WARN,
                detail + ' (backlog: oldest pending is old but '
                'battles are still finishing)')
    if failed_warn > 0 and failed_last_hour >= failed_warn:
        return Check('battles', WARN,
                     detail + f' (warn >= {failed_warn} failed/hour; '
                     'stale-pending expiry marks stalled battles failed)')
    return Check('battles', OK, detail)


def check_battles(db_path, now, stall_minutes, failed_warn):
    if not db_path or not pathlib.Path(db_path).is_file():
        return Check('battles', CRIT,
                     'championship database not found; cannot verify '
                     'battles are finishing (set MONITOR_CHAMPIONSHIP_DB)')
    try:
        conn = sqlite3.connect(f'file:{db_path}?mode=ro', uri=True,
                               timeout=5)
        try:
            pending, oldest = conn.execute(
                "SELECT COUNT(*), MIN(created_at) FROM battle_result "
                "WHERE status = 'pending'").fetchone()
            last_finished = conn.execute(
                "SELECT MAX(finished_at) FROM battle_result "
                "WHERE status = 'finished'").fetchone()[0]
            hour_ago = datetime.datetime.fromtimestamp(
                now - 3600, datetime.timezone.utc).strftime(
                    '%Y-%m-%d %H:%M:%S')
            # Failed rows carry no finished_at; created_at is when
            # the battle was scheduled, so this counts recently
            # scheduled battles already marked failed (expiry wave).
            failed = conn.execute(
                "SELECT COUNT(*) FROM battle_result "
                "WHERE status = 'failed' AND created_at >= ?",
                (hour_ago,)).fetchone()[0]
        finally:
            conn.close()
    except sqlite3.Error as error:
        return Check('battles', CRIT,
                     f'cannot read championship database: {error}')
    return evaluate_battles(pending, parse_timestamp(oldest),
                            parse_timestamp(last_finished), failed,
                            now, stall_minutes, failed_warn)


# --- containers + restart loops --------------------------------------

def parse_compose_ps(text):
    """docker compose ps --format json: array or JSON lines."""
    text = text.strip()
    if not text:
        return []
    try:
        parsed = json.loads(text)
        return parsed if isinstance(parsed, list) else [parsed]
    except ValueError:
        rows = []
        for line in text.splitlines():
            line = line.strip()
            if line:
                rows.append(json.loads(line))
        return rows


def evaluate_containers(rows, restart_counts, previous_restarts,
                        restart_delta_crit=3):
    by_service = {}
    for row in rows:
        by_service.setdefault(row.get('Service', ''), []).append(row)
    problems = []
    for service in EXPECTED_SERVICES:
        entries = by_service.get(service, [])
        if not entries:
            problems.append(f'{service} missing')
            continue
        for entry in entries:
            state = str(entry.get('State', '')).lower()
            health = str(entry.get('Health', '')).lower()
            if state != 'running':
                problems.append(f'{service} is {state or "not running"}')
            elif health == 'unhealthy':
                problems.append(f'{service} unhealthy')
    restart_problems = []
    for service, count in sorted(restart_counts.items()):
        previous = previous_restarts.get(service)
        if previous is None:
            continue
        delta = count - previous
        if delta >= restart_delta_crit:
            restart_problems.append(
                f'{service} restarted {delta}x since last check')
        elif delta > 0:
            restart_problems.append(
                f'{service} restarted {delta}x since last check')
    if problems or any(
            (restart_counts.get(s, 0) - previous_restarts.get(s, 0))
            >= restart_delta_crit for s in restart_counts
            if s in previous_restarts):
        return Check('containers', CRIT,
                     '; '.join(problems + restart_problems))
    if restart_problems:
        return Check('containers', WARN, '; '.join(restart_problems))
    return Check('containers', OK,
                 f'{len(EXPECTED_SERVICES)} services running')


def _run(command, cwd=None, timeout=30):
    return subprocess.run(command, cwd=cwd, timeout=timeout,
                          capture_output=True, text=True)


def check_containers(deploy_root, docker_cmd, previous_restarts,
                     restart_delta_crit, runner=_run):
    compose = docker_cmd + ['compose', '-f', 'docker-compose.yml',
                            '-f', 'docker-compose.prod.yml']
    try:
        result = runner(compose + ['ps', '-a', '--format', 'json'],
                        cwd=deploy_root)
    except (OSError, subprocess.TimeoutExpired) as error:
        return Check('containers', CRIT,
                     f'cannot run docker compose ps: {error}'), {}
    if result.returncode != 0:
        return Check('containers', CRIT,
                     'docker compose ps failed '
                     f'(exit {result.returncode})'), {}
    try:
        rows = parse_compose_ps(result.stdout)
    except ValueError:
        return Check('containers', CRIT,
                     'cannot parse docker compose ps output'), {}
    # Restart counts keyed by container name (battle-runner may
    # have replicas); a recreated container (deploy) resets to 0,
    # which reads as a negative delta and is ignored.
    restart_counts = {}
    ids = {(row.get('Name') or row.get('Service')):
           row.get('ID') or row.get('Id')
           for row in rows if row.get('Service') in EXPECTED_SERVICES}
    ids = {svc: cid for svc, cid in ids.items() if cid}
    if ids:
        try:
            inspect = runner(
                docker_cmd + ['inspect', '-f',
                              '{{.RestartCount}}'] + list(ids.values()),
                cwd=deploy_root)
            if inspect.returncode == 0:
                counts = inspect.stdout.split()
                if len(counts) == len(ids):
                    restart_counts = {
                        svc: int(count)
                        for svc, count in zip(ids, counts)}
        except (OSError, ValueError, subprocess.TimeoutExpired):
            restart_counts = {}
    return (evaluate_containers(rows, restart_counts, previous_restarts,
                                restart_delta_crit),
            restart_counts)


def check_service_health(deploy_root, docker_cmd, runner=_run):
    compose = docker_cmd + ['compose', '-f', 'docker-compose.yml',
                            '-f', 'docker-compose.prod.yml']
    problems = []
    for service, port in sorted(HEALTH_ENDPOINTS.items()):
        probe = (
            'import sys, urllib.request\n'
            'try:\n'
            f'    with urllib.request.urlopen('
            f'"http://localhost:{port}/health", timeout=5) as r:\n'
            '        sys.exit(0 if r.status == 200 else 1)\n'
            'except Exception:\n'
            '    sys.exit(1)\n')
        try:
            result = runner(compose + ['exec', '-T', service,
                                       'python3', '-c', probe],
                            cwd=deploy_root)
            if result.returncode != 0:
                problems.append(
                    f'{service} /health not ok (consumer down?)')
        except (OSError, subprocess.TimeoutExpired):
            problems.append(f'{service} /health probe failed to run')
    if problems:
        return Check('service_health', CRIT, '; '.join(problems))
    return Check('service_health', OK,
                 'robot/championship /health ok (consumers alive)')


def discover_championship_db(docker_cmd, runner=_run):
    """Host path of championship.db via the container's /data mount."""
    fmt = ('{{range .Mounts}}{{if eq .Destination "/data"}}'
           '{{.Source}}{{end}}{{end}}')
    try:
        result = runner(docker_cmd + ['inspect', '-f', fmt,
                                      'championship-service'])
    except (OSError, subprocess.TimeoutExpired):
        return None
    source = result.stdout.strip()
    if result.returncode != 0 or not source:
        return None
    return str(pathlib.Path(source) / 'championship.db')


# --- public HTTP -----------------------------------------------------

_DOMAIN_RE = re.compile(r'^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$')


def domain_from_env_file(env_path):
    """DOMAIN from the host .env; no other line is parsed or kept."""
    try:
        with open(env_path, encoding='utf-8', errors='replace') as handle:
            for line in handle:
                if line.startswith('DOMAIN='):
                    value = line[len('DOMAIN='):].strip().strip('"\'')
                    return value if _DOMAIN_RE.match(value) else None
    except OSError:
        return None
    return None


def check_public_http(url, opener=None, attempts=2):
    if not url:
        return Check('public_http', WARN,
                     'no public URL configured (set MONITOR_PUBLIC_URL '
                     'or DOMAIN in the host .env)')
    host = urllib.parse.urlparse(url).hostname or 'public site'
    last = 'no response'
    for attempt in range(attempts):
        if attempt:
            time.sleep(5)
        try:
            request = urllib.request.Request(
                url, headers={'User-Agent': 'robocode-monitor/1'})
            open_fn = opener or urllib.request.urlopen
            with open_fn(request, timeout=10) as response:
                if response.status == 200:
                    return Check('public_http', OK,
                                 f'https://{host}/ returned 200')
                last = f'HTTP {response.status}'
        except urllib.error.HTTPError as error:
            last = f'HTTP {error.code}'
        except Exception as error:  # DNS/TLS/timeout: class only
            last = type(error).__name__
    return Check('public_http', CRIT,
                 f'public site {host} not answering 200 ({last})')


# --- last deploy -----------------------------------------------------

def evaluate_last_deploy(record, now):
    if record is None:
        return Check('last_deploy', WARN,
                     'no .last-deploy.json yet (written by '
                     'deploy-host.sh from the next deploy on)')
    status = record.get('status', 'unknown')
    sha = str(record.get('sha', ''))[:12] or 'unknown'
    finished = parse_timestamp(record.get('finished_utc'))
    age = (f', {(now - finished) / 3600.0:.1f}h ago'
           if finished is not None else '')
    if status == 'success':
        return Check('last_deploy', OK,
                     f'last deploy succeeded ({sha}{age})')
    return Check('last_deploy', CRIT,
                 f'last deploy status is {status} for {sha}{age}; '
                 'master is not deployed until a deploy succeeds')


def check_last_deploy(deploy_root, now):
    path = pathlib.Path(deploy_root) / '.last-deploy.json'
    try:
        record = json.loads(path.read_text(encoding='utf-8'))
        if not isinstance(record, dict):
            raise ValueError('not an object')
    except FileNotFoundError:
        record = None
    except (OSError, ValueError):
        return Check('last_deploy', WARN,
                     '.last-deploy.json is unreadable/malformed')
    return evaluate_last_deploy(record, now)


# --- alerting --------------------------------------------------------

def alert_key(checks):
    return ','.join(sorted(f'{c.name}:{c.status}' for c in checks
                           if c.status in (WARN, CRIT)))


def should_alert(checks, state, now, cooldown_seconds):
    """(send?, recovered?) given the previous run's state."""
    key = alert_key(checks)
    if not key:
        return False, bool(state.get('last_alert_key'))
    if key != state.get('last_alert_key'):
        return True, False
    last_at = state.get('last_alert_at') or 0
    return (now - last_at) >= cooldown_seconds, False


def format_alert(checks, recovered=False):
    if recovered:
        return 'robocode monitor: all checks recovered to ok'
    lines = ['robocode monitor alert:']
    for check in checks:
        if check.status in (WARN, CRIT):
            lines.append(f'- {check.status.upper()} {check.name}: '
                         f'{check.detail}')
    return '\n'.join(lines)


def send_webhook(url, checks, recovered=False, opener=None):
    """POST the alert. Returns True on a 2xx; never logs the URL."""
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme != 'https' and parsed.hostname not in (
            'localhost', '127.0.0.1'):
        print('monitor: MONITOR_ALERT_WEBHOOK_URL must be https; '
              'not sending', file=sys.stderr)
        return False
    message = format_alert(checks, recovered)
    payload = json.dumps({
        'text': message,
        'content': message,
        'checks': [c.to_dict() for c in checks],
        'recovered': recovered,
    }).encode('utf-8')
    request = urllib.request.Request(
        url, data=payload,
        headers={'Content-Type': 'application/json',
                 'User-Agent': 'robocode-monitor/1'})
    try:
        open_fn = opener or urllib.request.urlopen
        with open_fn(request, timeout=10) as response:
            return 200 <= response.status < 300
    except Exception as error:
        print(f'monitor: alert webhook failed ({type(error).__name__})',
              file=sys.stderr)
        return False


# --- state -----------------------------------------------------------

def load_state(path):
    try:
        state = json.loads(pathlib.Path(path).read_text(encoding='utf-8'))
        return state if isinstance(state, dict) else {}
    except (OSError, ValueError):
        return {}


def save_state(path, state):
    path = pathlib.Path(path)
    tmp = path.with_name(path.name + f'.tmp{os.getpid()}')
    try:
        tmp.write_text(json.dumps(state), encoding='utf-8')
        os.chmod(tmp, 0o600)
        tmp.replace(path)
    except OSError as error:
        print(f'monitor: cannot write state file: {error}',
              file=sys.stderr)
        try:
            tmp.unlink()
        except OSError:
            pass


def deploy_in_progress(deploy_root):
    lock_path = pathlib.Path(deploy_root) / '.deploy.lock'
    if not lock_path.exists():
        return False
    try:
        handle = open(lock_path, 'r+')
    except OSError:
        return False
    try:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        fcntl.flock(handle, fcntl.LOCK_UN)
        return False
    except OSError:
        return True
    finally:
        handle.close()


# --- main ------------------------------------------------------------

def collect_checks(args, state, now):
    checks = [check_disk(args.deploy_root, args.disk_warn, args.disk_crit),
              check_backup_age(args.deploy_root, now,
                               args.backup_warn_hours,
                               args.backup_crit_hours),
              check_last_deploy(args.deploy_root, now)]
    docker_cmd = shlex.split(args.docker_cmd)
    restart_counts = {}
    if args.skip_docker:
        checks.append(Check('containers', SKIP, 'skipped (--skip-docker)'))
        checks.append(Check('service_health', SKIP,
                            'skipped (--skip-docker)'))
    else:
        containers, restart_counts = check_containers(
            args.deploy_root, docker_cmd,
            state.get('restart_counts') or {}, args.restart_delta_crit)
        checks.append(containers)
        checks.append(check_service_health(args.deploy_root, docker_cmd))
    db_path = args.championship_db
    if not db_path and not args.skip_docker:
        db_path = discover_championship_db(docker_cmd)
    if args.skip_docker and not db_path:
        checks.append(Check('battles', SKIP,
                            'skipped (--skip-docker, no '
                            'MONITOR_CHAMPIONSHIP_DB)'))
    else:
        checks.append(check_battles(db_path, now, args.battle_stall_minutes,
                                    args.failed_battles_warn))
    if args.skip_http:
        checks.append(Check('public_http', SKIP, 'skipped (--skip-http)'))
    else:
        url = args.public_url
        if not url:
            domain = domain_from_env_file(
                pathlib.Path(args.deploy_root) / '.env')
            url = f'https://{domain}/' if domain else None
        checks.append(check_public_http(url))
    return checks, restart_counts


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        '--deploy-root',
        default=os.environ.get('DEPLOY_ROOT', '/opt/robocode'))
    parser.add_argument('--state-file', default=os.environ.get(
        'MONITOR_STATE_FILE'))
    parser.add_argument('--docker-cmd', default=os.environ.get(
        'MONITOR_DOCKER_CMD', 'docker'),
        help='docker invocation, e.g. "sudo -u ubuntu docker"')
    parser.add_argument('--championship-db', default=os.environ.get(
        'MONITOR_CHAMPIONSHIP_DB'))
    parser.add_argument('--public-url', default=os.environ.get(
        'MONITOR_PUBLIC_URL'))
    parser.add_argument('--disk-warn', type=float, default=_env_float(
        'MONITOR_DISK_WARN_PERCENT', 80.0))
    parser.add_argument('--disk-crit', type=float, default=_env_float(
        'MONITOR_DISK_CRIT_PERCENT', 90.0))
    parser.add_argument('--backup-warn-hours', type=float,
                        default=_env_float('MONITOR_BACKUP_WARN_HOURS', 72.0))
    parser.add_argument('--backup-crit-hours', type=float,
                        default=_env_float('MONITOR_BACKUP_CRIT_HOURS', 168.0))
    parser.add_argument('--battle-stall-minutes', type=float,
                        default=_env_float('MONITOR_BATTLE_STALL_MINUTES',
                                           30.0))
    parser.add_argument('--failed-battles-warn', type=int,
                        default=_env_int('MONITOR_FAILED_BATTLES_WARN', 5))
    parser.add_argument('--restart-delta-crit', type=int,
                        default=_env_int('MONITOR_RESTART_DELTA_CRIT', 3))
    parser.add_argument('--alert-cooldown-hours', type=float,
                        default=_env_float('MONITOR_ALERT_COOLDOWN_HOURS',
                                           6.0))
    parser.add_argument('--skip-docker', action='store_true')
    parser.add_argument('--skip-http', action='store_true')
    parser.add_argument('--no-alert', action='store_true',
                        help='report only; never POST the webhook')
    parser.add_argument('--ignore-deploy-lock', action='store_true')
    parser.add_argument('--json', action='store_true',
                        help='print checks as JSON')
    return parser.parse_args(argv)


def main(argv=None, now=None):
    args = parse_args(argv)
    now = time.time() if now is None else now
    if not args.ignore_deploy_lock and deploy_in_progress(args.deploy_root):
        print('monitor: deploy in progress; skipping this run')
        return 0
    state_path = args.state_file or str(
        pathlib.Path(args.deploy_root) / '.monitor-state.json')
    state = load_state(state_path)
    checks, restart_counts = collect_checks(args, state, now)
    worst = max((_SEVERITY[c.status] for c in checks), default=0)

    if args.json:
        print(json.dumps([c.to_dict() for c in checks], indent=2))
    else:
        for check in checks:
            print(f'{check.status.upper():4} {check.name}: {check.detail}')

    send, recovered = should_alert(
        checks, state, now, args.alert_cooldown_hours * 3600)
    webhook = os.environ.get('MONITOR_ALERT_WEBHOOK_URL', '').strip()
    alerted = False
    if (send or recovered) and webhook and not args.no_alert:
        alerted = send_webhook(webhook, checks, recovered)
        if not alerted:
            # Keep the old alert state so the next run retries.
            send = recovered = False
    new_state = dict(state)
    if restart_counts:
        new_state['restart_counts'] = restart_counts
    if alerted and recovered:
        new_state['last_alert_key'] = ''
        new_state['last_alert_at'] = now
    elif alerted:
        new_state['last_alert_key'] = alert_key(checks)
        new_state['last_alert_at'] = now
    elif not webhook and not alert_key(checks):
        # No webhook configured: nothing to dedupe against, but do
        # not leave a stale key that would suppress the first real
        # alert once one is configured.
        new_state['last_alert_key'] = ''
    save_state(state_path, new_state)
    return worst


if __name__ == '__main__':
    sys.exit(main())
