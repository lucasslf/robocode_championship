#!/bin/sh
# Build TemplateBot_1.0.jar (JDK 21; the battle engine runs
# Java 21 and the upload scanner accepts up to that).
#
# The robocode API classes are compile-time only and are NOT
# packaged into the robot jar. Point ROBOCODE_API_JAR at a
# robocode API jar, or build inside a robocode_championship
# checkout: this script searches parent directories for
# battle-engine/ (so it works from templates/robot/, from a
# `robot init` scaffold at the repo root, or nested deeper).
set -e
cd "$(dirname "$0")"

NAME=TemplateBot
PACKAGE_PATH=agent
OUT=build/classes
API_OUT=build/api-classes
mkdir -p "$OUT" "$API_OUT"

if [ -n "$ROBOCODE_API_JAR" ]; then
    API_CP="$ROBOCODE_API_JAR"
else
    API_SRC=""
    dir="$(pwd)"
    while [ "$dir" != "/" ]; do
        if [ -d "$dir/battle-engine/src/main/java/robocode" ]; then
            API_SRC="$dir/battle-engine/src/main/java/robocode"
            break
        fi
        dir="$(dirname "$dir")"
    done
    if [ -z "$API_SRC" ]; then
        echo "error: robocode API not found." >&2
        echo "set ROBOCODE_API_JAR=/path/to/robocode-api.jar, or" >&2
        echo "build inside a robocode_championship checkout" >&2
        echo "(a parent directory containing battle-engine/)." >&2
        exit 1
    fi
    find "$API_SRC" -name '*.java' > build/api-sources.txt
    javac --release 21 -d "$API_OUT" @build/api-sources.txt
    API_CP="$API_OUT"
fi

javac --release 21 -cp "$API_CP" -d "$OUT" \
    "src/main/java/$PACKAGE_PATH/$NAME.java"
cp "src/main/resources/$PACKAGE_PATH/$NAME.properties" \
    "$OUT/$PACKAGE_PATH/"
jar --create --file "${NAME}_1.0.jar" -C "$OUT" .
echo "${NAME}_1.0.jar"
