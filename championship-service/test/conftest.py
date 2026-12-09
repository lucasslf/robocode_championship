import os

import pytest

from championship_service.auth_tokens import verify_token
from championship_service.api.public_ladders_api import (
    clear_standings_cache)
from championship_service.infra import robot_client
from championship_service.infra.rate_limit import reset_rate_limits


@pytest.fixture(autouse=True)
def fake_robot_service_current_user(monkeypatch):
    """Slice 8 re-checks accounts against robot-service on every
    authenticated request. In tests, answer from the token claims;
    individual tests monkeypatch get_current_user again to simulate
    deactivation, role changes, or outages."""
    def get_current_user(token):
        claims = verify_token(token, os.environ['AUTH_VERIFY_PUBLIC_KEY'])
        return {
            'id': claims.get('sub'),
            'username': claims.get('username'),
            'role': claims.get('role'),
        }

    monkeypatch.setattr(robot_client, 'get_current_user', get_current_user)


@pytest.fixture(autouse=True)
def _event_signing_keys(monkeypatch):
    # Issue #83/F3: producers sign, consumers verify.
    # F3: own Ed25519 private key only + public-key ring;
    # legacy HMAC explicitly off.
    monkeypatch.setenv('EVENT_SIGNING_PRIVATE_KEY',
                       'Y0KN1cE5ECLLP9UvB_NFgvFIMOf-jdgapWm7SAMDuD8')
    monkeypatch.setenv('EVENT_VERIFY_PUBLIC_KEYS',
                       'championship-service=-UpNiIplEoMmBeml6OJ94m6IsNeas2GziwFPap0GcbQ,battle-service=iNhAJHirWmbV2dUQzSisxOCuOk_7coF0-tPBkgawX7s,robot-service=lVGbjddBjFjMyqGknJgVErCEM-Y6jyi9V9h-_q6IH8A')
    monkeypatch.delenv('EVENT_SIGNING_KEYS', raising=False)
    monkeypatch.setenv('EVENT_SIGNING_ALLOW_LEGACY_HMAC',
                       'false')
    monkeypatch.setenv('EVENT_SIGNING_KEY_ID', 'championship-service')


@pytest.fixture(autouse=True)
def _reset_rate_limits_and_cache():
    # Rate-limit buckets and the standings cache are process-global
    # by design (single-instance v1); reset between tests.
    reset_rate_limits()
    clear_standings_cache()
    yield
    reset_rate_limits()
    clear_standings_cache()
