#!/usr/bin/env python3
"""Print Ed25519 auth keys for .env (issue #94).

Usage:
  python3 scripts/auth-keys.py --generate
      New keypair: set AUTH_SIGNING_PRIVATE_KEY on robot-service
      only, AUTH_VERIFY_PUBLIC_KEY everywhere that verifies.
  AUTH_SECRET_KEY=... python3 scripts/auth-keys.py --from-secret
      Public key derived from the legacy secret robot-service
      already has, for migrating an existing deployment: set
      AUTH_VERIFY_PUBLIC_KEY to the printed value and remove
      AUTH_SECRET_KEY from every service except robot-service.

Requires the `cryptography` package (robot-service requirements).
"""

import argparse
import base64
import hashlib
import os
import secrets
import sys

from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
)
from cryptography.hazmat.primitives.serialization import (
    Encoding,
    PublicFormat,
)


def _b64(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b'=').decode()


def _public_b64(private_key) -> str:
    return _b64(private_key.public_key().public_bytes(
        Encoding.Raw, PublicFormat.Raw))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--generate', action='store_true')
    group.add_argument('--from-secret', action='store_true')
    args = parser.parse_args()

    if args.generate:
        seed = secrets.token_bytes(32)
        private_key = Ed25519PrivateKey.from_private_bytes(seed)
        print('AUTH_SIGNING_PRIVATE_KEY=' + _b64(seed))
        print('AUTH_VERIFY_PUBLIC_KEY=' + _public_b64(private_key))
        return
    secret = os.environ.get('AUTH_SECRET_KEY', '')
    if len(secret) < 32:
        sys.exit('AUTH_SECRET_KEY (min 32 chars) must be set')
    seed = hashlib.sha256(
        b'robocode-auth-ed25519-v1:' + secret.encode()).digest()
    private_key = Ed25519PrivateKey.from_private_bytes(seed)
    print('AUTH_VERIFY_PUBLIC_KEY=' + _public_b64(private_key))


if __name__ == '__main__':
    main()
