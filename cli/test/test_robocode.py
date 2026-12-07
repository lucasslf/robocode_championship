"""CLI tests against fake HTTP services (no live stack needed)."""
import importlib.util
import json
import os
import stat
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import uuid4

import pytest

_CLI_PATH = Path(__file__).resolve().parents[1] / 'robocode.py'
_spec = importlib.util.spec_from_file_location('robocode_cli', _CLI_PATH)
cli = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(cli)

ROBOT_ID = str(uuid4())
OPPONENT_ID = str(uuid4())
BATTLE_ID = str(uuid4())
USER_ID = str(uuid4())


class FakeServices:
    """One HTTP server standing in for all three backend services."""

    def __init__(self):
        self.requests = []
        self.battle_status = 'finished'
        # Failure injection: drop the connection (ambiguous
        # timeout) on the next N matching requests, or answer
        # battle polls with 503 N times before succeeding.
        self.drop_uploads = 0
        self.drop_battle_posts = 0
        self.poll_503s = 0
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def _reply(self, status, payload):
                body = json.dumps(payload).encode()
                self.send_response(status)
                self.send_header('Content-Type', 'application/json')
                self.end_headers()
                self.wfile.write(body)

            def _handle(self, method):
                length = int(self.headers.get('Content-Length') or 0)
                raw = self.rfile.read(length) if length else b''
                outer.requests.append({
                    'method': method,
                    'path': self.path,
                    'headers': dict(self.headers),
                    'body': raw,
                })
                path = self.path.split('?')[0]
                if path == '/robots/' and method == 'POST' \
                        and outer.drop_uploads:
                    outer.drop_uploads -= 1
                    self.close_connection = True
                    self.connection.close()
                    return
                if path == '/api/v1/battles' and method == 'POST' \
                        and outer.drop_battle_posts:
                    outer.drop_battle_posts -= 1
                    self.close_connection = True
                    self.connection.close()
                    return
                if path == '/auth/me':
                    if self.headers.get('X-Api-Key') != 'good-key':
                        return self._reply(401, {
                            'error': 'authentication required',
                            'code': 'unauthorized'})
                    return self._reply(200, {
                        'user': {'id': USER_ID, 'username': 'agent',
                                 'role': 'player'},
                        'auth_method': 'api_key',
                        'scopes': ['battles:read',
                                           'battles:write']})
                if path == '/robots/' and method == 'GET':
                    return self._reply(200, [
                        {'id': ROBOT_ID, 'name': 'Mine'},
                        {'id': OPPONENT_ID, 'name': 'Opponent'}])
                if path == '/robots/' and method == 'POST':
                    return self._reply(201, {'id': ROBOT_ID,
                                             'name': 'Mine'})
                if path == f'/robots/{ROBOT_ID}' and method == 'PATCH':
                    payload = json.loads(raw or b'{}')
                    return self._reply(200, {
                        'id': ROBOT_ID,
                        'author_markdown':
                            payload.get('author_markdown')})
                if path == f'/robots/{ROBOT_ID}/versions':
                    return self._reply(201, {'id': str(uuid4())})
                if path == '/api/v1/battles' and method == 'POST':
                    return self._reply(201, {
                        'battles': [{'battle_id': BATTLE_ID,
                                     'status': 'pending'}],
                        'budget': {'rounds': {'used': 10}},
                        'idempotent_replay': False})
                if path == f'/api/v1/battles/{BATTLE_ID}':
                    if outer.poll_503s:
                        outer.poll_503s -= 1
                        return self._reply(503, {'error': {
                            'code': 'battle_queue_unavailable',
                            'message': 'restarting'}})
                    return self._reply(200, {
                        'battle_id': BATTLE_ID,
                        'status': outer.battle_status,
                        'score': 600, 'opponent_score': 400})
                if path == '/api/v1/budget':
                    return self._reply(200, {
                        'battles': {'limit': 50, 'used': 1,
                                    'remaining': 49}})
                if path == '/public-ladders/human/standings':
                    return self._reply(200, {
                        'ladder': 'human', 'name': 'Human ladder',
                        'divisions': {
                            'main': [{'robot_id': ROBOT_ID}],
                            'access': []}})
                if path == f'/battles/{BATTLE_ID}/recording':
                    return self._reply(200, {
                        'battle_id': BATTLE_ID, 'frames': []})
                if path == '/api/v1/battles' and method == 'GET':
                    return self._reply(405, {'error': 'nope'})
                return self._reply(404, {
                    'error': {'code': 'not_found',
                              'message': 'missing'}})

            def do_GET(self):
                self._handle('GET')

            def do_POST(self):
                self._handle('POST')

            def do_PATCH(self):
                self._handle('PATCH')

        self.server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.thread = threading.Thread(
            target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.url = f'http://127.0.0.1:{self.server.server_port}'

    def stop(self):
        self.server.shutdown()


@pytest.fixture()
def services(monkeypatch, tmp_path):
    fake = FakeServices()
    monkeypatch.setenv('ROBOCODE_CONFIG', str(tmp_path / 'config.json'))
    monkeypatch.setenv('ROBOCODE_ROBOT_URL', fake.url)
    monkeypatch.setenv('ROBOCODE_CHAMPIONSHIP_URL', fake.url)
    monkeypatch.setenv('ROBOCODE_BATTLE_URL', fake.url)
    monkeypatch.delenv('ROBOCODE_API_KEY', raising=False)
    yield fake
    fake.stop()


def run(capsys, *argv):
    code = cli.main(list(argv))
    captured = capsys.readouterr()
    return code, captured.out, captured.err


def test_auth_login_writes_0600_config(services, capsys, tmp_path):
    code, out, _ = run(capsys, 'auth', 'login', '--api-key', 'good-key',
                       '--json')
    assert code == 0
    body = json.loads(out)
    assert body['user']['username'] == 'agent'
    assert 'good-key' not in out
    config = tmp_path / 'config.json'
    assert stat.S_IMODE(os.stat(config).st_mode) == 0o600
    assert json.loads(config.read_text())['api_key'] == 'good-key'

    # Stored key is picked up by later commands.
    code, out, _ = run(capsys, 'budget', '--json')
    assert code == 0
    assert json.loads(out)['battles']['remaining'] == 49


def test_budget_without_key_is_json_error(services, capsys):
    code, out, err = run(capsys, 'budget')
    assert code == 1
    assert out == ''
    assert json.loads(err)['error']['code'] == 'api_key_required'


def test_battle_run_by_name_waits_and_sends_idempotency(
        services, capsys, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    code, out, err = run(
        capsys, 'battle', 'run', '--robot', ROBOT_ID,
        '--vs', 'Opponent', '--rounds', '10',
        '--poll-interval', '0', '--json')
    assert code == 0, err
    body = json.loads(out)
    assert body['battles'][0]['status'] == 'finished'
    assert body['battles'][0]['score'] == 600
    post = [r for r in services.requests
            if r['path'] == '/api/v1/battles'][0]
    assert post['headers'].get('Idempotency-Key')
    assert post['headers'].get('X-Api-Key') == 'good-key'
    sent = json.loads(post['body'])
    assert sent == {'robot_id': ROBOT_ID,
                    'opponent_id': OPPONENT_ID, 'rounds': 10}


def test_battle_run_async_and_ladder_sample(services, capsys,
                                           monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    code, out, err = run(
        capsys, 'battle', 'run', '--robot', ROBOT_ID,
        '--vs-ladder', 'ai', '--sample', '3', '--async', '--json')
    assert code == 0, err
    assert json.loads(out)['battles'][0]['status'] == 'pending'
    post = [r for r in services.requests
            if r['path'] == '/api/v1/battles'][0]
    assert json.loads(post['body'])['ladder'] == 'ai'


def test_battle_run_timeout(services, capsys, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    services.battle_status = 'pending'
    code, out, err = run(
        capsys, 'battle', 'run', '--robot', ROBOT_ID,
        '--vs', OPPONENT_ID, '--timeout', '0',
        '--poll-interval', '0')
    assert code == 1
    error = json.loads(err)['error']
    assert error['code'] == 'battle_timeout'
    assert error['battles'][0]['battle_id'] == BATTLE_ID


def test_robot_upload_requires_declaration(services, capsys, tmp_path,
                                           monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    jar = tmp_path / 'Mine.jar'
    jar.write_bytes(b'PK\x03\x04 fake jar')
    code, _, err = run(capsys, 'robot', 'upload', str(jar))
    assert code == 2
    assert json.loads(err)['error']['code'] == \
        'ai_built_declaration_required'

    # CLI/API-key creation is AI-built only: --human-built is
    # rejected locally (human robots are web/session only) and
    # no request is sent, for a new robot or a version upload.
    for extra in ([], ['--robot-id', ROBOT_ID]):
        code, _, err = run(
            capsys, 'robot', 'upload', str(jar), '--human-built',
            *extra, '--json')
        assert code == 2
        assert json.loads(err)['error']['code'] == \
            'human_built_requires_session'
    assert services.requests == []

    code, out, err = run(
        capsys, 'robot', 'upload', str(jar), '--ai-built', '--json')
    assert code == 0, err
    assert json.loads(out)['id'] == ROBOT_ID
    post = [r for r in services.requests
            if r['path'] == '/robots/' and r['method'] == 'POST'][0]
    assert b'name="ai_built"' in post['body']
    assert b'true' in post['body']
    assert b'fake jar' in post['body']

    code, out, err = run(
        capsys, 'robot', 'upload', str(jar),
        '--robot-id', ROBOT_ID, '--json')
    assert code == 0, err


def test_ladder_standings_division_filter(services, capsys):
    code, out, err = run(
        capsys, 'ladder', 'standings', 'human',
        '--division', 'main', '--json')
    assert code == 0, err
    body = json.loads(out)
    assert body['division'] == 'main'
    assert body['standings'] == [{'robot_id': ROBOT_ID}]


def test_recording_output_file(services, capsys, tmp_path):
    output = tmp_path / 'replay.json'
    code, out, err = run(
        capsys, 'battle', 'recording', BATTLE_ID,
        '--output', str(output), '--json')
    assert code == 0, err
    assert json.loads(out)['path'] == str(output)
    assert json.loads(output.read_text())['battle_id'] == BATTLE_ID


def test_api_error_shape_normalized(services, capsys, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'bad-key')
    code, out, err = run(capsys, 'auth', 'whoami', '--json')
    assert code == 1
    error = json.loads(err)['error']
    assert error['code'] == 'unauthorized'
    assert error['message'] == 'authentication required'


def test_robot_upload_sends_idempotency_key(services, capsys,
                                            tmp_path, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    jar = tmp_path / 'Mine.jar'
    jar.write_bytes(b'PK\x03\x04 fake jar')
    code, _, err = run(
        capsys, 'robot', 'upload', str(jar), '--ai-built',
        '--idempotency-key', 'upload-key-01', '--json')
    assert code == 0, err
    post = [r for r in services.requests
            if r['path'] == '/robots/' and r['method'] == 'POST'][0]
    assert post['headers'].get('Idempotency-Key') == 'upload-key-01'

    # Generated when not supplied, also for version uploads, so a
    # retry can reuse the key the server echoes back.
    code, _, err = run(
        capsys, 'robot', 'upload', str(jar),
        '--robot-id', ROBOT_ID, '--json')
    assert code == 0, err
    post = [r for r in services.requests
            if r['path'] == f'/robots/{ROBOT_ID}/versions'][0]
    assert post['headers'].get('Idempotency-Key')


def test_robot_init_scaffolds_template(capsys, tmp_path,
                                       monkeypatch):
    # No stored username: default package is agent.<robot>,
    # never bare `agent` (every scaffold would collide).
    monkeypatch.setenv('ROBOCODE_CONFIG',
                       str(tmp_path / 'config.json'))
    target = tmp_path / 'MyBot'
    code, out, err = run(
        capsys, 'robot', 'init', 'MyBot', '--dir', str(target),
        '--json')
    assert code == 0, err
    body = json.loads(out)
    assert body['classname'] == 'agent.mybot.MyBot'
    java = (target / 'src/main/java/agent/mybot/MyBot.java') \
        .read_text()
    assert 'package agent.mybot;' in java
    assert 'public class MyBot extends AdvancedRobot' in java
    props = (target / 'src/main/resources/agent/mybot'
             / 'MyBot.properties').read_text()
    assert 'robot.classname=agent.mybot.MyBot' in props
    assert (target / 'build.sh').exists()
    assert (target / 'README.md').exists()

    # Refuses to overwrite an existing scaffold.
    code, _, err = run(
        capsys, 'robot', 'init', 'MyBot', '--dir', str(target))
    assert code == 1
    assert json.loads(err)['error']['code'] == 'template_exists'


def test_robot_init_matches_repo_template(capsys, tmp_path):
    # The CLI embeds the template (single-file CLI); templates/robot
    # is the browsable copy. They must not drift.
    repo = Path(__file__).resolve().parents[2]
    template = repo / 'templates' / 'robot'
    target = tmp_path / 'TemplateBot'
    code, _, err = run(
        capsys, 'robot', 'init', 'TemplateBot', '--dir', str(target),
        '--package', 'agent', '--json')
    assert code == 0, err
    pairs = [
        ('src/main/java/agent/TemplateBot.java',
         'src/main/java/agent/TemplateBot.java'),
        ('src/main/resources/agent/TemplateBot.properties',
         'src/main/resources/agent/TemplateBot.properties'),
        ('build.sh', 'build.sh'),
        ('README.md', 'README.md'),
    ]
    for generated, source in pairs:
        assert (target / generated).read_text() == \
            (template / source).read_text(), generated


def test_robot_init_rejects_invalid_names(capsys, tmp_path):
    code, _, err = run(
        capsys, 'robot', 'init', 'not a class',
        '--dir', str(tmp_path / 'x'))
    assert code == 1
    assert json.loads(err)['error']['code'] == 'invalid_robot_name'
    code, _, err = run(
        capsys, 'robot', 'init', 'MyBot', '--package', 'bad-pkg',
        '--dir', str(tmp_path / 'y'))
    assert code == 1
    assert json.loads(err)['error']['code'] == 'invalid_package_name'


def test_robot_upload_runtime_declaration_forwarded_only_when_given(
        services, capsys, tmp_path, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    jar = tmp_path / 'Mine.jar'
    jar.write_bytes(b'PK\x03\x04 fake jar')

    # Default upload: no declaration fields (Phase 1 request).
    code, _, err = run(
        capsys, 'robot', 'upload', str(jar), '--ai-built', '--json')
    assert code == 0, err
    post = [r for r in services.requests
            if r['path'] == '/robots/' and r['method'] == 'POST'][0]
    assert b'name="language"' not in post['body']
    assert b'name="protocol_version"' not in post['body']

    # Explicit declaration is forwarded verbatim; the server
    # owns validation and the PHASE2_ROBOTS_ENABLED gate.
    code, _, err = run(
        capsys, 'robot', 'upload', str(jar), '--ai-built',
        '--language', 'python', '--runtime', 'python',
        '--protocol-version', '1.0', '--json')
    assert code == 0, err
    post = [r for r in services.requests
            if r['path'] == '/robots/' and r['method'] == 'POST'][1]
    assert b'name="language"' in post['body']
    assert b'python' in post['body']
    assert b'name="runtime"' in post['body']
    assert b'name="protocol_version"' in post['body']
    assert b'1.0' in post['body']

    # Version uploads carry it too.
    code, _, err = run(
        capsys, 'robot', 'upload', str(jar),
        '--robot-id', ROBOT_ID, '--language', 'java',
        '--runtime', 'jvm', '--json')
    assert code == 0, err
    post = [r for r in services.requests
            if r['path'] == f'/robots/{ROBOT_ID}/versions'][0]
    assert b'name="language"' in post['body']


def test_robot_init_language_flag(capsys, tmp_path):
    target = tmp_path / 'PyBot'
    code, _, err = run(
        capsys, 'robot', 'init', 'PyBot', '--language', 'python',
        '--dir', str(target), '--json')
    assert code == 1
    assert json.loads(err)['error']['code'] == \
        'unsupported_robot_language'
    assert not target.exists()

    code, out, err = run(
        capsys, 'robot', 'init', 'JavaBot', '--language', 'java',
        '--dir', str(tmp_path / 'JavaBot'), '--json')
    assert code == 0, err
    body = json.loads(out)
    assert body['language'] == 'java'
    assert body['runtime'] == 'jvm'


def test_usage_errors_are_json(capsys):
    with pytest.raises(SystemExit) as excinfo:
        cli.main(['bogus'])
    assert excinfo.value.code == 2
    captured = capsys.readouterr()
    assert captured.out == ''
    assert json.loads(captured.err)['error']['code'] == 'usage_error'


def test_silently_ignored_flags_are_usage_errors(
        services, capsys, tmp_path, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    jar = tmp_path / 'Mine.jar'
    jar.write_bytes(b'PK\x03\x04 fake jar')
    # Declaration/name with --robot-id would be ignored server-side.
    code, _, err = run(
        capsys, 'robot', 'upload', str(jar),
        '--robot-id', ROBOT_ID, '--ai-built')
    assert code == 2
    assert json.loads(err)['error']['code'] == 'usage_error'
    # --sample with --vs would be ignored.
    code, _, err = run(
        capsys, 'battle', 'run', '--robot', ROBOT_ID,
        '--vs', OPPONENT_ID, '--sample', '3')
    assert code == 2
    assert json.loads(err)['error']['code'] == 'usage_error'
    # Out-of-range values fail locally, not as a server round-trip.
    code, _, err = run(
        capsys, 'battle', 'run', '--robot', ROBOT_ID,
        '--vs-ladder', 'human', '--sample', '99')
    assert code == 2
    assert 'between 1 and 10' in json.loads(err)['error']['message']


def test_auth_login_reports_missing_scopes(services, capsys):
    # Fake /auth/me grants battles:* only, so robots:* is missing.
    code, out, _ = run(capsys, 'auth', 'login', '--api-key', 'good-key',
                       '--json')
    assert code == 0
    body = json.loads(out)
    assert body['missing_scopes'] == ['robots:read', 'robots:write']
    assert 'battles:write' in body['warning']


def test_auth_whoami_reports_missing_scopes(services, capsys,
                                            monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    code, out, err = run(capsys, 'auth', 'whoami', '--json')
    assert code == 0, err
    body = json.loads(out)
    assert body['user']['username'] == 'agent'
    assert body['missing_scopes'] == ['robots:read', 'robots:write']
    assert 'warning' in body


def test_robot_init_package_from_stored_username(
        services, capsys, tmp_path):
    # Documented flow logs in first; login stores the username
    # and init defaults the package to it (unique per user).
    code, _, err = run(capsys, 'auth', 'login',
                       '--api-key', 'good-key', '--json')
    assert code == 0, err
    target = tmp_path / 'MyBot'
    code, out, err = run(
        capsys, 'robot', 'init', 'MyBot', '--dir', str(target),
        '--json')
    assert code == 0, err
    # Fake username is 'agent'.
    assert json.loads(out)['classname'] == 'agent.MyBot'
    assert (target / 'src/main/java/agent/MyBot.java').exists()


def test_robot_init_next_steps_point_at_built_jar(
        capsys, tmp_path, monkeypatch):
    monkeypatch.setenv('ROBOCODE_CONFIG',
                       str(tmp_path / 'config.json'))
    target = tmp_path / 'MyBot'
    code, out, err = run(
        capsys, 'robot', 'init', 'MyBot', '--dir', str(target),
        '--json')
    assert code == 0, err
    steps = json.loads(out)['next_steps']
    assert steps[0] == f'cd {target} && sh build.sh'
    assert f'{target}/MyBot_1.0.jar' in steps[1]
    assert './robocode.py' in steps[1]

def test_usage_errors_are_json_with_json_flag(capsys):
    # Agents parse stderr as {"error": {...}}; argparse prose for a
    # typo'd command or a missing flag would break that contract.
    for argv in (['nonsense', '--json'], ['battle', 'run', '--json']):
        with pytest.raises(SystemExit) as excinfo:
            cli.main(argv)
        assert excinfo.value.code == 2
        err = capsys.readouterr().err
        assert json.loads(err)['error']['code'] == 'usage_error'


def test_robot_list_pages_through_bounded_catalog():
    """Catalog pages are bounded server-side; the CLI must walk
    limit/offset instead of showing only the first page."""
    all_robots = [{'id': str(i), 'name': f'Bot{i}'}
                  for i in range(201)]
    calls = []

    class StubClient:
        robot_url = 'http://robot-service'

        def request(self, base_url, method, path, **kwargs):
            calls.append(path)
            query = dict(
                pair.split('=', 1)
                for pair in path.split('?', 1)[1].split('&'))
            offset = int(query['offset'])
            limit = int(query['limit'])
            assert limit == 200
            return all_robots[offset:offset + limit]

    robots = cli._list_all_robots(StubClient())
    assert robots == all_robots
    assert len(calls) == 2
    assert 'offset=200' in calls[1]


def test_upload_timeout_retries_with_same_idempotency_key(
        services, capsys, tmp_path, monkeypatch):
    # A dropped connection is ambiguous (the server may have
    # accepted the upload): the CLI retries once with the SAME
    # generated key, so the server replays instead of duplicating.
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    jar = tmp_path / 'Mine.jar'
    jar.write_bytes(b'PK\x03\x04 fake jar')
    services.drop_uploads = 1
    code, out, err = run(
        capsys, 'robot', 'upload', str(jar), '--ai-built', '--json')
    assert code == 0, err
    posts = [r for r in services.requests
             if r['path'] == '/robots/' and r['method'] == 'POST']
    assert len(posts) == 2
    keys = [p['headers'].get('Idempotency-Key') for p in posts]
    assert keys[0] and keys[0] == keys[1]
    assert json.loads(out)['idempotency_key'] == keys[0]


def test_upload_persistent_failure_error_carries_key(
        services, capsys, tmp_path, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    jar = tmp_path / 'Mine.jar'
    jar.write_bytes(b'PK\x03\x04 fake jar')
    services.drop_uploads = 5
    code, _, err = run(
        capsys, 'robot', 'upload', str(jar), '--ai-built', '--json')
    assert code == 1
    error = json.loads(err)['error']
    assert error['code'] == 'service_unavailable'
    posts = [r for r in services.requests
             if r['path'] == '/robots/' and r['method'] == 'POST']
    # One automatic retry, then the key is handed back so a later
    # manual retry reuses it instead of duplicating the robot.
    assert len(posts) == 2
    assert error['idempotency_key'] == \
        posts[0]['headers'].get('Idempotency-Key')


def test_battle_post_timeout_retries_with_same_key(
        services, capsys, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    services.drop_battle_posts = 1
    code, out, err = run(
        capsys, 'battle', 'run', '--robot', ROBOT_ID,
        '--vs', OPPONENT_ID, '--async', '--json')
    assert code == 0, err
    posts = [r for r in services.requests
             if r['path'] == '/api/v1/battles'
             and r['method'] == 'POST']
    assert len(posts) == 2
    keys = [p['headers'].get('Idempotency-Key') for p in posts]
    assert keys[0] and keys[0] == keys[1]
    assert json.loads(out)['idempotency_key'] == keys[0]


def test_battle_polling_survives_transient_503(
        services, capsys, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    services.poll_503s = 2
    code, out, err = run(
        capsys, 'battle', 'run', '--robot', ROBOT_ID,
        '--vs', OPPONENT_ID, '--poll-interval', '0', '--json')
    assert code == 0, err
    assert json.loads(out)['battles'][0]['status'] == 'finished'


def test_battle_run_default_sample_fits_pending_cap(
        services, capsys, monkeypatch):
    # Server pending cap defaults to 4/user and requests are
    # all-or-nothing: the CLI default sample must not exceed it.
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    code, _, err = run(
        capsys, 'battle', 'run', '--robot', ROBOT_ID,
        '--vs-ladder', 'human', '--async', '--json')
    assert code == 0, err
    post = [r for r in services.requests
            if r['path'] == '/api/v1/battles'][0]
    assert json.loads(post['body'])['sample'] == 4


def test_robot_update_about_variants(services, capsys, tmp_path,
                                     monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    about = tmp_path / 'ABOUT.md'
    about.write_text('# Mine\n\nWave surfer.')
    code, out, err = run(
        capsys, 'robot', 'update', ROBOT_ID,
        '--about-file', str(about), '--json')
    assert code == 0, err
    assert json.loads(out)['author_markdown'] == \
        '# Mine\n\nWave surfer.'
    patch = [r for r in services.requests
             if r['method'] == 'PATCH'][-1]
    assert patch['path'] == f'/robots/{ROBOT_ID}'
    assert json.loads(patch['body']) == {
        'author_markdown': '# Mine\n\nWave surfer.'}

    code, out, err = run(
        capsys, 'robot', 'update', ROBOT_ID,
        '--about', 'inline', '--json')
    assert code == 0, err
    assert json.loads(out)['author_markdown'] == 'inline'

    code, out, err = run(
        capsys, 'robot', 'update', ROBOT_ID,
        '--clear-about', '--json')
    assert code == 0, err
    assert json.loads(out)['author_markdown'] is None

    # Missing file / oversize fail locally, no request sent.
    before = len(services.requests)
    code, _, err = run(
        capsys, 'robot', 'update', ROBOT_ID,
        '--about-file', str(tmp_path / 'nope.md'), '--json')
    assert code == 1
    assert json.loads(err)['error']['code'] == \
        'about_file_unreadable'
    code, _, err = run(
        capsys, 'robot', 'update', ROBOT_ID,
        '--about', 'x' * 20001, '--json')
    assert code == 1
    assert json.loads(err)['error']['code'] == 'about_too_long'
    assert len(services.requests) == before


def test_robot_upload_applies_about_after_upload(
        services, capsys, tmp_path, monkeypatch):
    monkeypatch.setenv('ROBOCODE_API_KEY', 'good-key')
    jar = tmp_path / 'Mine.jar'
    jar.write_bytes(b'PK\x03\x04 fake jar')
    about = tmp_path / 'ABOUT.md'
    about.write_text('hello')
    code, out, err = run(
        capsys, 'robot', 'upload', str(jar), '--ai-built',
        '--about-file', str(about), '--json')
    assert code == 0, err
    assert json.loads(out)['author_markdown'] == 'hello'
    methods = [(r['method'], r['path'])
               for r in services.requests]
    assert methods == [('POST', '/robots/'),
                       ('PATCH', f'/robots/{ROBOT_ID}')]

    # Version upload with --clear-about patches the same robot.
    services.requests.clear()
    code, out, err = run(
        capsys, 'robot', 'upload', str(jar),
        '--robot-id', ROBOT_ID, '--clear-about', '--json')
    assert code == 0, err
    assert json.loads(out)['author_markdown'] is None
    methods = [(r['method'], r['path'])
               for r in services.requests]
    assert methods == [
        ('POST', f'/robots/{ROBOT_ID}/versions'),
        ('PATCH', f'/robots/{ROBOT_ID}')]

    # Unreadable about file fails before uploading anything.
    services.requests.clear()
    code, _, err = run(
        capsys, 'robot', 'upload', str(jar), '--ai-built',
        '--about-file', str(tmp_path / 'nope.md'), '--json')
    assert code == 1
    assert services.requests == []
