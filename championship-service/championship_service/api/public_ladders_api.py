"""Public ladder endpoints (app slice 6).

Standings are guest-readable. Sync/schedule/promote are admin
triggers; the periodic scheduler loop (when configured) calls the
same domain functions without HTTP.
"""

import logging

from flask import Blueprint, jsonify, request

from championship_service.domain import public_ladders
from championship_service.infra import robot_client
from championship_service.infra.auth import require_admin
from championship_service.infra.kafka import championship_message_sender

bp = Blueprint('public_ladders', __name__, url_prefix='/public-ladders')

logger = logging.getLogger(__name__)


@bp.route('/', methods=['GET'])
@bp.route('', methods=['GET'])
def standings():
    """Human/AI/mega division standings (guest-readable)."""
    public_ladders.try_sync_memberships()
    return jsonify(public_ladders.all_standings())


@bp.route('/<ladder>/standings', methods=['GET'])
def ladder_standings(ladder):
    if ladder not in public_ladders.LADDERS:
        return jsonify(error='ladder not found'), 404
    public_ladders.try_sync_memberships()
    return jsonify(public_ladders.ladder_standings(ladder))


@bp.route('/<ladder>/robots/<robot_id>', methods=['GET'])
def robot_details(ladder, robot_id):
    if ladder not in public_ladders.LADDERS:
        return jsonify(error='ladder not found'), 404
    public_ladders.try_sync_memberships()
    details = public_ladders.robot_details(ladder, robot_id)
    if details is None:
        return jsonify(error='robot not found in ladder'), 404
    return jsonify(details)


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
