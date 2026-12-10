import logging

from flask import Blueprint, g, jsonify, request

from robot_service.service import auth as auth_service
from robot_service.service import site_config
from robot_service.service.auth import AuthError

bp = Blueprint('auth', __name__, url_prefix='/auth')

logger = logging.getLogger(__name__)


def _json_body():
    data = request.get_json(silent=True)
    if not isinstance(data, dict):
        raise AuthError('JSON body required')
    return data


@bp.errorhandler(AuthError)
def handle_auth_error(error):
    response = jsonify(error=error.message, code=error.code)
    if error.retry_after:
        response.headers['Retry-After'] = str(error.retry_after)
    return response, error.status


@bp.route('/registration-config', methods=['GET'])
def registration_config():
    # Public and unauthenticated: the web UI reads this server-side
    # to show/hide the invite-code field, so the UI always matches
    # the REGISTRATION_INVITE_REQUIRED gate enforced by /register.
    return jsonify(
        invite_required=auth_service.registration_invite_required(),
        github_oauth_enabled=auth_service.github_oauth_enabled())


@bp.route('/contact-config', methods=['GET'])
def contact_config():
    # Public and unauthenticated: the web UI reads this server-side
    # to publish the claim/correction/takedown contact. Null until
    # the operator sets SUPPORT_CONTACT (a launch gate); the UI
    # must say so rather than invent an address.
    return jsonify(support_contact=site_config.support_contact())


@bp.route('/register', methods=['POST'])
def register():
    data = _json_body()
    user = auth_service.register(
        data.get('username'),
        data.get('password'),
        data.get('invite_code'),
    )
    return jsonify(user=user.serialize(),
                   token=auth_service.token_for(user)), 201


@bp.route('/login', methods=['POST'])
def login():
    data = _json_body()
    user, token = auth_service.login(
        data.get('username'), data.get('password'))
    return jsonify(user=user.serialize(), token=token)


@bp.route('/github/exchange', methods=['POST'])
def github_exchange():
    # Server-to-server only in practice: the web tier posts the
    # OAuth code here after verifying its CSRF state cookie, and
    # Caddy does not allowlist this path. An Authorization JWT
    # (forwarded by the web tier for the account-page link flow)
    # links the GitHub identity to that account instead of
    # creating/logging into one; API keys cannot link.
    data = _json_body()
    link_user = None
    if request.headers.get('Authorization'):
        link_user, method = auth_service.authenticate()
        if link_user is None or method != 'jwt':
            raise AuthError('authentication required', status=401)
    user, created, linked = auth_service.exchange_github_code(
        data.get('code'),
        data.get('redirect_uri'),
        invite_code=data.get('invite_code'),
        link_user=link_user,
    )
    return jsonify(
        user=user.serialize(),
        token=auth_service.token_for(user),
        created=created,
        linked=linked,
    ), 201 if created else 200


@bp.route('/password', methods=['POST'])
@auth_service.require_auth(jwt_only=True)
def change_password():
    data = _json_body()
    token = auth_service.change_password(
        g.current_user,
        data.get('current_password'),
        data.get('new_password'),
    )
    # Fresh token: the one used for this request is now revoked.
    return jsonify(user=g.current_user.serialize(), token=token)


@bp.route('/password-reset', methods=['POST'])
def reset_password():
    data = _json_body()
    auth_service.reset_password(
        data.get('token'), data.get('new_password'))
    return jsonify(reset=True)


@bp.route('/me', methods=['GET'])
@auth_service.require_auth()
def me():
    body = {'user': g.current_user.serialize(),
            'auth_method': g.auth_method}
    if g.auth_method == 'api_key':
        # championship-service validates API keys by forwarding them
        # here (hashes live in this DB) and enforces scopes from
        # this field; the key holder already knows its own scopes.
        body['scopes'] = list(g.api_key_scopes or [])
    return jsonify(body)


@bp.route('/invites', methods=['POST'])
@auth_service.require_admin
def create_invite():
    data = request.get_json(silent=True) or {}
    expires_in_days = data.get('expires_in_days')
    if expires_in_days is not None and (
            isinstance(expires_in_days, bool)
            or not isinstance(expires_in_days, int)
            or expires_in_days <= 0):
        raise AuthError('expires_in_days must be a positive integer')
    invite, code = auth_service.create_invite(
        g.current_user, expires_in_days=expires_in_days)
    # The plaintext code is returned only here; only its hash is stored.
    return jsonify(
        invite_code=code,
        expires_at=(
            invite.expires_at.isoformat() if invite.expires_at else None),
    ), 201


@bp.route('/api-keys', methods=['POST'])
@auth_service.require_auth(jwt_only=True)
def create_api_key():
    data = _json_body()
    api_key, plaintext = auth_service.create_api_key(
        g.current_user, data.get('name'),
        scopes=data.get('scopes'),
        expires_in_days=data.get('expires_in_days'))
    # The plaintext key is returned only here; only its hash is stored.
    body = api_key.serialize()
    body['api_key'] = plaintext
    return jsonify(body), 201


@bp.route('/api-keys', methods=['GET'])
@auth_service.require_auth(jwt_only=True)
def list_api_keys():
    keys = auth_service.list_api_keys(g.current_user)
    return jsonify(api_keys=[key.serialize() for key in keys])


@bp.route('/api-keys/<api_key_id>', methods=['DELETE'])
@auth_service.require_auth(jwt_only=True)
def revoke_api_key(api_key_id):
    auth_service.revoke_api_key(g.current_user, api_key_id)
    return '', 204
