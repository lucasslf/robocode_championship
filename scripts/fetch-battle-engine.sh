#!/bin/sh
# Fetch the pinned battle-engine release jar and verify its SHA-256.
# The engine lives in lucasslf/battle-engine (extracted 2026-12-06);
# this ladder pins an exact version. Upgrading = bump VERSION and
# SHA256 here (and the version in battle-service/pom.xml) in a PR.
# Usage: sh scripts/fetch-battle-engine.sh [dest-path]
set -eu

VERSION=1.1.1
SHA256=a1bce2864ee818abc79e7b54b34e1efcc7ca3cb39dab69e3c653f9ebf839d030
URL="https://github.com/lucasslf/battle-engine/releases/download/v${VERSION}/battle-engine-${VERSION}.jar"
DEST="${1:-battle-engine-${VERSION}.jar}"

mkdir -p "$(dirname "$DEST")"
tmp="${DEST}.tmp.$$"
trap 'rm -f "$tmp"' EXIT
if command -v curl >/dev/null 2>&1; then
    curl -fsSL "$URL" -o "$tmp"
else
    wget -q "$URL" -O "$tmp"
fi

if command -v sha256sum >/dev/null 2>&1; then
    actual=$(sha256sum "$tmp" | cut -d' ' -f1)
else
    actual=$(shasum -a 256 "$tmp" | cut -d' ' -f1)
fi
if [ "$actual" != "$SHA256" ]; then
    echo "error: battle-engine ${VERSION} checksum mismatch" >&2
    echo "expected $SHA256" >&2
    echo "actual   $actual" >&2
    exit 1
fi
mv "$tmp" "$DEST"
trap - EXIT
echo "$DEST"
