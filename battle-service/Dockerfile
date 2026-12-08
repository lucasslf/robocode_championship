# syntax=docker/dockerfile:1

# Build stage: compile and package battle-service with Maven on JDK 25
# (the production runtime below is JRE 25; CI tests both 21 and 25, #246).
# (The repo's mvnw wrapper is broken — it was committed without its .mvn
# files — so the build uses the Maven from the base image instead.)
#
# The build context is the REPO ROOT (see docker-compose.yml).
# The engine lives in lucasslf/battle-engine; the pinned release
# jar is fetched and SHA-256-verified by
# scripts/fetch-battle-engine.sh, then installed into the local
# Maven repo because battle-service depends on
# lucasslf:battle-engine:1.1.2.
FROM maven:3.10-eclipse-temurin-25@sha256:b4410cb65ff3657c711920266bb61a6aa66604e844a60de1524410bf90c30a3e AS build
WORKDIR /build
COPY scripts/fetch-battle-engine.sh scripts/
RUN sh scripts/fetch-battle-engine.sh /build/battle-engine.jar \
    && mvn -q install:install-file -Dfile=/build/battle-engine.jar \
        -DgroupId=lucasslf -DartifactId=battle-engine \
        -Dversion=1.1.2 -Dpackaging=jar -DgeneratePom=true
COPY battle-service/pom.xml ./
COPY battle-service/src ./src
RUN mvn -q package -DskipTests
# Custom seccomp profile verification helper (see
# battle-service/seccomp/): static so it runs in the JRE runtime
# image regardless of glibc version. The supervisor runs it at
# startup to prove the custom profile's denials are in effect.
COPY battle-service/seccomp/seccomp-probe.c ./seccomp-probe.c
RUN apt-get update \
    && apt-get install -y --no-install-recommends gcc libc6-dev \
    && gcc -O2 -Wall -Wextra -Werror -static \
        -o /seccomp-probe seccomp-probe.c \
    && rm -rf /var/lib/apt/lists/*

# Runtime stage: JRE 25 only, no build tools.
FROM eclipse-temurin:25-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c
VOLUME /tmp
# Battle-runner slice 5 + #85: unprivileged sandbox UID pool
# (base uid/gid 10001, nologin, no home; battles lease distinct
# UIDs 10001-10064, which need no passwd entries) the per-battle
# sandbox JVM drops to via setpriv, plus util-linux
# (setpriv/unshare/prlimit/setsid) for the UID drop, network
# namespace, resource limits, and process-group descendant kill.
# The supervisor itself still runs as root so it can drop.
# battleapi (10100) sits outside the 10001-10064 sandbox pool.
RUN apt-get update \
    && apt-get install -y --no-install-recommends util-linux iptables \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 sandbox \
    && useradd --uid 10001 --gid 10001 --no-create-home \
        --shell /usr/sbin/nologin sandbox \
    && groupadd --gid 10100 battleapi \
    && useradd --uid 10100 --gid 10100 --no-create-home \
        --shell /usr/sbin/nologin battleapi
COPY --from=build /build/target/battle-service-0.0.1.jar app.jar
COPY --from=build /seccomp-probe /usr/local/bin/seccomp-probe
# Battle-runner slice 1: the engine jar the per-battle sandbox JVM
# runs (DemoBattle main). BattleManager spawns it with a scrubbed
# environment; BATTLE_ENGINE_JAR points at it. World-readable so
# the sandbox UID can read it; robot jars stay in the
# supervisor-only cache, battles get private copies (#85).
COPY --from=build /build/battle-engine.jar /battle-engine.jar
RUN chmod 644 /battle-engine.jar
ENV BATTLE_ENGINE_JAR=/battle-engine.jar
ENV BATTLE_SANDBOX_UID=10001
ENV BATTLE_SANDBOX_UID_COUNT=64
ENV BATTLE_SANDBOX_NETNS=auto
# Compose/prod set required and apply the custom seccomp profile
# (battle-service/seccomp/battle-runner.json via security_opt);
# the bare image stays auto so dev runs without tmpfs/custom
# seccomp still work, loudly logged.
ENV BATTLE_SANDBOX_ISOLATION=auto
COPY battle-service/docker-entrypoint.sh /docker-entrypoint.sh
RUN chmod +x /docker-entrypoint.sh
ENTRYPOINT ["/docker-entrypoint.sh"]
EXPOSE 8081
