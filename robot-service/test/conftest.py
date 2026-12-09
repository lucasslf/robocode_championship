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
    # Issue #83/F3: producers sign, consumers verify.
    # F3: own Ed25519 private key only + public-key ring;
    # legacy HMAC explicitly off.
    monkeypatch.setenv('EVENT_SIGNING_PRIVATE_KEY',
                       '1xyTLIdN55vuZv_gSqXY3vTkYHasY4TgA5Yf6N_1fMU')
    monkeypatch.setenv('EVENT_VERIFY_PUBLIC_KEYS',
                       'championship-service=-UpNiIplEoMmBeml6OJ94m6IsNeas2GziwFPap0GcbQ,battle-service=iNhAJHirWmbV2dUQzSisxOCuOk_7coF0-tPBkgawX7s,robot-service=lVGbjddBjFjMyqGknJgVErCEM-Y6jyi9V9h-_q6IH8A')
    monkeypatch.delenv('EVENT_SIGNING_KEYS', raising=False)
    monkeypatch.setenv('EVENT_SIGNING_ALLOW_LEGACY_HMAC',
                       'false')
    monkeypatch.setenv('EVENT_SIGNING_KEY_ID', 'robot-service')
    # Issue #103: DATABASE_URL required, no hardcoded fallback.
    monkeypatch.setenv('DATABASE_URL', 'sqlite://')
