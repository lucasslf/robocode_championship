"""Robot-service HTTP client (app slice 5).

Private-ladder creation must check robot ownership and the owner's
private_ladder_allowed setting. Championship-service asks robot-service
directly (server-side, internal network) instead of trusting the web
layer, so direct API callers cannot bypass the permission check.
Stdlib urllib only — no new dependency.
"""

import http.client
import json
import os
import urllib.error
import urllib.request


class RobotServiceError(Exception):
    def __init__(self, message, status=502, retry_after=None):
        super().__init__(message)
        self.message = message
        self.status = status
        self.retry_after = retry_after


def _base_url():
    return os.environ.get(
        'ROBOT_SERVICE_URL', 'http://robot-service:8080').rstrip('/')


# Bound the response body (#162): a wedged/compromised peer must
# not stream unbounded bytes into this single-worker service. The
# largest legitimate reply (robot list) is far below this.
MAX_RESPONSE_BYTES = 8 * 1024 * 1024


def _get_json(path, headers=None):
    data, _headers = _get_json_with_headers(path, headers=headers)
    return data


def _get_json_with_headers(path, headers=None):
    request = urllib.request.Request(
        f'{_base_url()}{path}',
        headers={'Accept': 'application/json', **(headers or {})})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            body = response.read(MAX_RESPONSE_BYTES + 1)
            if len(body) > MAX_RESPONSE_BYTES:
                raise RobotServiceError(
                    'robot-service response too large')
            return (json.loads(body.decode('utf-8')),
                    response.headers)
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return None, error.headers
        retry_after = None
        raw_retry_after = (error.headers.get('Retry-After')
                           if error.headers else None)
        if raw_retry_after:
            try:
                retry_after = int(raw_retry_after)
            except ValueError:
                retry_after = None
        raise RobotServiceError(
            f'robot-service returned {error.code}',
            status=error.code, retry_after=retry_after) from error
    except (OSError, http.client.HTTPException, ValueError) as error:
        # OSError covers URLError and connection resets
        # (RemoteDisconnected); callers fail closed on
        # RobotServiceError, so transport errors must not leak.
        raise RobotServiceError('robot-service is unavailable') from error


# Robot-service catalog pagination bounds: one page is at most
# PAGE_LIMIT rows; callers that need the whole catalog page
# through. MAX_PAGES is a runaway guard (100k rows), far above
# any legitimate catalog, so a wedged peer cannot loop forever.
PAGE_LIMIT = 200
MAX_PAGES = 500
MAX_BATCH_IDS = 200


def _get_all_pages(path, missing_ok=False):
    """Every row of a paginated robot-service list endpoint.

    Fails closed: a malformed page, an empty page before the
    advertised X-Total-Count is reached, or a page-fetch error
    raises RobotServiceError instead of returning a partial
    list (a partial membership sync would deactivate the
    robots it failed to see)."""
    rows = []
    seen_ids = set()
    offset = 0
    for _page in range(MAX_PAGES):
        separator = '&' if '?' in path else '?'
        data, headers = _get_json_with_headers(
            f'{path}{separator}limit={PAGE_LIMIT}&offset={offset}')
        if data is None and missing_ok and offset == 0:
            return []
        if not isinstance(data, list):
            raise RobotServiceError(
                'robot-service returned a malformed list')
        for row in data:
            row_id = row.get('id') if isinstance(row, dict) else None
            if row_id is not None:
                if row_id in seen_ids:
                    continue
                seen_ids.add(row_id)
            rows.append(row)
        offset += len(data)
        total = None
        raw_total = headers.get('X-Total-Count') if headers else None
        if raw_total is not None:
            try:
                total = int(raw_total)
            except ValueError:
                total = None
        if total is not None:
            if offset >= total:
                return rows
            if not data:
                raise RobotServiceError(
                    'robot-service returned an incomplete list')
        elif len(data) < PAGE_LIMIT:
            return rows
    raise RobotServiceError(
        'robot-service list exceeds the pagination bound')


def get_robots(robot_ids):
    """Live robots by id (soft-deleted robots are hidden upstream).

    Chunked at the server's batch bound so a large id list can
    never be rejected (or silently truncated) upstream."""
    if not robot_ids:
        return []
    ids = [str(robot_id) for robot_id in robot_ids]
    robots = []
    for start in range(0, len(ids), MAX_BATCH_IDS):
        chunk = ids[start:start + MAX_BATCH_IDS]
        data = _get_json(f"/robots/{','.join(chunk)}")
        if data is None:
            continue
        robots.extend(data if isinstance(data, list) else [data])
    return robots


def list_robots():
    """All live robots (public-ladder membership sync, slice 6).

    Pages through the bounded catalog endpoint. A malformed or
    partial reply raises instead of returning a short list:
    returning [] (or a first page) would deactivate every
    membership past it, so callers keep the stored memberships.
    """
    return _get_all_pages('/robots/')


def get_versions(robot_id):
    """All versions of one robot, paging through the bounded
    versions endpoint. A 404 (unknown/deleted robot) is []."""
    return _get_all_pages(
        f'/robots/{robot_id}/versions', missing_ok=True)


def get_current_user(token):
    """Account behind a JWT, re-checked against robot-service's DB
    (slice 8): deactivation or a role change there takes effect here
    immediately instead of at token expiry. Raises RobotServiceError
    with status 401 for a deactivated/unknown user, 502 when
    robot-service is unreachable."""
    data = _get_json(
        '/auth/me', headers={'Authorization': f'Bearer {token}'})
    user = data.get('user') if isinstance(data, dict) else None
    if not user:
        raise RobotServiceError('robot-service returned no user')
    return user


def get_api_key_user(api_key, client_ip=None):
    """(user, scopes) behind an API key, validated by robot-service.

    Key hashes live in robot-service's database, so championship-
    service cannot check a key locally; it forwards the key to
    GET /auth/me over the internal network (agentic CLI slice).
    The validated client IP rides along as X-Forwarded-For so
    robot-service buckets invalid-key probing per client instead
    of per championship-service container (it trusts the header
    only from internal callers; see infra/auth._client_ip for how
    the value is derived so clients cannot spoof it).
    Raises RobotServiceError with status 401 for an invalid,
    expired, or revoked key, 429 (with retry_after) when the
    client's invalid-key bucket is exhausted, 502 when
    robot-service is unreachable.
    """
    headers = {'X-Api-Key': api_key}
    if client_ip:
        headers['X-Forwarded-For'] = client_ip
    data = _get_json('/auth/me', headers=headers)
    user = data.get('user') if isinstance(data, dict) else None
    if not user or data.get('auth_method') != 'api_key':
        raise RobotServiceError(
            'robot-service returned no api-key user', status=401)
    scopes = data.get('scopes')
    return user, scopes if isinstance(scopes, list) else []
