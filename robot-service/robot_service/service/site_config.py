"""Public site configuration published to the web tier.

The support contact is the claim/correction/takedown channel for
legacy robots (docs/unclaimed-legacy.md) and the support/abuse
contact in docs/public-launch-checklist.md section 7. It is a
placeholder until the operator sets SUPPORT_CONTACT in the host
environment: unset or malformed means "not published yet", never a
fabricated address. Only an email address or an https URL is
accepted, so the web tier can link it safely.
"""

import logging
import os
import re

logger = logging.getLogger(__name__)

_EMAIL = re.compile(r'^[^@\s<>\"\']+@[^@\s<>\"\']+\.[^@\s<>\"\']+$')
_HTTPS_URL = re.compile(r'^https://[^\s<>\"\']+$')
MAX_SUPPORT_CONTACT_LENGTH = 200


def support_contact():
    """Configured SUPPORT_CONTACT (email or https URL), else None.

    Read per call so the environment is the single source of truth
    for both this endpoint and the web UI. A malformed value fails
    closed to None (unpublished) instead of publishing junk.
    """
    raw = os.environ.get('SUPPORT_CONTACT', '')
    value = raw.strip()
    if not value:
        return None
    if len(value) > MAX_SUPPORT_CONTACT_LENGTH or not (
            _EMAIL.match(value) or _HTTPS_URL.match(value)):
        logger.warning(
            'Ignoring invalid SUPPORT_CONTACT; it must be an email '
            'address or an https URL, so no contact is published')
        return None
    return value
