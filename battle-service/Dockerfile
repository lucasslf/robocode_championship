# syntax=docker/dockerfile:1

# Build stage: compile and package battle-service with Maven on JDK 21.
# (The repo's mvnw wrapper is broken — it was committed without its .mvn
# files — so the build uses the Maven from the base image instead.)
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml ./
COPY src ./src
RUN mvn -q package -DskipTests

# Runtime stage: JRE 21 only, no build tools.
FROM eclipse-temurin:21-jre
VOLUME /tmp
COPY --from=build /build/target/battle-service-0.0.1.jar app.jar
ENTRYPOINT ["java","-Djava.security.egd=file:/dev/./urandom","-jar","/app.jar"]
EXPOSE 8081
