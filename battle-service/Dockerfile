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
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY battle-engine/pom.xml battle-engine/
COPY battle-engine/src battle-engine/src
RUN mvn -q -f battle-engine/pom.xml install -DskipTests
COPY battle-service/pom.xml ./
COPY battle-service/src ./src
RUN mvn -q package -DskipTests

# Runtime stage: JRE 21 only, no build tools.
FROM eclipse-temurin:21-jre
VOLUME /tmp
COPY --from=build /build/target/battle-service-0.0.1.jar app.jar
# Battle-runner slice 1: the engine jar the per-battle sandbox JVM
# runs (DemoBattle main). BattleManager spawns it with a scrubbed
# environment; BATTLE_ENGINE_JAR points at it.
COPY --from=build /build/battle-engine/target/battle-engine-1.0-SNAPSHOT.jar /battle-engine.jar
ENV BATTLE_ENGINE_JAR=/battle-engine.jar
ENTRYPOINT ["java","-Djava.security.egd=file:/dev/./urandom","-jar","/app.jar"]
EXPOSE 8081
