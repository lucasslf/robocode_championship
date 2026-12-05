# syntax=docker/dockerfile:1

# Build stage: compile and package battle-service with Maven on JDK 21.
# (The repo's mvnw wrapper is broken — it was committed without its .mvn
# files — so the build uses the Maven from the base image instead.)
#
# The build context is the REPO ROOT (see docker-compose.yml): the
# engine lives in battle-engine/ and must be installed into the local
# Maven repo first, because battle-service depends on the
# lucasslf:battle-engine:1.0-SNAPSHOT artifact and it is never
# published anywhere. The engine has zero dependencies, so this is
# fast and needs no network beyond the base image.
FROM maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS build
WORKDIR /build
COPY battle-engine/pom.xml battle-engine/
COPY battle-engine/src battle-engine/src
RUN mvn -q -f battle-engine/pom.xml install -DskipTests
COPY battle-service/pom.xml ./
COPY battle-service/src ./src
RUN mvn -q package -DskipTests

# Runtime stage: JRE 21 only, no build tools.
FROM eclipse-temurin:21-jre@sha256:6685f53f44eb3e4878625c6995e05384066e9d400df2eb18fcc7888740492ec7
VOLUME /tmp
# Battle-runner slice 5: distinct unprivileged sandbox user
# (uid/gid 10001, nologin, no home) the per-battle sandbox JVM
# drops to via setpriv, plus util-linux (setpriv/unshare/prlimit)
# for the UID drop, network namespace, and resource limits.
# The supervisor itself still runs as root so it can drop.
RUN apt-get update \
    && apt-get install -y --no-install-recommends util-linux iptables \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 sandbox \
    && useradd --uid 10001 --gid 10001 --no-create-home \
        --shell /usr/sbin/nologin sandbox
COPY --from=build /build/target/battle-service-0.0.1.jar app.jar
# Battle-runner slice 1: the engine jar the per-battle sandbox JVM
# runs (DemoBattle main). BattleManager spawns it with a scrubbed
# environment; BATTLE_ENGINE_JAR points at it. World-readable so
# the sandbox UID can read it; robot jars are made readable (not
# writable) by the supervisor before each battle.
COPY --from=build /build/battle-engine/target/battle-engine-1.0-SNAPSHOT.jar /battle-engine.jar
RUN chmod 644 /battle-engine.jar
ENV BATTLE_ENGINE_JAR=/battle-engine.jar
ENV BATTLE_SANDBOX_UID=10001
ENV BATTLE_SANDBOX_NETNS=auto
COPY battle-service/docker-entrypoint.sh /docker-entrypoint.sh
RUN chmod +x /docker-entrypoint.sh
ENTRYPOINT ["/docker-entrypoint.sh"]
EXPOSE 8081
