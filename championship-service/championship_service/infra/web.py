from flask import jsonify


def init_web(app):
    from championship_service.api import championship_api, public_ladders_api
    app.register_blueprint(championship_api.bp)
    app.register_blueprint(championship_api.battle_bp)
    app.register_blueprint(public_ladders_api.bp)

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
