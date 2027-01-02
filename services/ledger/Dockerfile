# Build from the repository root: docker build -f services/ledger/Dockerfile -t atlas/ledger .
# The OpenTelemetry Java agent, from Maven Central. A new version needs its new checksum. A stage of its own, so that
# Docker's layer cache keeps the download until the version or the checksum changes, whatever else changes.
FROM eclipse-temurin:27.0.1.1_4-jdk@sha256:aa7488aba88894cbf34bd8f278353741e7382aaa8e53599a21b74dde45bf5351 AS agent
WORKDIR /otel
COPY services/ledger/Download.java /tmp/
ARG OTEL_JAVA_AGENT_VERSION=2.34.0
ARG OTEL_JAVA_AGENT_SHA256=da44154cea128257779c8a782b9651fd7c0c6aa177cd3810f9a867ac8509555d
RUN java /tmp/Download.java "https://repo1.maven.org/maven2/io/opentelemetry/javaagent/opentelemetry-javaagent/${OTEL_JAVA_AGENT_VERSION}/opentelemetry-javaagent-${OTEL_JAVA_AGENT_VERSION}.jar" opentelemetry-javaagent.jar \
    && echo "$OTEL_JAVA_AGENT_SHA256  opentelemetry-javaagent.jar" | sha256sum -c - \
    && chmod 644 opentelemetry-javaagent.jar

FROM eclipse-temurin:27.0.1.1_4-jdk@sha256:aa7488aba88894cbf34bd8f278353741e7382aaa8e53599a21b74dde45bf5351 AS build
WORKDIR /src
# Gradle itself first, in a layer of its own: only a change to the wrapper downloads it again. The checksum of the
# distribution, the timeout and the retries are in gradle-wrapper.properties.
COPY gradlew ./
COPY gradle/wrapper/ gradle/wrapper/
RUN ./gradlew --no-daemon --version
# Then the build files, so that a change to the code does not download the plugins again.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties versions.env ./
COPY gradle/ gradle/
COPY services/ledger/build.gradle.kts services/ledger/
COPY libs/java/build.gradle.kts libs/java/
RUN ./gradlew --no-daemon --quiet help
COPY contracts/proto/ contracts/proto/
COPY libs/java/src/main/ libs/java/src/main/
COPY services/ledger/src/main/ services/ledger/src/main/
RUN ./gradlew --no-daemon :ledger:bootJar \
    && java -Djarmode=tools -jar services/ledger/build/libs/ledger.jar extract --destination /app

FROM eclipse-temurin:27.0.1.1_4-jre@sha256:e75a6c838b4ae25e225bd1c3d9cec1e705a2f451ab766b14315b93882623267d
WORKDIR /app
COPY --from=build /app/ ./
COPY --from=agent /otel/ ./otel/
COPY services/ledger/entrypoint.sh ./
USER 10001:10001
# gRPC and operations.
EXPOSE 9090 8081
# The JVM options, and when the OpenTelemetry agent is attached: entrypoint.sh.
ENTRYPOINT ["/app/entrypoint.sh"]
