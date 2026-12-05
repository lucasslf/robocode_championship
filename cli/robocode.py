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
battle :8082). The public site does not expose the backend APIs
yet; point the URLs at a deployment that does.
"""

import argparse
import json
import mimetypes
import os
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
    def __init__(self, code, message, retry_after=None, extra=None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.retry_after = retry_after
        self.extra = extra or {}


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
                'no API key: run `robocode auth login --api-key <key>` '
                'or set ROBOCODE_API_KEY')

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
        except (urllib.error.URLError, TimeoutError) as error:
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
            message = detail
            code = body.get('code') or code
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
    return CliError(code, message, retry_after=retry_after)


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


# --- commands ----------------------------------------------------------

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
    emit({'user': me.get('user'),
          'api_key_scopes': me.get('api_key_scopes'),
          'config': str(path)})
    return 0


def cmd_auth_whoami(client, args):
    emit(client.request(client.robot_url, 'GET', '/auth/me',
                        require_key=True))
    return 0


def cmd_robot_list(client, args):
    path = '/robots/'
    if args.mine:
        me = client.request(client.robot_url, 'GET', '/auth/me',
                            require_key=True)
        owner_id = (me.get('user') or {}).get('id')
        path += '?' + urllib.parse.urlencode({'owner_id': owner_id})
    emit(client.request(client.robot_url, 'GET', path))
    return 0


def cmd_robot_show(client, args):
    emit(client.request(
        client.robot_url, 'GET',
        '/robots/' + urllib.parse.quote(args.robot_id, safe='')))
    return 0


def cmd_robot_upload(client, args):
    jar = Path(args.jar)
    if not jar.is_file():
        raise CliError('jar_not_found', f'no such file: {jar}')
    if args.robot_id:
        # New version of an existing robot; ai_built was declared
        # at registration and cannot change here.
        emit(client.request(
            client.robot_url, 'POST',
            '/robots/%s/versions'
            % urllib.parse.quote(args.robot_id, safe=''),
            form={'activate': 'true'},
            file_field=('file', str(jar)),
            require_key=True))
        return 0
    form = {'ai_built': 'true' if args.ai_built else 'false'}
    if args.name:
        form['name'] = args.name
    emit(client.request(
        client.robot_url, 'POST', '/robots/', form=form,
        file_field=('file', str(jar)), require_key=True))
    return 0


def _resolve_opponent(client, vs):
    """--vs accepts a robot id or an exact robot name."""
    try:
        uuid.UUID(vs)
        return vs
    except ValueError:
        pass
    robots = client.request(client.robot_url, 'GET', '/robots/')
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
        body['sample'] = args.sample
    idempotency_key = args.idempotency_key or uuid.uuid4().hex
    result = client.request(
        client.championship_url, 'POST', '/api/v1/battles',
        json_body=body,
        headers={'Idempotency-Key': idempotency_key},
        require_key=True)
    battles = result.get('battles') or []
    if args.async_ or not battles:
        emit(result)
        return 0
    deadline = time.monotonic() + args.timeout
    pending = {b['battle_id'] for b in battles}
    final = {}
    while pending:
        for battle_id in sorted(pending):
            detail = client.request(
                client.championship_url, 'GET',
                '/api/v1/battles/' + battle_id, require_key=True)
            if detail.get('status') in ('finished', 'failed'):
                final[battle_id] = detail
                pending.discard(battle_id)
        if not pending:
            break
        if time.monotonic() >= deadline:
            raise CliError(
                'battle_timeout',
                f'battles still pending after {args.timeout}s; '
                'poll with `robocode battle show <battle-id>`',
                extra={'battles': battles})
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

def build_parser():
    json_parent = argparse.ArgumentParser(add_help=False)
    json_parent.add_argument(
        '--json', action='store_true',
        help='JSON output (the default when piped; accepted '
             'everywhere for agents)')

    parser = argparse.ArgumentParser(
        prog='robocode',
        description='Agent CLI for the Robocode Championship ladder. '
                    'JSON on stdout, errors as JSON on stderr.')
    parser.add_argument('--api-key', help='API key (or '
                        'ROBOCODE_API_KEY / config file)')
    parser.add_argument('--robot-url', help='robot-service base URL')
    parser.add_argument('--championship-url',
                        help='championship-service base URL')
    parser.add_argument('--battle-url', help='battle-service base URL')
    parser.add_argument('--json', action='store_true',
                        help='JSON output (default when piped)')
    sub = parser.add_subparsers(dest='command', required=True)

    auth = sub.add_parser('auth', parents=[json_parent])
    auth_sub = auth.add_subparsers(dest='auth_command', required=True)
    login = auth_sub.add_parser('login', parents=[json_parent])
    login.add_argument('--api-key', required=True)
    login.set_defaults(func=cmd_auth_login)
    whoami = auth_sub.add_parser('whoami', parents=[json_parent])
    whoami.set_defaults(func=cmd_auth_whoami)

    robot = sub.add_parser('robot', parents=[json_parent])
    robot_sub = robot.add_subparsers(dest='robot_command', required=True)
    listing = robot_sub.add_parser('list', parents=[json_parent])
    listing.add_argument('--mine', action='store_true',
                         help='only robots owned by the API key user')
    listing.set_defaults(func=cmd_robot_list)
    show = robot_sub.add_parser('show', parents=[json_parent])
    show.add_argument('robot_id')
    show.set_defaults(func=cmd_robot_show)
    upload = robot_sub.add_parser('upload', parents=[json_parent])
    upload.add_argument('jar')
    upload.add_argument('--robot-id',
                        help='upload as a new version of this robot')
    upload.add_argument('--name', help='robot name (new robot; '
                        'default: inferred from the jar)')
    declared = upload.add_mutually_exclusive_group()
    declared.add_argument('--ai-built', action='store_true',
                          help='declare the robot AI-built '
                               '(required for a new robot)')
    declared.add_argument('--human-built', action='store_true',
                          help='declare the robot human-built '
                               '(required for a new robot)')
    upload.set_defaults(func=cmd_robot_upload)

    battle = sub.add_parser('battle', parents=[json_parent])
    battle_sub = battle.add_subparsers(
        dest='battle_command', required=True)
    run = battle_sub.add_parser('run', parents=[json_parent])
    run.add_argument('--robot', required=True,
                     help='your robot id')
    versus = run.add_mutually_exclusive_group(required=True)
    versus.add_argument('--vs', help='opponent robot id or exact name')
    versus.add_argument('--vs-ladder',
                        choices=('human', 'ai', 'mega'),
                        help='sample opponents from this ladder')
    run.add_argument('--sample', type=int, default=10,
                     help='opponents to sample with --vs-ladder '
                          '(default 10, max 10)')
    run.add_argument('--rounds', type=int, default=10)
    run.add_argument('--async', dest='async_', action='store_true',
                     help='return battle ids without waiting')
    run.add_argument('--timeout', type=int, default=1800,
                     help='seconds to wait for battles (default 1800)')
    run.add_argument('--poll-interval', type=float, default=5)
    run.add_argument('--idempotency-key',
                     help='reuse to retry the same request safely')
    run.set_defaults(func=cmd_battle_run)
    battle_show = battle_sub.add_parser('show', parents=[json_parent])
    battle_show.add_argument('battle_id')
    battle_show.set_defaults(func=cmd_battle_show)
    recording = battle_sub.add_parser(
        'recording', parents=[json_parent])
    recording.add_argument('battle_id')
    recording.add_argument('--round', type=int, default=1)
    recording.add_argument('--stride', type=int, default=2)
    recording.add_argument('--output',
                           help='write replay JSON to this file')
    recording.set_defaults(func=cmd_battle_recording)

    ladder = sub.add_parser('ladder', parents=[json_parent])
    ladder_sub = ladder.add_subparsers(
        dest='ladder_command', required=True)
    standings = ladder_sub.add_parser(
        'standings', parents=[json_parent])
    standings.add_argument('ladder',
                           choices=('human', 'ai', 'mega'))
    standings.add_argument('--division', choices=('main', 'access'))
    standings.set_defaults(func=cmd_ladder_standings)
    ladder_robot = ladder_sub.add_parser('robot', parents=[json_parent])
    ladder_robot.add_argument('ladder',
                              choices=('human', 'ai', 'mega'))
    ladder_robot.add_argument('robot_id')
    ladder_robot.set_defaults(func=cmd_ladder_robot)

    budget = sub.add_parser('budget', parents=[json_parent])
    budget.set_defaults(func=cmd_budget)
    return parser


def main(argv=None):
    parser = build_parser()
    args = parser.parse_args(argv)
    # New-robot upload must declare ai_built explicitly (the API
    # rejects undeclared uploads; fail locally with a clear code).
    if getattr(args, 'func', None) is cmd_robot_upload \
            and not args.robot_id \
            and not (args.ai_built or args.human_built):
        error = CliError(
            'ai_built_declaration_required',
            'declare --ai-built or --human-built for a new robot')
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
