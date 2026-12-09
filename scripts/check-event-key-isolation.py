#!/usr/bin/env python3
"""Guard Kafka event-signing key isolation (advisory F3).

Each producer must receive only its own Ed25519 private key;
everyone may receive the public-key ring. The old HMAC design
gave every service the full EVENT_SIGNING_KEYS ring, so any one
compromised service could forge another producer's events.

Stdlib-only text check over the compose files (no YAML dep):
splits each file into service blocks and asserts, per producer
service, that it references its own
EVENT_SIGNING_PRIVATE_KEY_<SERVICE> host variable and no other
producer's, that the base compose file carries no legacy
EVENT_SIGNING_KEYS ring at all, and that no non-producer service
references any private key. The prod override may still pass
the legacy ring during the explicitly-flagged transition
(EVENT_SIGNING_ALLOW_LEGACY_HMAC); private-key isolation is
asserted there too.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent

# Compose service -> host env suffix of its private key.
PRODUCERS = {
    'robot-service': 'ROBOT_SERVICE',
    'championship-service': 'CHAMPIONSHIP_SERVICE',
    'battle-runner': 'BATTLE_SERVICE',
}
PRIVATE_REF = re.compile(r'EVENT_SIGNING_PRIVATE_KEY_([A-Z_]+)')


def service_blocks(text):
    """{service_name: block_text} for a compose file's services."""
    blocks = {}
    current = None
    in_services = False
    for line in text.splitlines():
        if re.match(r'^services:\s*$', line):
            in_services = True
            continue
        if in_services and re.match(r'^[A-Za-z]', line):
            in_services = False
        if not in_services:
            continue
        match = re.match(r'^    ([A-Za-z0-9_-]+):\s*$', line)
        if match:
            current = match.group(1)
            blocks[current] = []
        elif current is not None:
            blocks[current].append(line)
    return {name: '\n'.join(lines) for name, lines in blocks.items()}


def check(path, allow_legacy_ring):
    problems = []
    blocks = service_blocks(path.read_text())
    for service, block in blocks.items():
        refs = set(PRIVATE_REF.findall(block))
        own = PRODUCERS.get(service)
        if own is None:
            if refs:
                problems.append(
                    f'{path.name}: {service} is not a producer but '
                    f'references private keys {sorted(refs)}')
            continue
        foreign = refs - {own}
        if foreign:
            problems.append(
                f'{path.name}: {service} references another '
                f"producer's private key {sorted(foreign)}")
        if own not in refs:
            problems.append(
                f'{path.name}: {service} does not reference its '
                f'own EVENT_SIGNING_PRIVATE_KEY_{own}')
        if not allow_legacy_ring and 'EVENT_SIGNING_KEYS' in block:
            problems.append(
                f'{path.name}: {service} receives the legacy '
                'EVENT_SIGNING_KEYS HMAC ring')
    for service in PRODUCERS:
        if service not in blocks:
            problems.append(f'{path.name}: no {service} service block')
    return problems


def main():
    problems = []
    problems += check(ROOT / 'docker-compose.yml',
                      allow_legacy_ring=False)
    problems += check(ROOT / 'docker-compose.prod.yml',
                      allow_legacy_ring=True)
    if problems:
        print('Event-signing key isolation violated:')
        for problem in problems:
            print(f'  {problem}')
        return 1
    print('event-signing private keys isolated per producer')
    return 0


if __name__ == '__main__':
    sys.exit(main())
