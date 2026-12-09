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
    ENGINE_VERSION=1.2.0
    ENGINE_SHA256=d815e84ec23b6f2fdc5d19abdb54568c9db031a047f32d4edd1efc8f6b2f193b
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
