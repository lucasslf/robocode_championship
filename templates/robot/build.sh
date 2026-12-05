#!/bin/sh
# Build TemplateBot_1.0.jar (JDK 21; the battle engine runs
# Java 21 and the upload scanner accepts up to that).
#
# The robocode API classes are compile-time only and are NOT
# packaged into the robot jar. Point ROBOCODE_API_JAR at a
# robocode API jar, or run inside a robocode_championship
# checkout, where ../../battle-engine carries the API sources.
set -e
cd "$(dirname "$0")"

NAME=TemplateBot
PACKAGE_PATH=agent
OUT=build/classes
API_OUT=build/api-classes
mkdir -p "$OUT" "$API_OUT"

if [ -n "$ROBOCODE_API_JAR" ]; then
    API_CP="$ROBOCODE_API_JAR"
elif [ -d ../../battle-engine/src/main/java/robocode ]; then
    find ../../battle-engine/src/main/java/robocode \
        -name '*.java' > build/api-sources.txt
    javac --release 21 -d "$API_OUT" @build/api-sources.txt
    API_CP="$API_OUT"
else
    echo "set ROBOCODE_API_JAR to a robocode API jar, or build" >&2
    echo "inside a robocode_championship checkout" >&2
    exit 1
fi

javac --release 21 -cp "$API_CP" -d "$OUT" \
    "src/main/java/$PACKAGE_PATH/$NAME.java"
cp "src/main/resources/$PACKAGE_PATH/$NAME.properties" \
    "$OUT/$PACKAGE_PATH/"
jar --create --file "${NAME}_1.0.jar" -C "$OUT" .
echo "${NAME}_1.0.jar"
