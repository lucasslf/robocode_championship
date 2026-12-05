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
    def __init__(self, message, status=502):
        super().__init__(message)
        self.message = message
        self.status = status


def _base_url():
    return os.environ.get(
        'ROBOT_SERVICE_URL', 'http://robot-service:8080').rstrip('/')


# Bound the response body (#162): a wedged/compromised peer must
# not stream unbounded bytes into this single-worker service. The
# largest legitimate reply (robot list) is far below this.
MAX_RESPONSE_BYTES = 8 * 1024 * 1024


def _get_json(path, headers=None):
    request = urllib.request.Request(
        f'{_base_url()}{path}',
        headers={'Accept': 'application/json', **(headers or {})})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            body = response.read(MAX_RESPONSE_BYTES + 1)
            if len(body) > MAX_RESPONSE_BYTES:
                raise RobotServiceError(
                    'robot-service response too large')
            return json.loads(body.decode('utf-8'))
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return None
        raise RobotServiceError(
            f'robot-service returned {error.code}',
            status=error.code) from error
    except (OSError, http.client.HTTPException, ValueError) as error:
        # OSError covers URLError and connection resets
        # (RemoteDisconnected); callers fail closed on
        # RobotServiceError, so transport errors must not leak.
        raise RobotServiceError('robot-service is unavailable') from error


def get_robots(robot_ids):
    """Live robots by id (soft-deleted robots are hidden upstream)."""
    if not robot_ids:
        return []
    joined = ','.join(str(robot_id) for robot_id in robot_ids)
    data = _get_json(f'/robots/{joined}')
    if data is None:
        return []
    return data if isinstance(data, list) else [data]


def list_robots():
    """All live robots (public-ladder membership sync, slice 6).

    A non-list 200 is a malformed upstream reply, not an empty
    ladder: returning [] would deactivate every membership, so
    raise and let callers keep the stored memberships instead.
    """
    data = _get_json('/robots/')
    if not isinstance(data, list):
        raise RobotServiceError(
            'robot-service returned a malformed robot list')
    return data


def get_versions(robot_id):
    data = _get_json(f'/robots/{robot_id}/versions')
    return data if isinstance(data, list) else []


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


def get_api_key_user(api_key):
    """(user, scopes) behind an API key, validated by robot-service.

    Key hashes live in robot-service's database, so championship-
    service cannot check a key locally; it forwards the key to
    GET /auth/me over the internal network (agentic CLI slice).
    Raises RobotServiceError with status 401 for an invalid,
    expired, or revoked key, 502 when robot-service is unreachable.
    """
    data = _get_json('/auth/me', headers={'X-Api-Key': api_key})
    user = data.get('user') if isinstance(data, dict) else None
    if not user or data.get('auth_method') != 'api_key':
        raise RobotServiceError(
            'robot-service returned no api-key user', status=401)
    scopes = data.get('api_key_scopes')
    return user, scopes if isinstance(scopes, list) else []
