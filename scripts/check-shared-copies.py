#!/usr/bin/env python3
"""Guard against drift in modules duplicated across the two Python
services (#163).

championship-service and robot-service each carry their own copy of
a few infra modules (no shared package yet). A fix applied to one
copy and not the other is a silent bug, so CI fails when the copies
diverge. When editing one, copy it over the other in the same PR.
"""
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SERVICES = (
    ROOT / 'championship-service' / 'championship_service',
    ROOT / 'robot-service' / 'robot_service',
)
SHARED = (
    'infra/errors.py',
    'infra/event_signing.py',
    'infra/migrate.py',
    'infra/rate_limit.py',
    'utils/serializer.py',
)


def main():
    drifted = []
    for relative in SHARED:
        copies = [(svc / relative).read_bytes() for svc in SERVICES]
        if copies[0] != copies[1]:
            drifted.append(relative)
    if drifted:
        print('Shared module copies have drifted:')
        for relative in drifted:
            print(f'  {relative}')
        print('Copy the edited file over the other service '
              'in the same PR.')
        return 1
    print(f'{len(SHARED)} shared module copies identical')
    return 0


if __name__ == '__main__':
    sys.exit(main())
