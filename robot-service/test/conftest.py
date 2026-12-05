import pytest

from robot_service.infra.rate_limit import reset_rate_limits


@pytest.fixture(autouse=True)
def _reset_rate_limits():
    # Rate-limit buckets are process-global by design (single-instance
    # v1); without a reset, logins in one test would count against the
    # next test's quota.
    reset_rate_limits()
    yield
    reset_rate_limits()


@pytest.fixture(autouse=True)
def _event_signing_keys(monkeypatch):
    # Issue #83: producers sign, consumers verify; tests use
    # throwaway keys for every service.
    monkeypatch.setenv('EVENT_SIGNING_KEYS', 'championship-service=test-championship-secret-0000,battle-service=test-battle-secret-0000000000,robot-service=test-robot-secret-00000000000')
    monkeypatch.setenv('EVENT_SIGNING_KEY_ID', 'robot-service')
    # Issue #103: DATABASE_URL required, no hardcoded fallback.
    monkeypatch.setenv('DATABASE_URL', 'sqlite://')
