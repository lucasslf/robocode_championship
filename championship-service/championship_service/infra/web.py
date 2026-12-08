import os

from flask import jsonify


def init_web(app):
    from championship_service.infra.errors import install_error_handlers
    install_error_handlers(app)
    # JSON-only API: cap request bodies (security review #6/#11).
    try:
        app.config['MAX_CONTENT_LENGTH'] = int(os.environ.get(
            'MAX_REQUEST_BYTES', 256 * 1024))
    except ValueError:
        app.config['MAX_CONTENT_LENGTH'] = 256 * 1024
    from championship_service.api import (
        agent_api, championship_api, public_ladders_api)
    app.register_blueprint(championship_api.bp)
    app.register_blueprint(championship_api.battle_bp)
    app.register_blueprint(public_ladders_api.bp)
    # Agent battle API (docs/agentic-cli.md); /api/v1 alias so
    # agents/CLI can pin a version.
    app.register_blueprint(agent_api.bp)
    app.register_blueprint(
        agent_api.bp, url_prefix='/api/v1', name='agent_api_v1')

    @app.route('/health', methods=['GET'])
    def health():
        # Consumer liveness (adversarial review 2026-12-04): a dead
        # Kafka listener used to freeze standings while HTTP stayed
        # 200. 503 when the supervised consumer thread is not alive.
        # Battle progress: pending battles aging while finishes
        # stop (runner stall / phantom pendings after a deploy)
        # also 503, so the host monitor's service_health check
        # alerts instead of the ladder silently freezing.
        from championship_service.infra import kafka
        listener = kafka.active_listener
        consumer = listener.health_snapshot() if listener else None
        alive = bool(consumer and consumer['alive'])
        try:
            from championship_service.domain.results import (
                battle_progress_snapshot)
            progress = battle_progress_snapshot()
        except Exception:
            app.logger.exception('battle progress health failed')
            progress = {'status': 'unknown'}
        # Dead letters (#252): a poison message dropped recently
        # (e.g. a BattleFinished that never landed) 503s so the
        # host monitor alerts; older rows stay visible in the
        # body without alerting forever.
        try:
            from championship_service.domain.dead_letter import (
                dead_letter_snapshot)
            dead_letter = dead_letter_snapshot()
        except Exception:
            app.logger.exception('dead letter health failed')
            dead_letter = {'total': None, 'recent': 0}
        if not alive:
            status, code = 'consumer_down', 503
        elif progress['status'] == 'stall':
            status, code = 'battle_stall', 503
        elif progress['status'] == 'unknown':
            status, code = 'progress_unknown', 503
        elif dead_letter.get('recent'):
            status, code = 'dead_letter', 503
        else:
            status, code = 'ok', 200
        return jsonify({
            'status': status,
            'consumer': consumer,
            'battle_progress': progress,
            'dead_letter': dead_letter,
        }), code
