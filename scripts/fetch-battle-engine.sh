#!/bin/sh
# Fetch the pinned battle-engine release jar and verify its SHA-256.
# The engine lives in lucasslf/battle-engine (extracted 2026-12-06);
# this ladder pins an exact version. Upgrading = bump VERSION and
# SHA256 here and every other copy in the same PR;
# scripts/check-engine-version.py (run in CI) lists and guards them.
#
# After the checksum passes, build-provenance attestation is
# verified when possible (#248): if the GitHub CLI is available,
# `gh attestation verify` runs against the engine repo. That is
# best-effort for now -- the engine may not publish attestations
# yet, and gh may be unauthenticated (e.g. inside the Docker build,
# where gh is absent entirely) -- so a failed/unavailable check
# warns on stderr and the pinned SHA-256 remains the gate. Set
# BATTLE_ENGINE_REQUIRE_ATTESTATION=1 to make attestation failure
# fatal (once the engine publishes provenance), or
# BATTLE_ENGINE_SKIP_ATTESTATION=1 to skip the attempt.
# Usage: sh scripts/fetch-battle-engine.sh [dest-path]
set -eu

VERSION=1.1.2
SHA256=df15ffd95568a2ed4db79a155cdc9e7e3670e0e101f213eeca64bb5a91f654e7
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

# Best-effort provenance check (#248); see header. Never let a
# missing gh / missing attestation / missing auth break a fetch
# whose pinned checksum already verified, unless required.
if [ "${BATTLE_ENGINE_SKIP_ATTESTATION:-}" != "1" ]; then
    if command -v gh >/dev/null 2>&1; then
        if gh attestation verify "$tmp" \
                --repo lucasslf/battle-engine >/dev/null 2>&1; then
            echo "battle-engine ${VERSION}: attestation verified" >&2
        elif [ "${BATTLE_ENGINE_REQUIRE_ATTESTATION:-}" = "1" ]; then
            echo "error: battle-engine ${VERSION} attestation" \
                "verification failed (required)" >&2
            exit 1
        else
            echo "warning: battle-engine ${VERSION} attestation" \
                "not verified (none published, or gh" \
                "unauthenticated); pinned SHA-256 checked" >&2
        fi
    elif [ "${BATTLE_ENGINE_REQUIRE_ATTESTATION:-}" = "1" ]; then
        echo "error: BATTLE_ENGINE_REQUIRE_ATTESTATION=1 but gh" \
            "is not available" >&2
        exit 1
    fi
fi

mv "$tmp" "$DEST"
trap - EXIT
echo "$DEST"
