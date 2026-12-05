"""Public ladder endpoints (app slice 6).

Standings are guest-readable. Sync/schedule/promote are admin
triggers; the periodic scheduler loop (when configured) calls the
same domain functions without HTTP.
"""

import logging
import os
import threading
import time

from flask import Blueprint, jsonify, make_response, request

from championship_service.domain import public_ladders
from championship_service.infra import robot_client
from championship_service.infra.auth import require_admin
from championship_service.infra.kafka import championship_message_sender

bp = Blueprint('public_ladders', __name__, url_prefix='/public-ladders')

logger = logging.getLogger(__name__)

# Guest-DoS bound (security review #6): standings scan every
# finished battle and sync memberships from robot-service, so
# cache the built payload briefly in-process. Battles finish on
# a minutes timescale; a 15s TTL is invisible to readers and
# collapses request floods into one computation per window.
# STANDINGS_CACHE_TTL_SECONDS=0 disables.
_cache = {}
_cache_lock = threading.Lock()


def _cache_ttl_seconds():
    try:
        return max(0, int(os.environ.get(
            'STANDINGS_CACHE_TTL_SECONDS', 15)))
    except ValueError:
        return 15


def clear_standings_cache():
    """Forget cached standings. For tests."""
    with _cache_lock:
        _cache.clear()


def _cached_json(key, build):
    ttl = _cache_ttl_seconds()
    now = time.monotonic()
    if ttl > 0:
        with _cache_lock:
            hit = _cache.get(key)
            if hit is not None and hit[0] > now:
                payload = hit[1]
            else:
                payload = None
        if payload is not None:
            response = make_response(jsonify(payload))
            response.headers['Cache-Control'] = (
                f'public, max-age={ttl}')
            return response
    payload = build()
    if payload is None:
        return None
    if ttl > 0:
        with _cache_lock:
            _cache[key] = (now + ttl, payload)
    response = make_response(jsonify(payload))
    response.headers['Cache-Control'] = f'public, max-age={ttl}'
    return response


@bp.route('/', methods=['GET'])
@bp.route('', methods=['GET'])
def standings():
    """Human/AI/mega division standings (guest-readable)."""
    def build():
        public_ladders.try_sync_memberships()
        return public_ladders.all_standings()
    return _cached_json('all', build)


@bp.route('/<ladder>/standings', methods=['GET'])
def ladder_standings(ladder):
    if ladder not in public_ladders.LADDERS:
        return jsonify(error='ladder not found'), 404
    def build():
        public_ladders.try_sync_memberships()
        return public_ladders.ladder_standings(ladder)
    return _cached_json(f'ladder:{ladder}', build)


@bp.route('/<ladder>/robots/<robot_id>', methods=['GET'])
def robot_details(ladder, robot_id):
    if ladder not in public_ladders.LADDERS:
        return jsonify(error='ladder not found'), 404
    def build():
        public_ladders.try_sync_memberships()
        return public_ladders.robot_details(ladder, robot_id)
    response = _cached_json(f'robot:{ladder}:{robot_id}', build)
    if response is None:
        return jsonify(error='robot not found in ladder'), 404
    return response


@bp.route('/sync', methods=['POST'])
@require_admin
def sync():
    try:
        return jsonify(public_ladders.sync_memberships())
    except robot_client.RobotServiceError as error:
        return jsonify(error=error.message), error.status


@bp.route('/schedule', methods=['POST'])
@require_admin
def schedule():
    data = request.get_json(silent=True) or {}
    limit = data.get('limit')
    if limit is not None and (isinstance(limit, bool) or
                              not isinstance(limit, int) or limit < 0):
        return jsonify(error='limit must be a non-negative integer'), 400
    return jsonify(public_ladders.schedule_battles(
        championship_message_sender, limit=limit))


@bp.route('/promote', methods=['POST'])
@require_admin
def promote():
    data = request.get_json(silent=True) or {}
    return jsonify(public_ladders.run_promotion(
        force=bool(data.get('force', True))))
