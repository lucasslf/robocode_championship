"""Admin janitor endpoints (app slice 8). Every route requires an
admin JWT; role/active status are read from the database by
require_admin, never trusted from token claims."""

from flask import Blueprint, g, jsonify, request

from robot_service.service import admin as admin_service
from robot_service.service import auth as auth_service
from robot_service.service.auth import AuthError
from robot_service.service.robot import parse_bool, RobotError

bp = Blueprint('admin', __name__, url_prefix='/admin')


@bp.errorhandler(AuthError)
def handle_auth_error(error):
    return jsonify(error=error.message, code=error.code), error.status


@bp.errorhandler(RobotError)
def handle_robot_error(error):
    return jsonify(error=error.message, code=error.code), error.status


@bp.route('/users', methods=['GET'])
@auth_service.require_admin
def list_users():
    return jsonify(users=admin_service.list_users())


@bp.route('/users/<user_id>', methods=['DELETE'])
@auth_service.require_admin
def deactivate_user(user_id):
    # Deactivation, not hard delete: see service/admin.py semantics.
    return jsonify(user=admin_service.deactivate_user(
        g.current_user, user_id))


@bp.route('/users/<user_id>/reactivate', methods=['POST'])
@auth_service.require_admin
def reactivate_user(user_id):
    return jsonify(user=admin_service.reactivate_user(user_id))


@bp.route('/robots', methods=['GET'])
@auth_service.require_admin
def list_robots():
    include_deleted = request.args.get('include_deleted')
    robots = admin_service.list_robots(
        include_deleted=parse_bool(include_deleted, 'include_deleted')
        if include_deleted is not None else False)
    return jsonify(robots=robots)


@bp.route('/robots/<robot_id>', methods=['DELETE'])
@auth_service.require_admin
def delete_robot(robot_id):
    return jsonify(robot=admin_service.delete_robot(robot_id))


@bp.route('/robots/<robot_id>/purge', methods=['POST'])
@auth_service.require_admin
def purge_robot(robot_id):
    # Hard purge for takedown (docs/unclaimed-legacy.md): admin
    # session only (require_admin is JWT-only, so no API key), the
    # robot must already be soft-deleted, and the body must re-type
    # the exact robot name with a reason. Irreversible in
    # robot-service; standings/recordings elsewhere are untouched.
    data = request.get_json(silent=True)
    if not isinstance(data, dict):
        raise AuthError('JSON body required', status=400)
    return jsonify(purge=admin_service.purge_robot(
        g.current_user, robot_id,
        data.get('confirm_robot_name'), data.get('reason')))


@bp.route('/invites', methods=['GET'])
@auth_service.require_admin
def list_invites():
    return jsonify(invites=admin_service.list_invites())


@bp.route('/invites/<invite_id>', methods=['DELETE'])
@auth_service.require_admin
def revoke_invite(invite_id):
    admin_service.revoke_invite(invite_id)
    return '', 204


@bp.route('/users/<user_id>/password-reset', methods=['POST'])
@auth_service.require_admin
def create_password_reset(user_id):
    # Plaintext reset token is returned only here; hand it to the
    # user out of band. It expires in 1 hour and is single-use.
    return jsonify(admin_service.create_password_reset(
        g.current_user, user_id)), 201
