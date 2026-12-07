"""Agent battle API (docs/agentic-cli.md, first slice).

Machine-first endpoints for the CLI/agents:
- POST /battles        request battle(s) for your own robot
- GET  /battles/<id>   status/result of an agent-requested battle
- GET  /budget         remaining daily battle/round budget
- GET  /openapi.json   OpenAPI description of the above

Also registered under /api/v1 (see infra/web.py) so agents can pin
a version. Auth: Bearer JWT, or X-Api-Key with battles:read /
battles:write scope. Errors are {"error": {"code", "message"}}
with stable codes; budget/rate errors carry retry_after (seconds)
and a Retry-After header.

POST /battles requires an Idempotency-Key header so agent retries
never double-spend budget. Body is either
  {"robot_id": ..., "opponent_id": ..., "rounds": 10}
or
  {"robot_id": ..., "ladder": "human"|"ai"|"mega", "sample": 10,
   "rounds": 10}
The robot must be the caller's; opponents must allow private-ladder
participation (the existing opt-out) unless the caller owns them.
Agent battles count for no ladder.
"""

import logging
import os
import random
import re
from uuid import UUID

from flask import Blueprint, g, jsonify, request

from championship_service.domain import agent_battles, public_ladders
from championship_service.domain.agent_battles import AgentBattleError
from championship_service.domain.results import get_battle_result
from championship_service.infra import robot_client
from championship_service.infra.auth import require_auth
from championship_service.infra.kafka import championship_message_sender
from championship_service.infra.rate_limit import (
    RateLimitExceeded, check_rate_limit)

bp = Blueprint('agent_api', __name__)

logger = logging.getLogger(__name__)

_IDEMPOTENCY_KEY_RE = re.compile(r'^[A-Za-z0-9._:-]{8,128}$')
MAX_SAMPLE = 10


def _error(error):
    body = {'code': error.code, 'message': error.message}
    if error.retry_after:
        body['retry_after'] = error.retry_after
    response = jsonify(error=body)
    response.status_code = error.status
    if error.retry_after:
        response.headers['Retry-After'] = str(error.retry_after)
    return response


def _fail(code, message, status=400, retry_after=None):
    raise AgentBattleError(code, message, status=status,
                           retry_after=retry_after)


def _uuid(value, field, code='validation_error'):
    try:
        return str(UUID(str(value)))
    except (ValueError, AttributeError, TypeError):
        _fail(code, f'{field} must be a robot id (UUID)')


def _int_field(data, field, default, minimum, maximum):
    value = data.get(field, default)
    if isinstance(value, bool) or not isinstance(value, int) \
            or not minimum <= value <= maximum:
        _fail('validation_error',
              f'{field} must be an integer between {minimum} '
              f'and {maximum}')
    return value


def _robots_by_id(robot_ids):
    try:
        robots = robot_client.get_robots(robot_ids)
    except robot_client.RobotServiceError as error:
        _fail('account_service_unavailable',
              'robot service is unavailable',
              status=503 if error.status >= 500 else error.status,
              retry_after=60)
    return {str(robot['id']): robot for robot in robots}


def _check_opponent_allowed(opponent):
    if opponent.get('owner_id') != str(g.current_user_id) and \
            not opponent.get('private_ladder_allowed', True):
        _fail('opponent_not_allowed',
              f"robot {opponent.get('name') or opponent['id']} does "
              'not allow private battle participation',
              status=403)


def _resolve_opponents(data, robot_id):
    """(opponents, fingerprint_payload) for opponent_id or ladder."""
    opponent_id = data.get('opponent_id')
    ladder = data.get('ladder')
    if bool(opponent_id) == bool(ladder):
        _fail('validation_error',
              'provide exactly one of opponent_id or ladder')
    if opponent_id:
        opponent_id = _uuid(opponent_id, 'opponent_id')
        if opponent_id == robot_id:
            _fail('validation_error',
                  'a robot cannot battle itself')
        opponents = _robots_by_id([opponent_id])
        opponent = opponents.get(opponent_id)
        if opponent is None:
            _fail('robot_not_found',
                  f'opponent robot {opponent_id} not found',
                  status=404)
        _check_opponent_allowed(opponent)
        return [opponent], {'opponent_id': opponent_id}

    if ladder not in public_ladders.LADDERS:
        _fail('ladder_not_found',
              f'ladder must be one of {", ".join(public_ladders.LADDERS)}',
              status=404)
    sample = _int_field(data, 'sample', 10, 1, MAX_SAMPLE)
    public_ladders.try_sync_memberships()
    candidate_ids = public_ladders.member_robot_ids(ladder, robot_id)
    resolved = _robots_by_id(candidate_ids)
    eligible = []
    for candidate_id in candidate_ids:
        opponent = resolved.get(candidate_id)
        if opponent is None:
            continue
        if opponent.get('owner_id') != str(g.current_user_id) and \
                not opponent.get('private_ladder_allowed', True):
            continue
        if not (opponent.get('active_version') or {}).get('id'):
            continue
        eligible.append(opponent)
    # Sample after eligibility filtering, so opted-out or
    # version-less members cannot crowd out eligible opponents.
    if len(eligible) > sample:
        opponents = random.SystemRandom().sample(eligible, sample)
    else:
        opponents = eligible
    if not opponents:
        _fail('no_opponents_available',
              f'no eligible opponents in ladder {ladder}',
              status=409)
    return opponents, {'ladder': ladder, 'sample': sample}


def _check_request_rate_limit():
    try:
        limit = int(os.environ.get(
            'AGENT_BATTLE_REQUEST_RATE_LIMIT_PER_HOUR', 60))
    except ValueError:
        limit = 60
    try:
        check_rate_limit(
            'agent-battle-request', str(g.current_user_id), limit, 3600)
    except RateLimitExceeded as error:
        _fail('rate_limited',
              'too many battle requests, try again later',
              status=429, retry_after=error.retry_after_seconds)


@bp.route('/battles', methods=['POST'])
@require_auth(scope='battles:write')
def create_battles():
    try:
        idempotency_key = request.headers.get(
            'Idempotency-Key', '').strip()
        if not _IDEMPOTENCY_KEY_RE.match(idempotency_key):
            _fail('idempotency_key_required',
                  'Idempotency-Key header is required '
                  '(8-128 chars: letters, digits, . _ : -)')
        data = request.get_json(silent=True)
        if not isinstance(data, dict):
            _fail('validation_error', 'JSON body required')
        if not data.get('robot_id'):
            _fail('validation_error', 'robot_id is required')
        robot_id = _uuid(data['robot_id'], 'robot_id')
        rounds = _int_field(
            data, 'rounds', 10, 1, agent_battles.max_rounds())

        # Replay short-circuit before rate limiting / robot lookups:
        # a retry of an accepted request must succeed even if the
        # robot has since changed, and must not spend anything.
        payload = {'robot_id': robot_id, 'rounds': rounds}
        opponent_id = data.get('opponent_id')
        ladder = data.get('ladder')
        if opponent_id and not ladder:
            payload['opponent_id'] = _uuid(opponent_id, 'opponent_id')
        elif ladder and not opponent_id:
            payload['ladder'] = ladder
            payload['sample'] = _int_field(
                data, 'sample', 10, 1, MAX_SAMPLE)
        request_fingerprint = agent_battles.fingerprint(payload)
        # Battles the caller asked for: 1 for a named opponent,
        # `sample` for a ladder. Enqueued can be fewer (ineligible
        # sampled opponents filtered, or a partial enqueue failure);
        # that is signalled, never silent.
        requested = payload.get('sample', 1)
        existing = agent_battles.find_idempotent(
            g.current_user_id, idempotency_key)
        if existing:
            if any(row.request_fingerprint != request_fingerprint
                   for row in existing):
                _fail('idempotency_conflict',
                      'Idempotency-Key was already used for a '
                      'different request', status=409)
            agent_battles.expire_stale_pending()
            return jsonify(
                battles=[row.to_dict(
                    status=agent_battles.battle_status(row.battle_id))
                    for row in existing],
                budget=agent_battles.budget_snapshot(g.current_user_id),
                requested=requested,
                enqueued=len(existing),
                partial=len(existing) < requested,
                idempotent_replay=True), 200

        _check_request_rate_limit()
        robots = _robots_by_id([robot_id])
        robot = robots.get(robot_id)
        if robot is None:
            _fail('robot_not_found',
                  f'robot {robot_id} not found', status=404)
        if robot.get('owner_id') != str(g.current_user_id) \
                and g.current_role != 'admin':
            _fail('robot_not_owned',
                  'agent battles can only be requested for your '
                  'own robot', status=403)
        opponents, _ = _resolve_opponents(data, robot_id)
        rows, replayed, failed = agent_battles.create_agent_battles(
            owner_id=g.current_user_id,
            robot=robot,
            opponents=opponents,
            rounds=rounds,
            idempotency_key=idempotency_key,
            request_fingerprint=request_fingerprint,
            producer=championship_message_sender,
        )
        return jsonify(
            battles=[row.to_dict(
                status=agent_battles.battle_status(row.battle_id))
                for row in rows],
            budget=agent_battles.budget_snapshot(g.current_user_id),
            requested=requested,
            enqueued=len(rows),
            partial=len(rows) < requested,
            failed_to_enqueue=failed,
            idempotent_replay=replayed), 200 if replayed else 201
    except AgentBattleError as error:
        return _error(error)


@bp.route('/battles/<battle_id>', methods=['GET'])
@require_auth(scope='battles:read')
def get_battle(battle_id):
    try:
        battle_id = _uuid(battle_id, 'battle_id',
                          code='battle_not_found')
    except AgentBattleError:
        return _error(AgentBattleError(
            'battle_not_found', 'battle not found', status=404))
    # Expire on read: polling a lost battle flips it to failed
    # after the expiry window instead of pending forever.
    agent_battles.expire_stale_pending()
    row = agent_battles.get_agent_battle(battle_id)
    if row is None or (row.owner_id != str(g.current_user_id)
                       and g.current_role != 'admin'):
        # Owner-only; indistinguishable from missing for others.
        return _error(AgentBattleError(
            'battle_not_found', 'battle not found', status=404))
    record = get_battle_result(battle_id) or {}
    body = row.to_dict(status=record.get('status'))
    body.update({
        'robot_name': record.get('robot_1_name'),
        'opponent_name': record.get('robot_2_name'),
        'score': record.get('score_1'),
        'opponent_score': record.get('score_2'),
        'result': record.get('result_1'),
        'opponent_result': record.get('result_2'),
        'finished_at': record.get('finished_at'),
    })
    return jsonify(body)


@bp.route('/budget', methods=['GET'])
@require_auth(scope='battles:read')
def get_budget():
    return jsonify(agent_battles.budget_snapshot(g.current_user_id))


@bp.route('/openapi.json', methods=['GET'])
def openapi():
    return jsonify(_openapi_spec())


def _openapi_spec():
    # Canonical paths are the /api/v1 aliases the CLI pins (the
    # unversioned routes exist too, but agents should pin v1).
    error = {
        'type': 'object',
        'properties': {
            'error': {
                'type': 'object',
                'properties': {
                    'code': {
                        'type': 'string',
                        'description': (
                            'Stable machine-readable code; parse '
                            'this, not the message. One of: '
                            'unauthorized, api_key_scope_required, '
                            'validation_error, '
                            'idempotency_key_required, '
                            'idempotency_conflict, robot_not_found, '
                            'robot_not_owned, robot_not_ready, '
                            'opponent_not_allowed, '
                            'opponent_not_ready, ladder_not_found, '
                            'no_opponents_available, '
                            'battle_not_found, budget_exceeded, '
                            'rate_limited, battle_queue_unavailable, '
                            'account_service_unavailable, '
                            'auth_not_configured.')},
                    'message': {'type': 'string'},
                    'retry_after': {
                        'type': 'integer',
                        'description': (
                            'Seconds to wait before retrying '
                            '(budget/rate/queue errors); also sent '
                            'as the Retry-After header.')},
                },
                'required': ['code', 'message'],
            },
        },
        'required': ['error'],
    }
    error_response = {
        'description': 'Error with a stable code (see code enum)',
        'content': {'application/json': {'schema': error}},
    }
    battle = {
        'type': 'object',
        'properties': {
            'battle_id': {'type': 'string', 'format': 'uuid'},
            'owner_id': {'type': 'string', 'format': 'uuid'},
            'robot_id': {'type': 'string', 'format': 'uuid'},
            'opponent_id': {'type': 'string', 'format': 'uuid'},
            'rounds': {'type': 'integer'},
            'status': {
                'type': 'string',
                'nullable': True,
                'enum': ['pending', 'finished', 'failed', None]},
            'created_at': {'type': 'string', 'nullable': True},
            'robot_name': {'type': 'string', 'nullable': True},
            'opponent_name': {'type': 'string', 'nullable': True},
            'score': {'type': 'number', 'nullable': True},
            'opponent_score': {'type': 'number', 'nullable': True},
            'result': {'type': 'string', 'nullable': True},
            'opponent_result': {'type': 'string', 'nullable': True},
            'finished_at': {'type': 'string', 'nullable': True},
        },
        'required': ['battle_id', 'robot_id', 'opponent_id',
                     'rounds', 'status'],
    }
    meter = {
        'type': 'object',
        'properties': {
            'limit': {'type': 'integer'},
            'used': {'type': 'integer'},
            'remaining': {'type': 'integer'},
        },
        'required': ['limit', 'used', 'remaining'],
    }
    budget = {
        'type': 'object',
        'properties': {
            'date': {'type': 'string', 'format': 'date'},
            'resets_at': {'type': 'string', 'format': 'date-time'},
            'battles': meter,
            'rounds': meter,
            'pending': {
                'type': 'object',
                'properties': {
                    'limit': {'type': 'integer'},
                    'used': {'type': 'integer'},
                    'remaining': {'type': 'integer'},
                    'global_limit': {'type': 'integer'},
                    'global_used': {'type': 'integer'},
                },
            },
            'max_rounds_per_battle': {'type': 'integer'},
        },
        'required': ['date', 'resets_at', 'battles', 'rounds',
                     'pending', 'max_rounds_per_battle'],
    }
    return {
        'openapi': '3.0.3',
        'info': {
            'title': 'Robocode Championship agent battle API',
            'version': '1',
            'description': (
                'Request battles for your own robot against a named '
                'opponent or a public-ladder sample, charged to a '
                'per-account daily budget. Agent battles count for '
                'no ladder. Authenticate with a Bearer JWT or an '
                'X-Api-Key carrying battles:read / battles:write '
                'scope (battle scopes are never in the default key '
                'set). Robot upload/list and public ladder '
                'standings live on robot-service and '
                '/public-ladders; see docs/agents.md.'),
        },
        'paths': {
            '/api/v1/battles': {
                'post': {
                    'summary': 'Request agent battle(s)',
                    'parameters': [{
                        'name': 'Idempotency-Key',
                        'in': 'header',
                        'required': True,
                        'schema': {
                            'type': 'string',
                            'pattern': r'^[A-Za-z0-9._:-]{8,128}$'},
                        'description': (
                            'Retries with the same key and body '
                            'return the original battles (200, '
                            'idempotent_replay: true) without '
                            'charging budget again; the same key '
                            'with a different body is 409 '
                            'idempotency_conflict.'),
                    }],
                    'requestBody': {
                        'required': True,
                        'content': {'application/json': {'schema': {
                            'type': 'object',
                            'required': ['robot_id'],
                            'description': (
                                'Exactly one of opponent_id or '
                                'ladder. The robot must be yours '
                                'with an active version; opponents '
                                'who opted out of private battles '
                                'are refused unless you own them.'),
                            'properties': {
                                'robot_id': {
                                    'type': 'string',
                                    'format': 'uuid'},
                                'opponent_id': {
                                    'type': 'string',
                                    'format': 'uuid'},
                                'ladder': {
                                    'type': 'string',
                                    'enum': list(
                                        public_ladders.LADDERS)},
                                'sample': {
                                    'type': 'integer',
                                    'minimum': 1,
                                    'maximum': MAX_SAMPLE,
                                    'default': 10},
                                'rounds': {
                                    'type': 'integer',
                                    'minimum': 1,
                                    'maximum':
                                        agent_battles.max_rounds(),
                                    'default': 10},
                            },
                        }}},
                    },
                    'responses': {
                        '201': {
                            'description': (
                                'Battles enqueued. requested/'
                                'enqueued/partial signal when '
                                'fewer battles than asked for '
                                'were enqueued (ineligible '
                                'sampled opponents or '
                                'failed_to_enqueue queue emit '
                                'failures, uncharged).'),
                            'content': {'application/json': {
                                'schema': {
                                    'type': 'object',
                                    'properties': {
                                        'battles': {
                                            'type': 'array',
                                            'items': battle},
                                        'budget': budget,
                                        'requested': {
                                            'type': 'integer'},
                                        'enqueued': {
                                            'type': 'integer'},
                                        'partial': {
                                            'type': 'boolean'},
                                        'failed_to_enqueue': {
                                            'type': 'integer',
                                            'description': (
                                                'Fresh requests '
                                                'only; absent on '
                                                'idempotent '
                                                'replay.')},
                                        'idempotent_replay': {
                                            'type': 'boolean'},
                                    },
                                    'required': [
                                        'battles', 'budget',
                                        'requested', 'enqueued',
                                        'partial',
                                        'idempotent_replay'],
                                }}}},
                        '200': {'description':
                                'Idempotent replay of the original '
                                'request (same body shape as 201, '
                                'without failed_to_enqueue)'},
                        '400': error_response,
                        '401': error_response,
                        '403': error_response,
                        '404': error_response,
                        '409': error_response,
                        '429': error_response,
                        '503': error_response,
                    },
                },
            },
            '/api/v1/battles/{battle_id}': {
                'get': {
                    'summary': 'Agent battle status/result (owner '
                               'only; others get 404)',
                    'parameters': [{
                        'name': 'battle_id', 'in': 'path',
                        'required': True,
                        'schema': {'type': 'string',
                                   'format': 'uuid'},
                    }],
                    'responses': {
                        '200': {'description': 'Battle',
                                'content': {'application/json': {
                                    'schema': battle}}},
                        '401': error_response,
                        '403': error_response,
                        '404': error_response,
                        '503': error_response,
                    },
                },
            },
            '/api/v1/budget': {
                'get': {
                    'summary': 'Remaining daily battle budget',
                    'responses': {
                        '200': {'description': 'Budget snapshot',
                                'content': {'application/json': {
                                    'schema': budget}}},
                        '401': error_response,
                        '403': error_response,
                        '503': error_response,
                    },
                },
            },
        },
        'components': {
            'securitySchemes': {
                'ApiKeyAuth': {
                    'type': 'apiKey', 'in': 'header',
                    'name': 'X-Api-Key',
                    'description': 'Per-user API key with '
                                   'battles:read/battles:write '
                                   'scope'},
                'BearerAuth': {
                    'type': 'http', 'scheme': 'bearer'},
            },
        },
        'security': [{'ApiKeyAuth': []}, {'BearerAuth': []}],
    }
