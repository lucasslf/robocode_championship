# openjdk:11 no longer exists on Docker Hub; eclipse-temurin:11-jre is the
# same Java 11 runtime. Phase 3 moves this to Java 21.
FROM eclipse-temurin:11-jre
VOLUME /tmp
ARG JAR_FILE=target/battle-service-0.0.1.jar
COPY ${JAR_FILE} app.jar
ENTRYPOINT ["java","-Djava.security.egd=file:/dev/./urandom","-jar","/app.jar"]
EXPOSE 8081