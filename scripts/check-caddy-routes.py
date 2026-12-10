#!/usr/bin/env python3
"""Guard the public agent-API surface in the Caddyfile.

The Caddyfile allowlist is a security boundary: only the routes
below may reach robot-service / championship-service from the
public origin, admin/internal endpoints must stay unproxied, and
web page routes that share a path with an API GET must keep
requiring `Accept: application/json`. This check pins the exact
matcher set, handle order, upstreams, and body limits so widening
the surface is always a deliberate, reviewed change here too.
Syntax validity itself is proven in CI by `caddy validate` with
the pinned prod image (smoke-test workflow).
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
UUID = '[0-9a-fA-F-]{36}'

# Matcher name -> exact condition lines (order-insensitive).
EXPECTED_MATCHERS = {
    'robot_auth_post': {
        'method POST',
        'path /auth/register /auth/login /auth/api-keys',
    },
    'robot_auth_get': {
        'method GET',
        'path /auth/registration-config /auth/me /auth/api-keys',
    },
    'robot_auth_delete': {
        'method DELETE',
        f'path_regexp ^/auth/api-keys/{UUID}$',
    },
    'robot_catalog': {
        'method GET',
        'path /robots/',
        'header Accept application/json*',
    },
    'robot_show': {
        'method GET',
        f'path_regexp ^/robots/{UUID}$',
        'header Accept application/json*',
    },
    'robot_upload': {
        'method POST',
        'path /robots/',
    },
    'robot_patch': {
        'method PATCH',
        f'path_regexp ^/robots/{UUID}$',
    },
    'robot_version_upload': {
        'method POST',
        f'path_regexp ^/robots/{UUID}/versions$',
    },
    'agent_battle_create': {
        'method POST',
        'path /api/v1/battles',
    },
    'agent_get': {
        'method GET',
        'path /api/v1/budget /api/v1/openapi.json',
    },
    'agent_battle_show': {
        'method GET',
        f'path_regexp ^/api/v1/battles/{UUID}$',
    },
    'ladder_standings': {
        'method GET',
        'path_regexp ^/public-ladders/(human|ai|mega)/standings$',
    },
    'ladder_robot': {
        'method GET',
        f'path_regexp ^/public-ladders/(human|ai|mega)/robots/{UUID}$',
        'header Accept application/json*',
    },
    'blocked_backend': {
        'path /auth/* /admin/* /championship /championship/* '
        '/battle/* /health /_uploads/* /openapi.json /budget '
        '/battles /public-ladders /public-ladders/ '
        '/public-ladders/sync /public-ladders/schedule '
        '/public-ladders/promote /public-ladders/linked-recordings '
        '/public-ladders/admin/feeder-report '
        '/robots/versions',
    },
    'blocked_backend_regexp': {
        f'path_regexp ^(/battles/{UUID}/recording'
        f'|/robots/{UUID}/versions'
        f'|/robots/{UUID}/versions/{UUID}/activate)$',
    },
    'blocked_robot_write': {
        'method DELETE',
        f'path_regexp ^/robots/{UUID}$',
    },
}

# (matcher or None for the web default, upstream or None for a
# blocked 404, request-body cap or None) in evaluation order:
# allowlist first, blocked backend paths next, web last.
EXPECTED_HANDLES = [
    ('robot_auth_post', 'robot-service:8080', '16KB'),
    ('robot_auth_get', 'robot-service:8080', None),
    ('robot_auth_delete', 'robot-service:8080', None),
    ('robot_catalog', 'robot-service:8080', None),
    ('robot_show', 'robot-service:8080', None),
    ('robot_upload', 'robot-service:8080', '2MB'),
    ('robot_patch', 'robot-service:8080', '256KB'),
    ('robot_version_upload', 'robot-service:8080', '2MB'),
    ('agent_battle_create', 'championship-service:8081', '16KB'),
    ('agent_get', 'championship-service:8081', None),
    ('agent_battle_show', 'championship-service:8081', None),
    ('ladder_standings', 'championship-service:8081', None),
    ('ladder_robot', 'championship-service:8081', None),
    ('blocked_backend', None, None),
    ('blocked_backend_regexp', None, None),
    ('blocked_robot_write', None, None),
    (None, 'web:3000', None),
]


def _blocks(text, pattern):
    """(groups, body) for each `pattern { ... }` block, brace-aware
    (regexps like {36} are balanced and count correctly)."""
    blocks = []
    for match in re.finditer(pattern, text):
        start = text.index('{', match.start())
        depth = 0
        for index in range(start, len(text)):
            if text[index] == '{':
                depth += 1
            elif text[index] == '}':
                depth -= 1
                if depth == 0:
                    blocks.append(
                        (match.groups(), text[start + 1:index]))
                    break
        else:
            raise AssertionError(f'unbalanced block at {match.start()}')
    return blocks


def main():
    text = (ROOT / 'Caddyfile').read_text()
    # Full-line comments only in this file; drop them so prose
    # naming blocked paths cannot satisfy or trip the checks.
    text = '\n'.join(
        line for line in text.splitlines()
        if not line.lstrip().startswith('#'))

    # The one proxy snippet overwrites X-Forwarded-For with the
    # real client address (rate-limit buckets cannot be spoofed)
    # and strips the RFC 7239 Forwarded header.
    assert 'header_up X-Forwarded-For {remote_host}' in text
    assert 'header_up -Forwarded' in text
    assert text.count('reverse_proxy') == 1, \
        'all proxying must go through the backend_proxy snippet'

    matchers = {}
    for (name,), body in _blocks(text, r'(?m)^\t@(\w+)\s*\{'):
        assert name not in matchers, f'duplicate matcher @{name}'
        matchers[name] = {
            ' '.join(line.split())
            for line in body.splitlines() if line.strip()}
    assert matchers == EXPECTED_MATCHERS, (
        'Caddyfile matchers drifted from the reviewed allowlist:\n'
        f'  only in Caddyfile: '
        f'{ {k: matchers[k] for k in matchers.keys() - EXPECTED_MATCHERS.keys()} }\n'
        f'  only expected: '
        f'{ {k: EXPECTED_MATCHERS[k] for k in EXPECTED_MATCHERS.keys() - matchers.keys()} }\n'
        f'  changed: '
        f'{ {k: (matchers[k], EXPECTED_MATCHERS[k]) for k in matchers.keys() & EXPECTED_MATCHERS.keys() if matchers[k] != EXPECTED_MATCHERS[k]} }')

    handles = []
    for (name,), body in _blocks(text, r'handle(?:\s+@(\w+))?\s*\{'):
        upstream = re.search(
            r'import backend_proxy (\S+)', body)
        cap = re.search(r'max_size (\S+)', body)
        if upstream is None:
            assert 'respond 404' in body, \
                f'handle @{name} neither proxies nor blocks'
        handles.append((
            name,
            upstream.group(1) if upstream else None,
            cap.group(1) if cap else None))
    assert handles == EXPECTED_HANDLES, (
        f'Caddyfile handles drifted:\n  got:      {handles}\n'
        f'  expected: {EXPECTED_HANDLES}')

    print('Caddyfile agent-API allowlist ok: '
          f'{len(EXPECTED_HANDLES)} handles, '
          'admin/internal paths blocked, web default last')
    return 0


if __name__ == '__main__':
    sys.exit(main())
