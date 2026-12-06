"""Battle-service HTTP client (recording existence checks).

Robot-details Watch links point at the latest battle per pairing;
retention protects those recordings, but a recording can still be
gone (protection budget exceeded, manual purge, pre-protection
prune). The details endpoint asks battle-service which of the
linked recordings still exist and hides the rest instead of
serving a dead Watch link. Stdlib urllib only — no new dependency.
"""

import http.client
import json
import logging
import os
import urllib.error
import urllib.request

logger = logging.getLogger(__name__)

# Battle-service caps one existence check; chunk above that.
_CHUNK_SIZE = 200
# Bound the response body (#162 pattern): the largest legitimate
# reply is one chunk of battle ids.
MAX_RESPONSE_BYTES = 256 * 1024


def _base_url():
    return os.environ.get(
        'BATTLE_SERVICE_URL', 'http://battle-service:8082').rstrip('/')


def existing_recordings(battle_ids):
    """Subset of battle_ids whose recording still exists.

    Returns None when battle-service cannot answer (unreachable,
    malformed reply): the caller fails open and keeps the links,
    because retention protection is the primary guarantee and
    hiding every Watch link during a battle-service outage would
    be worse than a possibly-dead link until it recovers.
    """
    wanted = list(dict.fromkeys(
        str(battle_id) for battle_id in battle_ids if battle_id))
    if not wanted:
        return set()
    existing = set()
    for start in range(0, len(wanted), _CHUNK_SIZE):
        chunk = wanted[start:start + _CHUNK_SIZE]
        body = json.dumps({'battle_ids': chunk}).encode()
        request = urllib.request.Request(
            f'{_base_url()}/battles/recordings/exists',
            data=body, method='POST',
            headers={'Accept': 'application/json',
                     'Content-Type': 'application/json'})
        try:
            with urllib.request.urlopen(request, timeout=3) as response:
                raw = response.read(MAX_RESPONSE_BYTES + 1)
            if len(raw) > MAX_RESPONSE_BYTES:
                raise ValueError('battle-service response too large')
            data = json.loads(raw.decode('utf-8'))
            found = data.get('existing_battle_ids') \
                if isinstance(data, dict) else None
            if not isinstance(found, list) or not all(
                    isinstance(item, str) for item in found):
                raise ValueError('malformed battle-service reply')
            existing.update(found)
        except (OSError, http.client.HTTPException, ValueError):
            logger.warning(
                'Recording existence check failed; keeping Watch links',
                exc_info=True)
            return None
    return existing
