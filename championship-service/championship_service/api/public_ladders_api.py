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

from championship_service.domain import feeder_detection, public_ladders
from championship_service.infra import battle_client, robot_client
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
# Per-key build locks (#157): the old code released the lock before
# build(), so at cold start / TTL expiry every concurrent guest
# rebuilt standings simultaneously. One builder per key now;
# waiters re-check the cache and reuse the result.
_build_locks = {}
# Bound the cache: robot-details keys carry arbitrary robot ids,
# and 404s are negative-cached, so an id flood must not grow the
# dict without limit.
_CACHE_MAX_ENTRIES = 512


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
        _build_locks.clear()


def _cache_get(key, now):
    with _cache_lock:
        hit = _cache.get(key)
        if hit is not None and hit[0] > now:
            return True, hit[1]
    return False, None


def _cache_put(key, expires_at, payload):
    with _cache_lock:
        if len(_cache) >= _CACHE_MAX_ENTRIES and key not in _cache:
            # Evict expired first, then oldest-expiring.
            expired = [k for k, v in _cache.items()
                       if v[0] <= time.monotonic()]
            for k in expired:
                del _cache[k]
            while len(_cache) >= _CACHE_MAX_ENTRIES:
                oldest = min(_cache, key=lambda k: _cache[k][0])
                del _cache[oldest]
        _cache[key] = (expires_at, payload)


def _build_lock(key):
    with _cache_lock:
        lock = _build_locks.get(key)
        if lock is None:
            if len(_build_locks) >= _CACHE_MAX_ENTRIES:
                # Locks for keys no longer cached are droppable;
                # a held lock stays referenced by its builder.
                for k in [k for k in _build_locks if k not in _cache]:
                    del _build_locks[k]
            lock = threading.Lock()
            _build_locks[key] = lock
        return lock


def _cached_json(key, build):
    ttl = _cache_ttl_seconds()
    if ttl > 0:
        hit, payload = _cache_get(key, time.monotonic())
        if hit:
            if payload is None:  # negative-cached 404
                return None
            response = make_response(jsonify(payload))
            response.headers['Cache-Control'] = f'public, max-age={ttl}'
            return response
        with _build_lock(key):
            # Another thread may have built it while we waited.
            hit, payload = _cache_get(key, time.monotonic())
            if hit:
                if payload is None:
                    return None
            else:
                payload = build()
                _cache_put(key, time.monotonic() + ttl, payload)
                if payload is None:
                    return None
    else:
        payload = build()
        if payload is None:
            return None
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
        return jsonify(error='ladder not found', code='not_found'), 404
    def build():
        public_ladders.try_sync_memberships()
        return public_ladders.ladder_standings(ladder)
    return _cached_json(f'ladder:{ladder}', build)


def _hide_purged_watch_links(details):
    """Drop latest_battle_id links whose recording is gone.

    Retention protects linked recordings within its budget, but
    one can still be purged (budget exceeded, manual purge); a
    Watch link to a missing replay is dead UX, so hide it and
    keep the latest-battle date. Fails open when battle-service
    cannot answer (see battle_client.existing_recordings).
    """
    if details is None:
        return None
    linked = [details['summary'].get('latest_battle_id')]
    linked += [opponent.get('latest_battle_id')
               for opponent in details['opponents']]
    existing = battle_client.existing_recordings(linked)
    if existing is None:
        return details
    if details['summary'].get('latest_battle_id') not in existing:
        details['summary']['latest_battle_id'] = None
    for opponent in details['opponents']:
        if opponent.get('latest_battle_id') not in existing:
            opponent['latest_battle_id'] = None
    return details


@bp.route('/<ladder>/robots/<robot_id>', methods=['GET'])
def robot_details(ladder, robot_id):
    if ladder not in public_ladders.LADDERS:
        return jsonify(error='ladder not found', code='not_found'), 404
    def build():
        public_ladders.try_sync_memberships()
        return _hide_purged_watch_links(
            public_ladders.robot_details(ladder, robot_id))
    response = _cached_json(f'robot:{ladder}:{robot_id}', build)
    if response is None:
        return jsonify(error='robot not found in ladder',
                       code='not_found'), 404
    return response


@bp.route('/linked-recordings', methods=['GET'])
def linked_recordings():
    """Battle ids behind active ladder Watch links, newest first.

    Battle-service retention polls this hourly and protects these
    recordings from pruning (bounded by its own budget, passed as
    ?limit=). The ids are already guest-visible on robot-details
    pages, so this stays guest-readable like the standings.
    """
    raw_limit = request.args.get('limit')
    if raw_limit is None:
        limit = 10000
    else:
        try:
            limit = int(raw_limit)
        except ValueError:
            limit = -1
        if not 1 <= limit <= 10000:
            return jsonify(
                error='limit must be between 1 and 10000',
                code='validation_error'), 400
    public_ladders.try_sync_memberships()
    return jsonify(battle_ids=public_ladders
                   .linked_recording_battle_ids(limit=limit))


@bp.route('/admin/feeder-report', methods=['GET'])
@require_admin
def feeder_report():
    """Same-owner feeder/throw flags for admin review (#268).

    Admin-only and never cached in the guest standings cache: the
    flags accuse nobody publicly and trigger no automatic penalty.
    """
    public_ladders.try_sync_memberships()
    response = make_response(jsonify(feeder_detection.feeder_report()))
    response.headers['Cache-Control'] = 'no-store'
    return response


@bp.route('/sync', methods=['POST'])
@require_admin
def sync():
    try:
        return jsonify(public_ladders.sync_memberships())
    except robot_client.RobotServiceError as error:
        return jsonify(error=error.message,
                       code='robot_service_error'), error.status


@bp.route('/schedule', methods=['POST'])
@require_admin
def schedule():
    data = request.get_json(silent=True) or {}
    limit = data.get('limit')
    if limit is not None and (isinstance(limit, bool) or
                              not isinstance(limit, int) or limit < 0):
        return jsonify(error='limit must be a non-negative integer',
                       code='validation_error'), 400
    return jsonify(public_ladders.schedule_battles(
        championship_message_sender, limit=limit))


@bp.route('/promote', methods=['POST'])
@require_admin
def promote():
    data = request.get_json(silent=True) or {}
    return jsonify(public_ladders.run_promotion(
        force=bool(data.get('force', True))))
