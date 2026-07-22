ARG BUILD_IMAGE=maven:3-eclipse-temurin-25
ARG RUNTIME_IMAGE=eclipse-temurin:25-jre
FROM ${BUILD_IMAGE} AS build

ARG MAVEN_REPO_URL=""

WORKDIR /app

# Generate Maven settings.xml for Reposilite mirror (if MAVEN_REPO_URL provided)
RUN if [ -n "$MAVEN_REPO_URL" ]; then \
      mkdir -p /root/.m2 && \
      printf '<?xml version="1.0" encoding="UTF-8"?>\n<settings>\n  <mirrors>\n    <mirror>\n      <id>reposilite</id>\n      <mirrorOf>*</mirrorOf>\n      <url>%s/releases</url>\n    </mirror>\n  </mirrors>\n</settings>\n' "$MAVEN_REPO_URL" > /root/.m2/settings.xml; \
    fi

# Copy parent pom
COPY pom.xml .

# Copy module poms
COPY onec-log-core/pom.xml onec-log-core/
COPY onec-log-parser/pom.xml onec-log-parser/
COPY onec-log-converter/pom.xml onec-log-converter/
COPY onec-log-exporter/pom.xml onec-log-exporter/
COPY onec-log-manager/pom.xml onec-log-manager/
COPY onec-log-spring-boot-starter/pom.xml onec-log-spring-boot-starter/
COPY onec-log-server/pom.xml onec-log-server/
COPY onec-log-cli/pom.xml onec-log-cli/
COPY onec-log-testkit/pom.xml onec-log-testkit/

# Download dependencies (separate layer for caching)
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn dependency:go-offline dependency:resolve-plugins -B -ntp || true

# Copy source code
COPY onec-log-core/src onec-log-core/src
COPY onec-log-parser/src onec-log-parser/src
COPY onec-log-converter/src onec-log-converter/src
COPY onec-log-exporter/src onec-log-exporter/src
COPY onec-log-manager/src onec-log-manager/src
COPY onec-log-spring-boot-starter/src onec-log-spring-boot-starter/src
COPY onec-log-server/src onec-log-server/src
COPY onec-log-cli/src onec-log-cli/src
COPY onec-log-testkit/src onec-log-testkit/src

# Build
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn clean package -DskipTests -B -ntp

FROM ${RUNTIME_IMAGE}
WORKDIR /app

# Create non-root user (uid/gid 1001) and writable directories for logs/heap dumps.
# hadolint: curl is intentionally unpinned — its version tracks the JRE base
# image updates; pinning would drift and break rebuilds on security patches.
# hadolint ignore=DL3008
RUN groupadd --system --gid 1001 onec \
    && useradd --system --uid 1001 --gid 1001 --home-dir /app --shell /sbin/nologin onec \
    && mkdir -p /app/logs /app/spill \
    && chown -R onec:onec /app \
    && apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

COPY --from=build --chown=onec:onec /app/onec-log-server/target/onec-log-server-*-exec.jar app.jar

ENV ONEC_LOG_SECURITY_USERS_FILE=/app/users.json

ENV JAVA_HEAP_OPTS="-Xms256m -Xmx512m"

ENV JAVA_OPTS="\
  --add-modules jdk.incubator.vector \
  -XX:MaxMetaspaceSize=192m \
  -XX:MaxDirectMemorySize=128m \
  -XX:ReservedCodeCacheSize=128m \
  -XX:+ExitOnOutOfMemoryError \
  -XX:+HeapDumpOnOutOfMemoryError \
  -XX:HeapDumpPath=/app/logs/ \
  -XX:NativeMemoryTracking=summary \
  -XX:-OmitStackTraceInFastThrow"

# Switch to non-root user for runtime (uid 1001)
USER onec

EXPOSE 8080

# Liveness: /actuator/health is public (no auth) by default
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
    CMD curl --fail --silent --show-error http://localhost:8080/actuator/health || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_HEAP_OPTS $JAVA_OPTS $JAVA_EXTRA_OPTS -jar app.jar"]
