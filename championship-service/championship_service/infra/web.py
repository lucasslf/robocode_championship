import os


def init_web(app):
    # JSON-only API: cap request bodies (security review #6/#11).
    try:
        app.config['MAX_CONTENT_LENGTH'] = int(os.environ.get(
            'MAX_REQUEST_BYTES', 256 * 1024))
    except ValueError:
        app.config['MAX_CONTENT_LENGTH'] = 256 * 1024
    from championship_service.api import championship_api, public_ladders_api
    app.register_blueprint(championship_api.bp)
    app.register_blueprint(championship_api.battle_bp)
    app.register_blueprint(public_ladders_api.bp)
