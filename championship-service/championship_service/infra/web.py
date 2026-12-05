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
        from championship_service.infra import kafka
        listener = kafka.active_listener
        consumer = listener.health_snapshot() if listener else None
        alive = bool(consumer and consumer['alive'])
        return jsonify({
            'status': 'ok' if alive else 'consumer_down',
            'consumer': consumer,
        }), 200 if alive else 503
