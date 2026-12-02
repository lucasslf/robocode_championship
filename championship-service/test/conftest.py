import os

import pytest

from championship_service.auth_tokens import verify_token
from championship_service.infra import robot_client


@pytest.fixture(autouse=True)
def fake_robot_service_current_user(monkeypatch):
    """Slice 8 re-checks accounts against robot-service on every
    authenticated request. In tests, answer from the token claims;
    individual tests monkeypatch get_current_user again to simulate
    deactivation, role changes, or outages."""
    def get_current_user(token):
        claims = verify_token(token, os.environ['AUTH_SECRET_KEY'])
        return {
            'id': claims.get('sub'),
            'username': claims.get('username'),
            'role': claims.get('role'),
        }

    monkeypatch.setattr(robot_client, 'get_current_user', get_current_user)
