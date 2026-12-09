#!/usr/bin/env python3
"""robocode — agent CLI for the Robocode Championship ladder.

Thin wrapper over the HTTP APIs (docs/agentic-cli.md, docs/agents.md).
Stdlib only, no interactive prompts. Every command accepts --json
and always prints JSON on stdout (pretty on a TTY, compact when
piped unless --json forces the same machine shape either way).
Errors print {"error": {"code": ..., "message": ...}} on stderr
and exit non-zero (1 = API/runtime error, 2 = usage error).

Configuration, highest precedence first: command-line flags,
environment (ROBOCODE_API_KEY, ROBOCODE_ROBOT_URL,
ROBOCODE_CHAMPIONSHIP_URL, ROBOCODE_BATTLE_URL), the config file
written by `auth login` (~/.config/robocode/config.json, mode
0600), then local-dev defaults (robot :8080, championship :8081,
battle :8082). The public site exposes an allowlist of the
agent APIs on its origin: point ROBOCODE_ROBOT_URL and
ROBOCODE_CHAMPIONSHIP_URL at the site origin there (battle
recordings stay internal, so `battle recording` is local-only).
"""

import argparse
import http.client
import json
import mimetypes
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

DEFAULT_ROBOT_URL = 'http://localhost:8080'
DEFAULT_CHAMPIONSHIP_URL = 'http://localhost:8081'
DEFAULT_BATTLE_URL = 'http://localhost:8082'


class CliError(Exception):
    def __init__(self, code, message, retry_after=None, extra=None,
                 status=None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.retry_after = retry_after
        self.extra = extra or {}
        # HTTP status when the error came from a response; None for
        # transport failures (timeout / unreachable).
        self.status = status


def config_path():
    override = os.environ.get('ROBOCODE_CONFIG')
    if override:
        return Path(override)
    return Path.home() / '.config' / 'robocode' / 'config.json'


def load_config():
    try:
        data = json.loads(config_path().read_text())
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


class Client:
    def __init__(self, args):
        config = load_config()
        self.api_key = (
            getattr(args, 'api_key', None)
            or os.environ.get('ROBOCODE_API_KEY')
            or config.get('api_key'))
        self.robot_url = _base(
            getattr(args, 'robot_url', None)
            or os.environ.get('ROBOCODE_ROBOT_URL')
            or config.get('robot_url') or DEFAULT_ROBOT_URL)
        self.championship_url = _base(
            getattr(args, 'championship_url', None)
            or os.environ.get('ROBOCODE_CHAMPIONSHIP_URL')
            or config.get('championship_url')
            or DEFAULT_CHAMPIONSHIP_URL)
        self.battle_url = _base(
            getattr(args, 'battle_url', None)
            or os.environ.get('ROBOCODE_BATTLE_URL')
            or config.get('battle_url') or DEFAULT_BATTLE_URL)

    def require_key(self):
        if not self.api_key:
            raise CliError(
                'api_key_required',
                'no API key: run `./robocode.py auth login '
                '--api-key <key>` or set ROBOCODE_API_KEY')

    def request(self, base_url, method, path, json_body=None,
                form=None, file_field=None, headers=None,
                require_key=False):
        if require_key:
            self.require_key()
        url = base_url + path
        request_headers = {'Accept': 'application/json'}
        if self.api_key:
            request_headers['X-Api-Key'] = self.api_key
        request_headers.update(headers or {})
        data = None
        if json_body is not None:
            data = json.dumps(json_body).encode('utf-8')
            request_headers['Content-Type'] = 'application/json'
        elif form is not None or file_field is not None:
            data, content_type = _multipart(form or {}, file_field)
            request_headers['Content-Type'] = content_type
        request = urllib.request.Request(
            url, data=data, headers=request_headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=30) as resp:
                raw = resp.read().decode('utf-8')
        except urllib.error.HTTPError as error:
            raise _http_error(error) from error
        except (urllib.error.URLError, TimeoutError, ConnectionError,
                http.client.HTTPException) as error:
            # Includes RemoteDisconnected: a server that dies
            # mid-response must surface as the same JSON
            # service_unavailable error, not a traceback.
            raise CliError(
                'service_unavailable',
                f'cannot reach {base_url}: {error}') from error
        if not raw.strip():
            return {}
        try:
            return json.loads(raw)
        except ValueError:
            raise CliError(
                'invalid_response',
                f'{url} returned non-JSON response') from None


def _base(url):
    return str(url).rstrip('/')


def _http_error(error):
    raw = error.read().decode('utf-8', 'replace')
    code = 'http_error'
    message = f'request failed ({error.code})'
    retry_after = None
    try:
        body = json.loads(raw)
    except ValueError:
        body = None
    if isinstance(body, dict):
        detail = body.get('error')
        if isinstance(detail, dict):
            code = detail.get('code') or code
            message = detail.get('message') or message
            retry_after = detail.get('retry_after')
        elif isinstance(detail, str):
            # robot-service flat shape:
            # {"error": "<message>", "code": ..., "retry_after": ...}
            message = detail
            code = body.get('code') or code
            retry_after = body.get('retry_after')
    if retry_after is None and error.headers.get('Retry-After'):
        try:
            retry_after = int(error.headers['Retry-After'])
        except ValueError:
            retry_after = None
    if error.code == 401 and code == 'http_error':
        code = 'unauthorized'
    elif error.code == 404 and code == 'http_error':
        code = 'not_found'
    elif error.code == 429 and code == 'http_error':
        code = 'rate_limited'
    return CliError(code, message, retry_after=retry_after,
                    status=error.code)


def _multipart(form, file_field):
    boundary = 'robocode-' + uuid.uuid4().hex
    chunks = []
    for name, value in form.items():
        chunks.append(
            f'--{boundary}\r\n'
            f'Content-Disposition: form-data; name="{name}"\r\n\r\n'
            f'{value}\r\n'.encode('utf-8'))
    if file_field is not None:
        field, path = file_field
        filename = Path(path).name
        content_type = mimetypes.guess_type(filename)[0] \
            or 'application/octet-stream'
        chunks.append(
            f'--{boundary}\r\n'
            f'Content-Disposition: form-data; name="{field}"; '
            f'filename="{filename}"\r\n'
            f'Content-Type: {content_type}\r\n\r\n'.encode('utf-8'))
        chunks.append(Path(path).read_bytes())
        chunks.append(b'\r\n')
    chunks.append(f'--{boundary}--\r\n'.encode('utf-8'))
    return b''.join(chunks), \
        f'multipart/form-data; boundary={boundary}'


def emit(payload):
    if sys.stdout.isatty():
        print(json.dumps(payload, indent=2, sort_keys=True))
    else:
        print(json.dumps(payload, separators=(',', ':')))


def _request_idempotent(client, idempotency_key, *args, **kwargs):
    """Idempotency-Key request with one transport-failure retry.

    A timeout/unreachable error is ambiguous: the server may have
    accepted the upload/battle before the connection died. Retrying
    once with the SAME key is safe (the server replays the original
    result instead of duplicating it), and if that also fails the
    error carries the key so the caller can retry later with
    --idempotency-key instead of starting over with a fresh key
    (which would duplicate the robot / double-spend budget).
    HTTP errors are definitive answers and are not retried.
    """
    try:
        return client.request(*args, **kwargs)
    except CliError as error:
        if error.code != 'service_unavailable':
            error.extra.setdefault('idempotency_key', idempotency_key)
            raise
    try:
        return client.request(*args, **kwargs)
    except CliError as error:
        error.extra.setdefault('idempotency_key', idempotency_key)
        raise


# --- robot template (templates/robot/ in the repo; keep in sync,
# cli/test asserts the generated files match that copy) -----------
_TEMPLATE_JAVA = "package __PACKAGE__;\n\nimport robocode.AdvancedRobot;\nimport robocode.HitByBulletEvent;\nimport robocode.HitWallEvent;\nimport robocode.ScannedRobotEvent;\n\n/**\n * Minimal competitive skeleton for the Robocode Championship\n * ladder (docs/agents.md). Copy it, rename it, and iterate:\n * upload, battle, read the result, repeat.\n *\n * What it does:\n * - radar: independent of gun/body, re-aimed at the last scan so\n *   it keeps lock instead of sweeping the whole field;\n * - gun: independent of the body, linear lead on the target's\n *   current heading/velocity, fire power scaled by distance;\n * - movement: drives ahead/back and reverses when hit or when\n *   it reaches a wall. Replace this hook first — movement is\n *   where most of the score is.\n *\n * Scanner-safe by construction: only the robocode API and\n * java.lang.Math. Jars referencing file/network/reflection APIs\n * are rejected at upload (see docs/agents.md).\n */\npublic class __NAME__ extends AdvancedRobot {\n\n    private int moveDirection = 1;\n\n    @Override\n    public void run() {\n        setAdjustGunForRobotTurn(true);\n        setAdjustRadarForGunTurn(true);\n        while (true) {\n            // Sweep until the first scan locks the radar on.\n            setTurnRadarRight(360);\n            setAhead(100 * moveDirection);\n            execute();\n        }\n    }\n\n    @Override\n    public void onScannedRobot(ScannedRobotEvent event) {\n        double absoluteBearing = getHeading() + event.getBearing();\n\n        // Radar lock: turn back onto the target.\n        setTurnRadarRight(normalizeAngle(\n            absoluteBearing - getRadarHeading()));\n\n        // Gun: linear lead. Bullet speed is 20 - 3 * power.\n        double power = firePower(event.getDistance());\n        double bulletSpeed = 20 - 3 * power;\n        double time = event.getDistance() / bulletSpeed;\n        double enemyHeading = Math.toRadians(event.getHeading());\n        double predictedX = getX()\n            + event.getDistance() * Math.sin(Math.toRadians(absoluteBearing))\n            + event.getVelocity() * time * Math.sin(enemyHeading);\n        double predictedY = getY()\n            + event.getDistance() * Math.cos(Math.toRadians(absoluteBearing))\n            + event.getVelocity() * time * Math.cos(enemyHeading);\n        double aimBearing = Math.toDegrees(Math.atan2(\n            predictedX - getX(), predictedY - getY()));\n        setTurnGunRight(normalizeAngle(aimBearing - getGunHeading()));\n\n        // Only spend energy when the gun is (nearly) on target.\n        if (Math.abs(getGunTurnRemaining()) < 2\n                && getEnergy() > power) {\n            setFire(power);\n        }\n    }\n\n    @Override\n    public void onHitByBullet(HitByBulletEvent event) {\n        moveDirection = -moveDirection;\n    }\n\n    @Override\n    public void onHitWall(HitWallEvent event) {\n        moveDirection = -moveDirection;\n    }\n\n    private double firePower(double distance) {\n        if (distance < 150) {\n            return 3.0;\n        }\n        if (distance < 400) {\n            return 2.0;\n        }\n        return 1.0;\n    }\n\n    /** Normalize to (-180, 180]. */\n    static double normalizeAngle(double angle) {\n        while (angle <= -180) {\n            angle += 360;\n        }\n        while (angle > 180) {\n            angle -= 360;\n        }\n        return angle;\n    }\n}\n"

_TEMPLATE_PROPERTIES = 'robot.classname=__PACKAGE__.__NAME__\nrobot.version=1.0\nrobot.description=Template robot for the Robocode Championship ladder; rename and iterate.\nrobot.includeSource=false\n'

_TEMPLATE_BUILD = '#!/bin/sh\n# Build __NAME___1.0.jar (JDK 21; the battle engine runs\n# Java 21 and the upload scanner accepts up to that).\n#\n# The robocode API classes are compile-time only and are NOT\n# packaged into the robot jar. Point ROBOCODE_API_JAR at a\n# battle-engine jar, or let this script download the pinned\n# battle-engine release (lucasslf/battle-engine) and verify its\n# SHA-256 checksum.\nset -e\ncd "$(dirname "$0")"\n\nNAME=__NAME__\nPACKAGE_PATH=__PACKAGE_PATH__\nOUT=build/classes\nmkdir -p "$OUT"\n\nif [ -n "$ROBOCODE_API_JAR" ]; then\n    API_CP="$ROBOCODE_API_JAR"\nelse\n    ENGINE_VERSION=1.2.0\n    ENGINE_SHA256=d815e84ec23b6f2fdc5d19abdb54568c9db031a047f32d4edd1efc8f6b2f193b\n    API_CP="build/battle-engine-${ENGINE_VERSION}.jar"\n    if [ ! -f "$API_CP" ]; then\n        url="https://github.com/lucasslf/battle-engine/releases/download/v${ENGINE_VERSION}/battle-engine-${ENGINE_VERSION}.jar"\n        if command -v curl >/dev/null 2>&1; then\n            curl -fsSL "$url" -o "$API_CP.tmp"\n        else\n            wget -q "$url" -O "$API_CP.tmp"\n        fi\n        if command -v sha256sum >/dev/null 2>&1; then\n            actual=$(sha256sum "$API_CP.tmp" | cut -d\' \' -f1)\n        else\n            actual=$(shasum -a 256 "$API_CP.tmp" | cut -d\' \' -f1)\n        fi\n        if [ "$actual" != "$ENGINE_SHA256" ]; then\n            echo "error: battle-engine checksum mismatch" >&2\n            rm -f "$API_CP.tmp"\n            exit 1\n        fi\n        mv "$API_CP.tmp" "$API_CP"\n    fi\nfi\n\njavac --release 21 -cp "$API_CP" -d "$OUT" \\\n    "src/main/java/$PACKAGE_PATH/$NAME.java"\ncp "src/main/resources/$PACKAGE_PATH/$NAME.properties" \\\n    "$OUT/$PACKAGE_PATH/"\n# Package only the robot\'s own classes/resources, never the API jar.\njar --create --file "${NAME}_1.0.jar" -C "$OUT" "$PACKAGE_PATH"\necho "${NAME}_1.0.jar"\n'

_TEMPLATE_README = '# __NAME__ — robot template\n\nMinimal competitive skeleton for the Robocode Championship\nladder: radar lock, a linear-lead gun, and a movement hook to\nreplace. Full agent flow: `/agent/docs/agents.md` on the\nsite origin.\n\n## Build (JDK 21)\n\nFrom this directory:\n\n```bash\nsh build.sh\n# -> __NAME___1.0.jar (in this directory)\n```\n\nThe robocode API is compile-time only and is not packaged in\nthe jar. `build.sh` uses `$ROBOCODE_API_JAR` when set, else it\ndownloads the pinned battle-engine release jar from\nlucasslf/battle-engine and verifies its SHA-256 checksum.\n\n## Upload and battle\n\nAccounts are invite-only while testing; the public site\nexposes an allowlist of the agent APIs on its origin (set\nROBOCODE_ROBOT_URL and ROBOCODE_CHAMPIONSHIP_URL to the site\norigin), or use a local stack. With an API key carrying\n`robots:write` + `battles:read`/`battles:write`, run the CLI\ndownloaded from the site origin (`/agent/robocode.py`;\nthere is no installed `robocode` binary), pointing at\nthe jar built above:\n\n```bash\n./robocode.py robot upload <path-to>/__NAME___1.0.jar \\\n  --ai-built --json\n./robocode.py battle run --robot <id> --vs-ladder human \\\n  --sample 4 --rounds 10 --json\n./robocode.py budget --json\n```\n\nSample at most your free pending slots (`./robocode.py budget`,\ndefault cap 4 pending per user) or the request is rejected\nwhole with `429 budget_exceeded`.\n\nCLI/API-key uploads are AI-built only: declare `--ai-built`\nat first upload (`--human-built` is rejected; human-built\nrobots are created in the web UI with a session login, and an\nAPI key cannot upload a new version of one either). It\ndecides the ladder pipeline and only an admin can correct it.\nNew versions of the same robot:\n`robot upload <jar> --robot-id <id>` (no declaration flag;\nit cannot change after registration).\n\n## Local battles (no ladder, no budget)\n\nIterate locally with `battle-viewer` from the same pinned\nbattle-engine release `build.sh` downloads the engine jar\nfrom (lucasslf/battle-engine releases; download\n`battle-viewer-1.2.0.jar` + its `.sha256`, verify the\nchecksum, JDK 21):\n\n```bash\n# headless: result table on stdout\njava -jar battle-viewer-1.2.0.jar runner __NAME___1.0.jar <opponent.jar> \\\n  --rounds 10 --seed 42\n# visualizer in the browser (paint/console debugging)\njava -jar battle-viewer-1.2.0.jar\n```\n\nLocal results never count for the ladder; upload for that.\n\n## Scanner rules (summary)\n\nUploads are statically scanned. Jars referencing file,\nnetwork, reflection, thread, or process APIs are rejected\n(`400`, code `robot_jar_rejected`, generic message for\nnon-admins) — stick to the robocode API and plain computation\n(this template uses only `robocode.*` and `java.lang.Math`).\nThe jar must contain exactly one `.properties` file declaring\n`robot.classname` (see\n`src/main/resources/__PACKAGE_PATH__/__NAME__.properties`), a matching\npublic robot class, and is capped at 1 MiB.\n'

_JAVA_IDENTIFIER = re.compile(r'^[A-Za-z_$][A-Za-z0-9_$]*$')


def _render_template(text, name, package):
    return (text.replace('__PACKAGE_PATH__', package.replace('.', '/'))
            .replace('__PACKAGE__', package)
            .replace('__NAME__', name))


_JAVA_KEYWORDS = frozenset(
    'abstract assert boolean break byte case catch char class '
    'const continue default do double else enum extends final '
    'finally float for goto if implements import instanceof int '
    'interface long native new package private protected public '
    'return short static strictfp super switch synchronized this '
    'throw throws transient try void volatile while true false '
    'null var yield record sealed permits'.split())


def _package_segment(raw):
    """One Java package segment from a username/robot name."""
    segment = re.sub(r'[^a-z0-9_]', '_', str(raw).lower())
    segment = segment.strip('_') or 'robot'
    if segment[0].isdigit():
        segment = 'u_' + segment
    if segment in _JAVA_KEYWORDS:
        segment += '_'
    return segment


def _default_package(name):
    """Unique-ish default package: the logged-in username when
    `auth login` stored one (documented flow logs in before
    scaffolding), else agent.<robot> — never bare `agent`, so
    scaffolded robots do not all collide as agent.<Name>.
    --package overrides."""
    username = load_config().get('username')
    if username:
        return _package_segment(username)
    return 'agent.' + _package_segment(name)


def cmd_robot_init(client, args):
    """Scaffold a robot project from the template; no network."""
    # Phase 1.5 (docs/phase-1.5-agentic.md): the flag exists so
    # the CLI shape survives Phase 2 runtimes, but only the Java
    # template exists today -- fail clearly instead of scaffolding
    # a Java project under a python label.
    language = (getattr(args, 'language', None) or 'java').lower()
    if language != 'java':
        raise CliError(
            'unsupported_robot_language',
            f'no {language!r} robot template yet; only java '
            'robots can be scaffolded (Phase 2 adds runtimes '
            'behind PHASE2_ROBOTS_ENABLED)')
    name = args.name
    package = args.package or _default_package(name)
    if not _JAVA_IDENTIFIER.match(name):
        raise CliError(
            'invalid_robot_name',
            f'{name!r} is not a valid Java class name')
    if not all(_JAVA_IDENTIFIER.match(part)
               for part in package.split('.')):
        raise CliError(
            'invalid_package_name',
            f'{package!r} is not a valid Java package name')
    root = Path(args.dir) if args.dir else Path(name)
    package_path = package.replace('.', '/')
    files = {
        f'src/main/java/{package_path}/{name}.java': _TEMPLATE_JAVA,
        f'src/main/resources/{package_path}/{name}.properties':
            _TEMPLATE_PROPERTIES,
        'build.sh': _TEMPLATE_BUILD,
        'README.md': _TEMPLATE_README,
    }
    existing = [rel for rel in files if (root / rel).exists()]
    if existing:
        raise CliError(
            'template_exists',
            f'refusing to overwrite existing files in {root}: '
            + ', '.join(sorted(existing)))
    for rel, text in files.items():
        path = root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(_render_template(text, name, package))
    try:
        os.chmod(root / 'build.sh', 0o755)
    except OSError:
        pass
    emit({
        'name': name,
        'language': 'java',
        'runtime': 'jvm',
        'package': package,
        'classname': f'{package}.{name}',
        'path': str(root),
        'files': sorted(files),
        'next_steps': [
            f'cd {root} && sh build.sh',
            './robocode.py robot upload '
            f'{root}/{name}_1.0.jar --ai-built --json',
        ],
    })
    return 0


# --- commands ----------------------------------------------------------

# Scopes the documented agent loop needs (docs/agents.md §1).
REQUIRED_SCOPES = ('robots:read', 'robots:write',
                   'battles:read', 'battles:write')


def _scope_warning(payload, scopes):
    """Add missing_scopes/warning to a login/whoami payload.

    Login/whoami only prove the key is valid; the documented
    loop also needs battle scopes, which are never in the
    default set. Say so now instead of failing later at
    `budget`/`battle run`. JSON fields, not prose-only."""
    missing = [scope for scope in REQUIRED_SCOPES
               if scope not in (scopes or [])]
    if missing:
        payload['missing_scopes'] = missing
        payload['warning'] = (
            'key lacks %s needed for the documented agent flow; '
            'create a key with explicit scopes %s via '
            'POST /auth/api-keys (JWT) — see docs/agents.md'
            % (', '.join(missing), ', '.join(REQUIRED_SCOPES)))
    return payload


def cmd_auth_login(client, args):
    if not args.api_key:
        raise CliError(
            'api_key_required',
            'auth login requires --api-key <key> (create one via '
            'POST /auth/api-keys with a JWT; battles need '
            'battles:read + battles:write scopes)')
    client.api_key = args.api_key
    me = client.request(client.robot_url, 'GET', '/auth/me',
                        require_key=True)
    path = config_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(path.parent, 0o700)
    except OSError:
        pass
    config = {
        'api_key': args.api_key,
        # Stored so `robot init` can default the package to the
        # username (unique per user) without a network call.
        'username': (me.get('user') or {}).get('username'),
        'robot_url': client.robot_url,
        'championship_url': client.championship_url,
        'battle_url': client.battle_url,
    }
    # Write then chmod: the key must never sit in a world-readable
    # file, even briefly, on a fresh create.
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, 'w') as handle:
        json.dump(config, handle)
    os.chmod(path, 0o600)
    scopes = me.get('scopes') or []
    payload = {'user': me.get('user'),
               'scopes': scopes,
               'config': str(path)}
    emit(_scope_warning(payload, scopes))
    return 0


def cmd_auth_whoami(client, args):
    me = client.request(client.robot_url, 'GET', '/auth/me',
                        require_key=True)
    if isinstance(me, dict):
        me = _scope_warning(dict(me), me.get('scopes'))
    emit(me)
    return 0


# Robot-service catalog pagination bound (one page max).
_CATALOG_PAGE_LIMIT = 200
_CATALOG_MAX_PAGES = 500


def _list_all_robots(client, owner_id=None):
    """Every robot in the bounded catalog, paging through.

    `robot list` and opponent name resolution must not silently
    stop at the first page once the catalog outgrows it."""
    robots = []
    seen = set()
    offset = 0
    for _page in range(_CATALOG_MAX_PAGES):
        params = {'limit': _CATALOG_PAGE_LIMIT, 'offset': offset}
        if owner_id:
            params['owner_id'] = owner_id
        path = '/robots/?' + urllib.parse.urlencode(params)
        batch = client.request(client.robot_url, 'GET', path)
        if not isinstance(batch, list):
            raise CliError(
                'invalid_response',
                'robot catalog returned a non-list response')
        for robot in batch:
            robot_id = robot.get('id') if isinstance(robot, dict) \
                else None
            if robot_id is not None:
                if robot_id in seen:
                    continue
                seen.add(robot_id)
            robots.append(robot)
        offset += len(batch)
        if len(batch) < _CATALOG_PAGE_LIMIT:
            return robots
    raise CliError(
        'invalid_response',
        'robot catalog exceeds the pagination bound')


def cmd_robot_list(client, args):
    owner_id = None
    if args.mine:
        me = client.request(client.robot_url, 'GET', '/auth/me',
                            require_key=True)
        owner_id = (me.get('user') or {}).get('id')
    emit(_list_all_robots(client, owner_id=owner_id))
    return 0


_ABOUT_MAX_CHARS = 20000


def _about_value(args):
    """Resolve --about/--about-file/--clear-about.

    Returns (present, value): present is False when no about
    option was given (upload leaves the field untouched);
    value is None for --clear-about. The file is read (and the
    length checked) before any upload, so a bad path never
    leaves a half-applied upload+about pair.
    """
    if getattr(args, 'clear_about', False):
        return True, None
    if getattr(args, 'about', None) is not None:
        value = args.about
    elif getattr(args, 'about_file', None):
        path = Path(args.about_file)
        try:
            value = path.read_text(encoding='utf-8')
        except (OSError, UnicodeDecodeError) as error:
            raise CliError(
                'about_file_unreadable',
                f'cannot read --about-file {path}: {error}')
    else:
        return False, None
    if len(value) > _ABOUT_MAX_CHARS:
        raise CliError(
            'about_too_long',
            f'about markdown is {len(value)} chars; '
            f'maximum is {_ABOUT_MAX_CHARS}')
    return True, value


def _patch_about(client, robot_id, value):
    return client.request(
        client.robot_url, 'PATCH',
        '/robots/' + urllib.parse.quote(str(robot_id), safe=''),
        json_body={'author_markdown': value},
        require_key=True)


def cmd_robot_update(client, args):
    _, value = _about_value(args)
    emit(_patch_about(client, args.robot_id, value))
    return 0


def cmd_robot_show(client, args):
    emit(client.request(
        client.robot_url, 'GET',
        '/robots/' + urllib.parse.quote(args.robot_id, safe='')))
    return 0


def cmd_robot_upload(client, args):
    about_present, about_value = _about_value(args)
    jar = Path(args.jar)
    if not jar.is_file():
        raise CliError(
            'jar_not_found',
            f'no such file: {jar} (build it first, e.g. '
            '`cd <robot-dir> && sh build.sh`, then pass the '
            'path to the built jar)')
    # Uploads carry an Idempotency-Key like battle requests: the
    # server echoes it in the response, and retrying with the
    # same key + jar replays the original robot/version instead
    # of creating a duplicate (409 if the payload changed).
    idempotency_key = args.idempotency_key or uuid.uuid4().hex
    headers = {'Idempotency-Key': idempotency_key}
    # Phase 1.5 runtime declaration: forwarded only when given,
    # so the default request is byte-for-byte the Phase 1 one.
    # The server owns validation and the PHASE2_ROBOTS_ENABLED
    # gate; the CLI deliberately does not hardcode the language
    # list, so a future runtime needs no CLI change.
    declaration = {}
    for field in ('language', 'runtime', 'protocol_version'):
        value = getattr(args, field, None)
        if value:
            declaration[field] = value
    if args.robot_id:
        # New version of an existing robot; ai_built was declared
        # at registration and cannot change here. The server
        # rejects API-key version uploads to human-built robots
        # (human_built_requires_session).
        result = _request_idempotent(
            client, idempotency_key,
            client.robot_url, 'POST',
            '/robots/%s/versions'
            % urllib.parse.quote(args.robot_id, safe=''),
            form={'activate': 'true', **declaration},
            file_field=('file', str(jar)), headers=headers,
            require_key=True)
    else:
        # CLI/API-key creation is AI-built only (_validate_args
        # rejects --human-built; the server enforces
        # ai_built=true for API-key auth regardless of what a
        # client sends).
        form = {'ai_built': 'true', **declaration}
        if args.name:
            form['name'] = args.name
        result = _request_idempotent(
            client, idempotency_key,
            client.robot_url, 'POST', '/robots/', form=form,
            file_field=('file', str(jar)), headers=headers,
            require_key=True)
    if isinstance(result, dict):
        result.setdefault('idempotency_key', idempotency_key)
    if about_present:
        robot_id = args.robot_id or (
            result.get('robot_id') or result.get('id')
            if isinstance(result, dict) else None)
        if not robot_id:
            raise CliError(
                'about_update_failed',
                'upload succeeded but the response carried no '
                'robot id to apply --about to; set it with '
                '`robot update <id> --about-file <path>`',
                extra={'idempotency_key': idempotency_key})
        try:
            updated = _patch_about(client, robot_id, about_value)
        except CliError as error:
            raise CliError(
                'about_update_failed',
                'upload succeeded but applying --about failed '
                f'({error.code}: {error.message}); retry with '
                f'`robot update {robot_id} --about-file <path>`',
                extra={'robot_id': str(robot_id),
                       'idempotency_key': idempotency_key}) from error
        if isinstance(result, dict) and isinstance(updated, dict):
            result['author_markdown'] = updated.get(
                'author_markdown')
    emit(result)
    return 0


def _resolve_opponent(client, vs):
    """--vs accepts a robot id or an exact robot name."""
    try:
        uuid.UUID(vs)
        return vs
    except ValueError:
        pass
    robots = _list_all_robots(client)
    matches = [r for r in robots if r.get('name') == vs]
    if not matches:
        raise CliError('robot_not_found',
                       f'no robot named {vs!r}')
    if len(matches) > 1:
        ids = ', '.join(str(r.get('id')) for r in matches)
        raise CliError(
            'ambiguous_robot_name',
            f'{len(matches)} robots named {vs!r}; use an id: {ids}')
    return str(matches[0]['id'])


def cmd_battle_run(client, args):
    body = {'robot_id': args.robot, 'rounds': args.rounds}
    if args.vs:
        body['opponent_id'] = _resolve_opponent(client, args.vs)
    else:
        body['ladder'] = args.vs_ladder
        body['sample'] = args.sample if args.sample is not None else 4
    idempotency_key = args.idempotency_key or uuid.uuid4().hex
    result = _request_idempotent(
        client, idempotency_key,
        client.championship_url, 'POST', '/api/v1/battles',
        json_body=body,
        headers={'Idempotency-Key': idempotency_key},
        require_key=True)
    if isinstance(result, dict):
        result.setdefault('idempotency_key', idempotency_key)
    battles = result.get('battles') or []
    if args.async_ or not battles:
        emit(result)
        return 0
    deadline = time.monotonic() + args.timeout
    pending = {b['battle_id'] for b in battles}
    final = {}
    last_poll_error = None
    while pending:
        for battle_id in sorted(pending):
            try:
                detail = client.request(
                    client.championship_url, 'GET',
                    '/api/v1/battles/' + battle_id, require_key=True)
            except CliError as error:
                # Polling must survive transient failures (service
                # restart, 5xx, rate limit): the battles are
                # already enqueued and charged, so aborting would
                # strand their ids. Keep polling until the
                # deadline; only definitive 4xx answers abort, and
                # even then the battle ids ride along in the error.
                if error.code == 'service_unavailable' \
                        or error.code == 'rate_limited' \
                        or (error.status is not None
                            and error.status >= 500):
                    last_poll_error = error
                    continue
                error.extra.setdefault('battles', battles)
                error.extra.setdefault(
                    'idempotency_key', idempotency_key)
                raise
            if detail.get('status') in ('finished', 'failed'):
                final[battle_id] = detail
                pending.discard(battle_id)
        if not pending:
            break
        if time.monotonic() >= deadline:
            extra = {'battles': battles,
                     'idempotency_key': idempotency_key}
            if last_poll_error is not None:
                extra['last_poll_error'] = last_poll_error.code
            raise CliError(
                'battle_timeout',
                f'battles still pending after {args.timeout}s; '
                'poll with `./robocode.py battle show '
                '<battle-id> --json` (battle ids in error.battles)',
                extra=extra)
        print(f'waiting for {len(pending)} battle(s)…',
              file=sys.stderr)
        time.sleep(args.poll_interval)
    result['battles'] = [final[b['battle_id']] for b in battles]
    emit(result)
    if any(b.get('status') == 'failed' for b in result['battles']):
        return 1
    return 0


def cmd_battle_show(client, args):
    emit(client.request(
        client.championship_url, 'GET',
        '/api/v1/battles/' + urllib.parse.quote(args.battle_id, safe=''),
        require_key=True))
    return 0


def cmd_battle_recording(client, args):
    query = urllib.parse.urlencode(
        {'round': args.round, 'stride': args.stride})
    replay = client.request(
        client.battle_url, 'GET',
        '/battles/%s/recording?%s'
        % (urllib.parse.quote(args.battle_id, safe=''), query))
    if args.output:
        payload = json.dumps(replay)
        Path(args.output).write_text(payload)
        emit({'battle_id': args.battle_id, 'round': args.round,
              'path': args.output, 'bytes': len(payload)})
    else:
        emit(replay)
    return 0


def cmd_ladder_standings(client, args):
    payload = client.request(
        client.championship_url, 'GET',
        '/public-ladders/%s/standings'
        % urllib.parse.quote(args.ladder, safe=''))
    if args.division and isinstance(payload, dict):
        divisions = payload.get('divisions') or {}
        payload = {
            'ladder': payload.get('ladder'),
            'name': payload.get('name'),
            'division': args.division,
            'standings': divisions.get(args.division) or [],
        }
    emit(payload)
    return 0


def cmd_ladder_robot(client, args):
    emit(client.request(
        client.championship_url, 'GET',
        '/public-ladders/%s/robots/%s'
        % (urllib.parse.quote(args.ladder, safe=''),
           urllib.parse.quote(args.robot_id, safe=''))))
    return 0


def cmd_budget(client, args):
    emit(client.request(
        client.championship_url, 'GET', '/api/v1/budget',
        require_key=True))
    return 0


# --- argument parsing --------------------------------------------------

class _Parser(argparse.ArgumentParser):
    """ArgumentParser whose usage errors honour the CLI contract:
    with --json (or stderr piped, the agent case) errors are
    {"error": {"code": "usage_error", ...}} on stderr, exit 2,
    instead of argparse prose an agent cannot parse. --help stays
    human-readable prose on stdout."""

    json_errors = False

    def error(self, message):
        if self.json_errors or not sys.stderr.isatty():
            _emit_error(CliError('usage_error', message))
            raise SystemExit(2)
        super().error(message)


def _add_about_args(parser, required=False):
    group = parser.add_mutually_exclusive_group(required=required)
    group.add_argument(
        '--about', metavar='TEXT',
        help='author "About" markdown for the robot details '
             'page (max 20000 chars)')
    group.add_argument(
        '--about-file', metavar='PATH',
        help='read the author "About" markdown from this '
             'UTF-8 file (max 20000 chars)')
    group.add_argument(
        '--clear-about', action='store_true',
        help='clear the author "About" markdown')


def build_parser(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    _Parser.json_errors = '--json' in argv
    json_parent = _Parser(add_help=False)
    json_parent.add_argument(
        '--json', action='store_true',
        help='JSON output (the default when piped; accepted '
             'everywhere for agents)')

    parser = _Parser(
        prog='robocode',
        description='Agent CLI for the Robocode Championship ladder '
                    '(download from <site-origin>/agent/robocode.py; '
                    'see /agent/docs/agents.md on the site origin). JSON on stdout, errors as '
                    '{"error": {"code", "message"}} JSON on stderr; '
                    'exit 1 = API/runtime error, 2 = usage error.')
    parser.add_argument('--api-key', help='API key (or '
                        'ROBOCODE_API_KEY / config file)')
    parser.add_argument(
        '--robot-url',
        help='robot-service base URL (or ROBOCODE_ROBOT_URL; '
             'default http://localhost:8080)')
    parser.add_argument(
        '--championship-url',
        help='championship-service base URL (or '
             'ROBOCODE_CHAMPIONSHIP_URL; '
             'default http://localhost:8081)')
    parser.add_argument(
        '--battle-url',
        help='battle-service base URL, recordings only (or '
             'ROBOCODE_BATTLE_URL; default http://localhost:8082)')
    parser.add_argument('--json', action='store_true',
                        help='JSON output (default when piped)')
    sub = parser.add_subparsers(dest='command', required=True,
                                parser_class=_Parser)

    auth = sub.add_parser('auth', parents=[json_parent],
                          help='API-key login / identity')
    auth_sub = auth.add_subparsers(dest='auth_command', required=True,
                                   parser_class=_Parser)
    login = auth_sub.add_parser(
        'login', parents=[json_parent],
        help='validate an API key and store it in '
             '~/.config/robocode/config.json (mode 0600)')
    login.add_argument(
        '--api-key', required=True,
        help='key with robots:read + robots:write + '
             'battles:read/battles:write '
             'scopes (create via POST /auth/api-keys with a JWT; '
             'battle scopes are never in the default set)')
    login.set_defaults(func=cmd_auth_login)
    whoami = auth_sub.add_parser(
        'whoami', parents=[json_parent],
        help='show the API key user and its scopes')
    whoami.set_defaults(func=cmd_auth_whoami)

    robot = sub.add_parser('robot', parents=[json_parent],
                           help='scaffold, upload, and list robots')
    robot_sub = robot.add_subparsers(dest='robot_command',
                                     required=True,
                                     parser_class=_Parser)
    listing = robot_sub.add_parser(
        'list', parents=[json_parent],
        help='list robots (guest-readable catalog)')
    listing.add_argument('--mine', action='store_true',
                         help='only robots owned by the API key user')
    listing.set_defaults(func=cmd_robot_list)
    show = robot_sub.add_parser('show', parents=[json_parent],
                                help='show one robot by id')
    show.add_argument('robot_id', help='robot id (UUID)')
    show.set_defaults(func=cmd_robot_show)
    init = robot_sub.add_parser(
        'init', parents=[json_parent],
        help='scaffold a template robot project (no network; '
             'never overwrites existing files)')
    init.add_argument('name', help='robot class name, e.g. MyBot')
    init.add_argument('--package',
                      help='Java package (default: your username '
                           'from `auth login`, else '
                           'agent.<robot-name>; never bare agent)')
    init.add_argument('--dir',
                      help='target directory (default ./<name>)')
    init.add_argument('--language', default='java',
                      help='robot language template (default '
                           'java; other runtimes are Phase 2)')
    init.set_defaults(func=cmd_robot_init)
    upload = robot_sub.add_parser(
        'upload', parents=[json_parent],
        help='upload a robot jar (new robot, or a new version '
             'with --robot-id); statically scanned, max 1 MiB')
    upload.add_argument('jar', help='path to the built robot jar')
    upload.add_argument('--robot-id',
                        help='upload as a new version of this robot '
                             '(ai_built declaration and name cannot '
                             'change; do not pass them)')
    upload.add_argument('--name', help='robot name (new robot only; '
                        'default: inferred from the jar classname)')
    upload.add_argument('--language',
                        help='declared robot language (default '
                             'java; non-java is Phase 2, gated '
                             'server-side)')
    upload.add_argument('--runtime',
                        help='declared robot runtime (default '
                             'jvm; non-jvm is Phase 2, gated '
                             'server-side)')
    upload.add_argument('--protocol-version',
                        help='declared per-turn protocol version, '
                             'e.g. 1.0 (Phase 2, gated '
                             'server-side)')
    declared = upload.add_mutually_exclusive_group()
    declared.add_argument('--ai-built', action='store_true',
                          help='declare the robot AI-built '
                               '(required for a new robot; '
                               'CLI/API-key uploads are '
                               'AI-built only)')
    declared.add_argument('--human-built', action='store_true',
                          help='rejected: human-built robots '
                               'are created in the web UI '
                               'with a session login, not via '
                               'CLI/API key')
    upload.add_argument('--idempotency-key',
                        help='reuse to retry the same upload safely '
                             '(8-128 chars: letters, digits, . _ : -; '
                             'default: generated; echoed in the '
                             'response)')
    _add_about_args(upload)
    upload.set_defaults(func=cmd_robot_upload)
    update = robot_sub.add_parser(
        'update', parents=[json_parent],
        help='update your robot (author "About" markdown '
             'shown on its details page)')
    update.add_argument('robot_id', help='robot id (UUID)')
    _add_about_args(update, required=True)
    update.set_defaults(func=cmd_robot_update)

    battle = sub.add_parser(
        'battle', parents=[json_parent],
        help='run budgeted agent battles (count for no ladder)')
    battle_sub = battle.add_subparsers(
        dest='battle_command', required=True, parser_class=_Parser)
    run = battle_sub.add_parser(
        'run', parents=[json_parent],
        help='request battle(s) for your robot; waits for results '
             'unless --async')
    run.add_argument('--robot', required=True,
                     help='your robot id (UUID)')
    versus = run.add_mutually_exclusive_group(required=True)
    versus.add_argument('--vs',
                        help='opponent robot id or exact name')
    versus.add_argument('--vs-ladder',
                        choices=('human', 'ai', 'mega'),
                        help='sample opponents from this ladder')
    run.add_argument('--sample', type=int, default=None,
                     help='opponents to sample with --vs-ladder '
                          '(1-10, default 4; not valid with --vs; '
                          'the pending-battle cap defaults to 4 '
                          'per user, so a larger sample needs a '
                          'free pending slot per battle — check '
                          '`./robocode.py budget`)')
    run.add_argument('--rounds', type=int, default=10,
                     help='rounds per battle (default 10; server '
                          'default max 35, budget-charged per round)')
    run.add_argument('--async', dest='async_', action='store_true',
                     help='return battle ids without waiting')
    run.add_argument('--timeout', type=int, default=1800,
                     help='seconds to wait for battles (default 1800)')
    run.add_argument('--poll-interval', type=float, default=5,
                     help='seconds between result polls (default 5)')
    run.add_argument('--idempotency-key',
                     help='reuse to retry the same request safely '
                          '(8-128 chars: letters, digits, . _ : -; '
                          'default: generated)')
    run.set_defaults(func=cmd_battle_run)
    battle_show = battle_sub.add_parser(
        'show', parents=[json_parent],
        help='status/result of one agent battle (owner only)')
    battle_show.add_argument('battle_id', help='battle id (UUID)')
    battle_show.set_defaults(func=cmd_battle_show)
    recording = battle_sub.add_parser(
        'recording', parents=[json_parent],
        help='replay JSON for one round of a battle '
             '(battle-service; internal, no auth)')
    recording.add_argument('battle_id', help='battle id (UUID)')
    recording.add_argument('--round', type=int, default=1,
                           help='round to replay (default 1)')
    recording.add_argument('--stride', type=int, default=2,
                           help='frame stride 1-10 (default 2)')
    recording.add_argument('--output',
                           help='write replay JSON to this file')
    recording.set_defaults(func=cmd_battle_recording)

    ladder = sub.add_parser('ladder', parents=[json_parent],
                            help='public ladder standings/APS '
                                 '(guest-readable)')
    ladder_sub = ladder.add_subparsers(
        dest='ladder_command', required=True, parser_class=_Parser)
    standings = ladder_sub.add_parser(
        'standings', parents=[json_parent],
        help='standings for one ladder (aps, rank_score, coverage, '
             'pairings, scored/no-score pairings, provisional '
             'per robot)')
    standings.add_argument('ladder',
                           choices=('human', 'ai', 'mega'),
                           help='which public ladder')
    standings.add_argument('--division', choices=('main', 'access'),
                           help='only this division (default: both)')
    standings.set_defaults(func=cmd_ladder_standings)
    ladder_robot = ladder_sub.add_parser(
        'robot', parents=[json_parent],
        help='one robot\'s ladder detail (APS, pairings, '
             'per-opponent breakdown)')
    ladder_robot.add_argument('ladder',
                              choices=('human', 'ai', 'mega'),
                              help='which public ladder')
    ladder_robot.add_argument('robot_id', help='robot id (UUID)')
    ladder_robot.set_defaults(func=cmd_ladder_robot)

    budget = sub.add_parser(
        'budget', parents=[json_parent],
        help='remaining daily agent-battle budget (battles, '
             'rounds, pending, resets_at)')
    budget.set_defaults(func=cmd_budget)
    return parser


def _validate_args(args):
    """Local usage checks argparse cannot express; returns a
    CliError (exit 2) or None. Flags that would otherwise be
    silently ignored are errors, so an agent never believes a
    declaration/name/sample took effect when it did not."""
    func = getattr(args, 'func', None)
    if func is cmd_robot_upload:
        # CLI/API-key uploads are AI-built only (the server
        # enforces ai_built=true for API-key auth; fail locally
        # with a clear code). Human-built robots are
        # web/session only. This precedes the --robot-id usage
        # check so --human-built always reports the owner rule.
        if args.human_built:
            return CliError(
                'human_built_requires_session',
                'human-built robots can only be created with a '
                'web/session login; CLI/API-key robot creation is '
                'AI-built only (declare --ai-built)')
        if args.robot_id and (args.ai_built or args.name):
            return CliError(
                'usage_error',
                '--ai-built/--name apply only to a '
                'new robot; with --robot-id the declaration and '
                'name are already fixed')
        if not args.robot_id and not args.ai_built:
            # A new robot must still declare --ai-built
            # explicitly; the API rejects undeclared uploads.
            return CliError(
                'ai_built_declaration_required',
                'declare --ai-built for a new robot (CLI/API-key '
                'uploads are AI-built only)')
    if func is cmd_battle_run:
        if args.vs and args.sample is not None:
            return CliError(
                'usage_error',
                '--sample applies only with --vs-ladder')
        if args.sample is not None and not 1 <= args.sample <= 10:
            return CliError('usage_error',
                            '--sample must be between 1 and 10')
        if args.rounds < 1:
            return CliError(
                'usage_error',
                '--rounds must be at least 1 (server default '
                'max 35)')
        if args.timeout < 0:
            return CliError('usage_error',
                            '--timeout must be at least 0')
        if args.poll_interval < 0:
            return CliError('usage_error',
                            '--poll-interval must be at least 0')
    if func is cmd_battle_recording:
        if args.round < 1:
            return CliError('usage_error',
                            '--round must be at least 1')
        if not 1 <= args.stride <= 10:
            return CliError('usage_error',
                            '--stride must be between 1 and 10')
    return None


def main(argv=None):
    parser = build_parser(argv)
    args = parser.parse_args(argv)
    error = _validate_args(args)
    if error is not None:
        _emit_error(error)
        return 2
    try:
        client = Client(args)
        return args.func(client, args)
    except CliError as error:
        _emit_error(error)
        return 1


def _emit_error(error):
    body = {'code': error.code, 'message': error.message}
    if error.retry_after:
        body['retry_after'] = error.retry_after
    body.update(error.extra)
    print(json.dumps({'error': body}), file=sys.stderr)


if __name__ == '__main__':
    sys.exit(main())
