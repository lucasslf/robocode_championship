#!/usr/bin/env python3
"""Print Ed25519 Kafka event-signing keys for .env (advisory F3).

Usage:
  python3 scripts/event-signing-keys.py --generate

Prints one private key per producer plus the shared public-key
ring, as host .env lines. Compose maps each
EVENT_SIGNING_PRIVATE_KEY_<SERVICE> into only that service's
container (as EVENT_SIGNING_PRIVATE_KEY); EVENT_VERIFY_PUBLIC_KEYS
goes to every service and is not secret. Never give a service
another producer's private key -- that is the F3 flaw this
replaces. See README "EVENT_SIGNING_*" for the rollout steps,
including the legacy-HMAC transition flag.

Requires the `cryptography` package (service requirements).
"""

import argparse
import base64
import secrets

from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
)
from cryptography.hazmat.primitives.serialization import (
    Encoding,
    PublicFormat,
)

SERVICES = (
    ('championship-service', 'CHAMPIONSHIP_SERVICE'),
    ('battle-service', 'BATTLE_SERVICE'),
    ('robot-service', 'ROBOT_SERVICE'),
)


def _b64(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b'=').decode()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--generate', action='store_true',
                        required=True)
    parser.parse_args()

    public_ring = []
    for service, env_suffix in SERVICES:
        seed = secrets.token_bytes(32)
        private_key = Ed25519PrivateKey.from_private_bytes(seed)
        public = _b64(private_key.public_key().public_bytes(
            Encoding.Raw, PublicFormat.Raw))
        print(f'EVENT_SIGNING_PRIVATE_KEY_{env_suffix}={_b64(seed)}')
        public_ring.append(f'{service}={public}')
    print('EVENT_VERIFY_PUBLIC_KEYS=' + ','.join(public_ring))


if __name__ == '__main__':
    main()
