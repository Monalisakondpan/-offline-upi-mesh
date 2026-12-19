#
# One Dockerfile for every Spring Boot service in this repo. Two stages:
#   1. "build" compiles the service with Maven (JDK, Maven, sources: thrown away).
#   2. the final image holds only a Java runtime and the app, run as a non-root user.
#
# Build context = the service's folder:
#   docker build -t upimesh/payment-service .                                  (repo root)
#   docker build -t upimesh/mesh-simulator -f Dockerfile services/mesh-simulator
#   docker build -t upimesh/notification-service -f Dockerfile services/notification-service
# Normally docker compose / CI build them (docker-compose.yml, .github/workflows/ci.yml).

# ---------------------------------------------------------------- 1. build
FROM maven:3-eclipse-temurin-21 AS build
WORKDIR /build

COPY pom.xml .
COPY src src
# The cache mount keeps downloaded dependencies between builds (BuildKit).
# Tests run in CI, not in the image build.
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -DskipTests -Djacoco.skip=true package \
 && java -Djarmode=tools -jar target/*.jar extract --layers --launcher --destination extracted

# --------------------------------------------------------------- 2. runtime
FROM eclipse-temurin:21-jre-alpine

# Security fixes published since the base image was built (BusyBox, OpenSSL, ...).
# Fixed numeric ids: Kubernetes can then check "not root" (runAsNonRoot) and
# give this group read access to mounted Secrets (fsGroup: 10001).
RUN apk upgrade --no-cache \
 && addgroup -S -g 10001 app && adduser -S -u 10001 -G app app \
 && mkdir -p /app/keys && chown app:app /app/keys
WORKDIR /app

# Copied in order of how rarely they change, so a code-only change rebuilds
# just the last, small layer and the ~100 MB of libraries stays cached.
COPY --from=build /build/extracted/dependencies/ ./
COPY --from=build /build/extracted/spring-boot-loader/ ./
COPY --from=build /build/extracted/snapshot-dependencies/ ./
COPY --from=build /build/extracted/application/ ./

USER 10001:10001

# Size the heap from the container's memory limit; exit (and get restarted)
# instead of limping on after running out of memory.
# (The bank's RSA keys live in /app/keys: set in application-docker.properties.)
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError" \
    SPRING_PROFILES_ACTIVE=docker

# 8080: HTTP. 9081: health checks and metrics (internal only).
EXPOSE 8080 9081

HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=5 \
    CMD wget -q -O /dev/null http://localhost:9081/actuator/health/liveness || exit 1

ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
