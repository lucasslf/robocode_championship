#!/bin/sh
# Build TemplateBot_1.0.jar (JDK 21; the battle engine runs
# Java 21 and the upload scanner accepts up to that).
#
# The robocode API classes are compile-time only and are NOT
# packaged into the robot jar. Point ROBOCODE_API_JAR at a
# battle-engine jar, or let this script download the pinned
# battle-engine release (lucasslf/battle-engine) and verify its
# SHA-256 checksum.
set -e
cd "$(dirname "$0")"

NAME=TemplateBot
PACKAGE_PATH=agent
OUT=build/classes
mkdir -p "$OUT"

if [ -n "$ROBOCODE_API_JAR" ]; then
    API_CP="$ROBOCODE_API_JAR"
else
    ENGINE_VERSION=1.0.0
    ENGINE_SHA256=12f73e01b3b01a9e38a3bfc5b8560b76582e5a46ea5a7ecee0ab3a5cdc4edb1b
    API_CP="build/battle-engine-${ENGINE_VERSION}.jar"
    if [ ! -f "$API_CP" ]; then
        url="https://github.com/lucasslf/battle-engine/releases/download/v${ENGINE_VERSION}/battle-engine-${ENGINE_VERSION}.jar"
        if command -v curl >/dev/null 2>&1; then
            curl -fsSL "$url" -o "$API_CP.tmp"
        else
            wget -q "$url" -O "$API_CP.tmp"
        fi
        if command -v sha256sum >/dev/null 2>&1; then
            actual=$(sha256sum "$API_CP.tmp" | cut -d' ' -f1)
        else
            actual=$(shasum -a 256 "$API_CP.tmp" | cut -d' ' -f1)
        fi
        if [ "$actual" != "$ENGINE_SHA256" ]; then
            echo "error: battle-engine checksum mismatch" >&2
            rm -f "$API_CP.tmp"
            exit 1
        fi
        mv "$API_CP.tmp" "$API_CP"
    fi
fi

javac --release 21 -cp "$API_CP" -d "$OUT" \
    "src/main/java/$PACKAGE_PATH/$NAME.java"
cp "src/main/resources/$PACKAGE_PATH/$NAME.properties" \
    "$OUT/$PACKAGE_PATH/"
# Package only the robot's own classes/resources, never the API jar.
jar --create --file "${NAME}_1.0.jar" -C "$OUT" "$PACKAGE_PATH"
echo "${NAME}_1.0.jar"
