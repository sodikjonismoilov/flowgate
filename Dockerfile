# syntax=docker/dockerfile:1.7
#
# flowgate-service container image.
#
#   docker build -t flowgate-service .
#   docker compose up            # service + Redis
#
# Two stages: a full JDK + Maven image compiles the reactor, and only the
# executable jar is copied into a slim JRE image, so the runtime image has no
# compiler, no Maven and no source code.

# ── Stage 1: build ───────────────────────────────────────────────────────────
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace

# POMs first. They change far less often than source, so this layer and the
# dependency download below stay cached across most code edits.
COPY pom.xml .
COPY core/pom.xml      core/
COPY library/pom.xml   library/
COPY service/pom.xml   service/
COPY benchmark/pom.xml benchmark/

COPY core/src    core/src
COPY library/src library/src
COPY service/src service/src

# -pl :flowgate-service -am builds the service plus what it depends on
# (flowgate-core, flowgate-library). The colon form is required because the
# module directories don't match their artifactIds. Tests run in CI, not here:
# the Redis integration tests need Docker, which a build container doesn't have.
# The cache mount keeps ~/.m2 between builds without baking it into a layer.
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -pl :flowgate-service -am -DskipTests package \
 && cp service/target/flowgate-service-*.jar /workspace/app.jar

# ── Stage 2: runtime ─────────────────────────────────────────────────────────
FROM eclipse-temurin:21-jre

# Never run the JVM as root: a compromised process gets no more than this user.
RUN groupadd --system flowgate && useradd --system --gid flowgate --no-create-home flowgate
WORKDIR /app
COPY --from=build --chown=flowgate:flowgate /workspace/app.jar app.jar
USER flowgate

# `docker` turns on JSON logs (see logback-spring.xml), so correlation IDs are
# queryable fields wherever the container's stdout is collected.
ENV SPRING_PROFILES_ACTIVE=docker \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"

# 8080: REST (/check, /v1/completions, /actuator). 9091: gRPC.
EXPOSE 8080 9091

# exec makes the JVM PID 1, so `docker stop` (SIGTERM) reaches it directly
# and Spring shuts down gracefully instead of being killed after the timeout.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
