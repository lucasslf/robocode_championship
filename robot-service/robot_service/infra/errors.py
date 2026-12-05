"""Typed API error taxonomy + security headers (issue #99).

Client-facing errors carry a safe message, HTTP status and stable
code. Anything unexpected is logged with traceback server-side and
returned as a generic 500 — exception text never reaches clients.
"""
import logging

from flask import jsonify
from werkzeug.exceptions import HTTPException

logger = logging.getLogger(__name__)

SECURITY_HEADERS = {
    'X-Content-Type-Options': 'nosniff',
    'X-Frame-Options': 'DENY',
    'Referrer-Policy': 'no-referrer',
    'Content-Security-Policy': "default-src 'none'; frame-ancestors 'none'",
    'Cache-Control': 'no-store',
}


class ApiError(Exception):
    status = 400
    code = 'bad_request'

    def __init__(self, message, status=None, code=None, retry_after=None):
        super().__init__(message)
        self.message = message
        if status is not None:
            self.status = status
        if code is not None:
            self.code = code
        self.retry_after = retry_after


class ValidationError(ApiError):
    status = 400
    code = 'validation_error'


class UnauthorizedError(ApiError):
    status = 401
    code = 'unauthorized'


class ForbiddenError(ApiError):
    status = 403
    code = 'forbidden'


class NotFoundError(ApiError):
    status = 404
    code = 'not_found'


class ConflictError(ApiError):
    status = 409
    code = 'conflict'


class RateLimitError(ApiError):
    status = 429
    code = 'rate_limited'


class InternalError(ApiError):
    status = 500
    code = 'internal_error'

    def __init__(self, message='internal server error', **kw):
        super().__init__(message, **kw)


def _response(error):
    resp = jsonify(error=error.message, code=error.code)
    resp.status_code = error.status
    if getattr(error, 'retry_after', None):
        resp.headers['Retry-After'] = str(error.retry_after)
    return resp


def install_error_handlers(app):
    @app.errorhandler(ApiError)
    def handle_api_error(error):
        if error.status >= 500:
            logger.exception('api error: %s', error.message)
        return _response(error)

    @app.errorhandler(HTTPException)
    def handle_http_error(error):
        # 4xx descriptions are framework-generated and safe; never
        # reflect 5xx detail.
        if error.code and error.code < 500:
            return _response(ApiError(
                error.description or error.name,
                status=error.code, code='http_error'))
        logger.exception('http error %s', error.code)
        return _response(InternalError())

    @app.errorhandler(Exception)
    def handle_unexpected(error):
        logger.exception('unhandled error')
        return _response(InternalError())

    @app.after_request
    def security_headers(response):
        for name, value in SECURITY_HEADERS.items():
            # Don't clobber deliberate caching (standings/replay).
            if name == 'Cache-Control' and 'Cache-Control' in response.headers:
                continue
            response.headers.setdefault(name, value)
        return response
