"""Robot-service HTTP client (app slice 5).

Private-ladder creation must check robot ownership and the owner's
private_ladder_allowed setting. Championship-service asks robot-service
directly (server-side, internal network) instead of trusting the web
layer, so direct API callers cannot bypass the permission check.
Stdlib urllib only — no new dependency.
"""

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


def _get_json(path):
    request = urllib.request.Request(
        f'{_base_url()}{path}', headers={'Accept': 'application/json'})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.loads(response.read().decode('utf-8'))
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return None
        raise RobotServiceError(
            f'robot-service returned {error.code}') from error
    except (urllib.error.URLError, TimeoutError, ValueError) as error:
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
    """All live robots (public-ladder membership sync, slice 6)."""
    data = _get_json('/robots/')
    return data if isinstance(data, list) else []


def get_versions(robot_id):
    data = _get_json(f'/robots/{robot_id}/versions')
    return data if isinstance(data, list) else []
