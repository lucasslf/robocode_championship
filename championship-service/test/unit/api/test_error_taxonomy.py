from flask import Flask

from championship_service.infra.errors import (
    ValidationError, install_error_handlers)


def _client():
    app = Flask(__name__)
    install_error_handlers(app)

    @app.route('/validate')
    def validate():
        raise ValidationError('name is required')

    @app.route('/boom')
    def boom():
        raise RuntimeError('secret internal detail /opt/robocode/.env')

    @app.route('/ok')
    def ok():
        return {'ok': True}

    return app.test_client()


def test_validation_error_is_typed_and_safe():
    resp = _client().get('/validate')
    assert resp.status_code == 400
    assert resp.get_json() == {
        'error': 'name is required', 'code': 'validation_error'}


def test_unexpected_error_never_leaks_exception_text():
    resp = _client().get('/boom')
    assert resp.status_code == 500
    assert b'secret internal detail' not in resp.data
    assert resp.get_json()['code'] == 'internal_error'


def test_security_headers_present():
    resp = _client().get('/ok')
    assert resp.headers['X-Content-Type-Options'] == 'nosniff'
    assert resp.headers['X-Frame-Options'] == 'DENY'
    assert 'frame-ancestors' in resp.headers['Content-Security-Policy']
