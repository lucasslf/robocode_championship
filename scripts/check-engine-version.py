#!/usr/bin/env python3
"""Guard against battle-engine version drift (#248).

The pinned engine version (and, where present, its SHA-256) is
duplicated across the fetch script, the Maven pom, the Dockerfile,
CI, the CLI robot template and the agent-facing docs. Bumping one
copy and not the others ships a ladder whose pieces disagree about
which engine they run, so CI fails when any copy diverges from
scripts/fetch-battle-engine.sh (the canonical pin). When upgrading
the engine, update every file this script names in the same PR.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
VERSION = r'(\d+\.\d+\.\d+)'
SHA256 = r'([0-9a-f]{64})'

# (file, [(label, regex with one capture group, kind), ...])
# kind is 'version' or 'sha256'. Every pattern must match at least
# once and every match must equal the canonical pin, so a stale
# second mention in the same file is caught too.
COPIES = (
    ('battle-service/pom.xml', (
        ('pom dependency version',
         r'<artifactId>battle-engine</artifactId>\s*'
         r'<version>' + VERSION + r'</version>', 'version'),
    )),
    ('battle-service/Dockerfile', (
        ('Dockerfile comment',
         r'lucasslf:battle-engine:' + VERSION, 'version'),
        ('Dockerfile install-file version',
         r'-Dversion=' + VERSION, 'version'),
    )),
    ('.github/workflows/smoke-test.yml', (
        ('CI install-file version',
         r'-Dversion=' + VERSION, 'version'),
    )),
    ('cli/robocode.py', (
        ('CLI template ENGINE_VERSION',
         r'ENGINE_VERSION=' + VERSION, 'version'),
        ('CLI template ENGINE_SHA256',
         r'ENGINE_SHA256=' + SHA256, 'sha256'),
        ('CLI template battle-viewer version',
         r'battle-viewer-' + VERSION + r'\.jar', 'version'),
    )),
    ('web/public/llms.txt', (
        ('llms.txt battle-viewer version',
         r'battle-viewer-' + VERSION + r'\.jar', 'version'),
    )),
    # Further copies beyond the six named in #248; same rule.
    ('templates/robot/build.sh', (
        ('template ENGINE_VERSION',
         r'ENGINE_VERSION=' + VERSION, 'version'),
        ('template ENGINE_SHA256',
         r'ENGINE_SHA256=' + SHA256, 'sha256'),
    )),
    ('templates/robot/README.md', (
        ('template README battle-viewer version',
         r'battle-viewer-' + VERSION + r'\.jar', 'version'),
    )),
    ('docs/agents.md', (
        ('agents.md battle-viewer version',
         r'battle-viewer-' + VERSION + r'\.jar', 'version'),
    )),
    ('docs/agent-skill/SKILL.md', (
        ('agent skill battle-viewer version',
         r'battle-viewer-' + VERSION + r'\.jar', 'version'),
    )),
    ('README.md', (
        ('README install-file version',
         r'-DartifactId=battle-engine -Dversion=' + VERSION,
         'version'),
    )),
)


def canonical():
    text = (ROOT / 'scripts/fetch-battle-engine.sh').read_text()
    version = re.search(r'^VERSION=' + VERSION + r'$', text, re.M)
    sha256 = re.search(r'^SHA256=' + SHA256 + r'$', text, re.M)
    if not version or not sha256:
        print('scripts/fetch-battle-engine.sh: cannot read '
              'VERSION/SHA256 pin')
        return None
    return {'version': version.group(1), 'sha256': sha256.group(1)}


def main():
    pin = canonical()
    if pin is None:
        return 1
    problems = []
    checked = 0
    for relative, patterns in COPIES:
        text = (ROOT / relative).read_text()
        for label, pattern, kind in patterns:
            found = re.findall(pattern, text)
            if not found:
                problems.append(
                    f'{relative}: {label} not found '
                    f'(pattern no longer matches; update '
                    f'scripts/check-engine-version.py)')
                continue
            for value in found:
                checked += 1
                if value != pin[kind]:
                    problems.append(
                        f'{relative}: {label} is {value}, '
                        f'pin is {pin[kind]}')
    if problems:
        print('battle-engine pin has drifted (#248):')
        for problem in problems:
            print(f'  {problem}')
        print('Update every copy to match '
              'scripts/fetch-battle-engine.sh in the same PR.')
        return 1
    print(f"battle-engine {pin['version']} pin consistent "
          f'({checked} copies checked)')
    return 0


if __name__ == '__main__':
    sys.exit(main())
