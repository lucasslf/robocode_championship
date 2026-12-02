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
