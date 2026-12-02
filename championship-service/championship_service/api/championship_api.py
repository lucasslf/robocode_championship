import logging
from uuid import uuid4, UUID

from flask import Blueprint, g, jsonify, request, Response, current_app
from werkzeug.exceptions import HTTPException

from championship_service.data.events import ChampionshipEvent
from championship_service.domain import results
from championship_service.domain.championship import Championship, ChampionshipEventRepository
from championship_service.infra.auth import require_auth
from championship_service.infra.kafka import (
    championship_event_one_time_consumer_factory,
    championship_message_sender,
)
from championship_service.utils import serializer

bp = Blueprint('championship', __name__, url_prefix='/championship')
battle_bp = Blueprint('battle', __name__, url_prefix='/battle')

logger = logging.getLogger(__name__)


def _repo():
    return ChampionshipEventRepository(
        championship_event_one_time_consumer_factory(),
        championship_message_sender,
    )


def _bad_request(e):
    logger.error(str(e))
    raise HTTPException(
        description=str(e),
        response=Response(status=400, response=str(e)),
    )


def _visible(championship):
    """Guest visibility: public only. Slice 5 adds owner/participant
    access for private championships; until then private rows (none are
    created yet) are indistinguishable from missing ones."""
    return championship is not None and \
        championship.get('visibility', results.VISIBILITY_PUBLIC) == \
        results.VISIBILITY_PUBLIC


@bp.route('/', methods=['GET'])
def list_championships():
    """Public championships, newest activity first (guest-readable)."""
    return jsonify(results.list_championships())


@bp.route('/', methods=['POST'])
@require_auth
def root():
    data = request.get_json(silent=True) or {}
    try:
        _validate_new_data(data)
        robots = list(map(UUID, data['robots']))
        championship_id = uuid4()
        c = Championship.create(
            championship_id=championship_id,
            championship_name=data['name'],
            robots=robots,
        )
        _repo().save(c)
        # Project immediately so list/detail work before the listener
        # consumes our own ChampionshipCreated event.
        results.record_championship_event(
            c.events[0],
            owner_id=getattr(g, 'current_user_id', None),
            visibility=results.VISIBILITY_PUBLIC,
        )
        return json_response(c.current_state)
    except HTTPException:
        raise
    except Exception as e:
        _bad_request(e)


@bp.route('/<championship_id>/start', methods=['POST'])
@require_auth
def start_championship(championship_id):
    try:
        repo = _repo()
        championship = repo.get(championship_id)
        championship.start()
        repo.save(championship)
        results.record_event(championship.events[-1])
        return json_response(championship.current_state)
    except HTTPException:
        raise
    except Exception as e:
        _bad_request(e)


@bp.route('/<championship_id>', methods=['GET'])
def championship_by_id(championship_id):
    projection = results.get_championship(championship_id)
    if projection is not None:
        if not _visible(projection):
            return jsonify(error='championship not found'), 404
        return jsonify(projection)
    # Fall back to the Kafka event store for championships that predate
    # the results projection.
    championship = _repo().get(championship_id)
    if championship.current_state.status == 'transient':
        return jsonify(error='championship not found'), 404
    return json_response(championship.current_state)


@bp.route('/<championship_id>', methods=['DELETE'])
@require_auth
def delete_championship(championship_id):
    try:
        deleted_id = UUID(str(championship_id))
    except ValueError:
        return jsonify(error='championship not found'), 404
    repo = _repo()
    championship = repo.get(championship_id)
    championship.delete()
    repo.save(championship)
    results.record_event(
        ChampionshipEvent.championship_deleted(deleted_id)
    )
    return '', 204


@bp.route('/<championship_id>/results', methods=['GET'])
def championship_results(championship_id):
    """Championship + battle results + standings (issue #2)."""
    payload = results.championship_results(championship_id)
    if payload is None or not _visible(payload['championship']):
        return jsonify(error='championship not found'), 404
    return jsonify(payload)


@bp.route('/<championship_id>/standings', methods=['GET'])
def championship_standings(championship_id):
    payload = results.championship_results(championship_id)
    if payload is None or not _visible(payload['championship']):
        return jsonify(error='championship not found'), 404
    return jsonify(payload['standings'])


@bp.route('/battles/<battle_id>', methods=['GET'])
@battle_bp.route('/<battle_id>', methods=['GET'])
def battle_result(battle_id):
    """Single battle result query (issue #10)."""
    record = results.get_battle_result(battle_id)
    if record is None:
        return jsonify(error='battle not found'), 404
    championship = results.get_championship(record['championship_id'])
    if championship is not None and not _visible(championship):
        return jsonify(error='battle not found'), 404
    return jsonify(record)


def _validate_new_data(data):
    required_fields = ['name', 'robots']
    errors = []
    for field in required_fields:
        if field not in data:
            logger.info(f'{field} was not passed.')
            errors.append(f'{field} is required.\n')

    if 'robots' in data and len(data['robots']) < 2:
        logger.info('Only one Robot was passed.')
        errors.append('A championship needs at least two robots to start.')

    visibility = data.get('visibility', results.VISIBILITY_PUBLIC)
    if visibility != results.VISIBILITY_PUBLIC:
        # Private championships arrive with slice 5; refuse rather than
        # create something guests could read.
        errors.append('Only public championships are supported for now.')

    if errors:
        raise Exception(''.join(errors))


def json_response(data):
    return current_app.response_class(
        serializer.dumps(data) + "\n",
        mimetype=current_app.json.mimetype,
    )
