#!/bin/sh
# Fetch the pinned battle-engine release jar and verify its SHA-256.
# The engine lives in lucasslf/battle-engine (extracted 2026-12-06);
# this ladder pins an exact version. Upgrading = bump VERSION and
# SHA256 here (and the version in battle-service/pom.xml) in a PR.
# Usage: sh scripts/fetch-battle-engine.sh [dest-path]
set -eu

VERSION=1.0.0
SHA256=12f73e01b3b01a9e38a3bfc5b8560b76582e5a46ea5a7ecee0ab3a5cdc4edb1b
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
