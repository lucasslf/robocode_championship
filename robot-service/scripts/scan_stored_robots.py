#!/usr/bin/env python3
"""One-off backfill: scan every stored robot jar and report hits.

The upload-time scan (robot_service.infra.scanner) only gates *new*
uploads. Robots stored before the scan existed were never checked, so
run this to audit them.

Usage (from the robot-service directory):
    python scripts/scan_stored_robots.py [/path/to/upload/dir]

The upload directory defaults to the UPLOADED_ROBOTS_DEST environment
variable, or /var/files/. Every *.jar in the directory is scanned with
the same scanner used at upload time.

This script is read-only: it never deletes, moves or modifies anything.
A flagged jar is reported for a human to decide on — deleting or
disabling a stored robot is a separate decision, not part of this
script. Exits 0 when every jar is clean, 1 when any jar is flagged.
"""

import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from robot_service.infra.scanner import scan_jar_bytes  # noqa: E402


def main(argv):
    if len(argv) > 1:
        dest = argv[1]
    else:
        dest = os.environ.get('UPLOADED_ROBOTS_DEST', '/var/files/')
    if not os.path.isdir(dest):
        print(f'upload directory not found: {dest}')
        return 1

    flagged = 0
    checked = 0
    for name in sorted(os.listdir(dest)):
        if not name.endswith('.jar'):
            continue
        path = os.path.join(dest, name)
        if not os.path.isfile(path):
            continue
        checked += 1
        with open(path, 'rb') as handle:
            findings = scan_jar_bytes(handle.read())
        if findings:
            flagged += 1
            print(f'REJECT {name}:')
            for finding in findings:
                print(f'    - {finding}')
        else:
            print(f'OK {name}')

    print(f'{checked} jar(s) scanned, {flagged} flagged')
    return 1 if flagged else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
