# Build from the repository root: docker build -f services/payments/Dockerfile -t atlas/payments .
# The OpenTelemetry Java agent, from Maven Central. A new version needs its new checksum. A stage of its own, so that
# Docker's layer cache keeps the download until the version or the checksum changes, whatever else changes.
FROM eclipse-temurin:25.0.5.1_2-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS agent
WORKDIR /otel
# The ledger's downloader: one copy for every Java image.
COPY services/ledger/Download.java /tmp/
ARG OTEL_JAVA_AGENT_VERSION=2.34.0
ARG OTEL_JAVA_AGENT_SHA256=da44154cea128257779c8a782b9651fd7c0c6aa177cd3810f9a867ac8509555d
RUN java /tmp/Download.java "https://repo1.maven.org/maven2/io/opentelemetry/javaagent/opentelemetry-javaagent/${OTEL_JAVA_AGENT_VERSION}/opentelemetry-javaagent-${OTEL_JAVA_AGENT_VERSION}.jar" opentelemetry-javaagent.jar \
    && echo "$OTEL_JAVA_AGENT_SHA256  opentelemetry-javaagent.jar" | sha256sum -c - \
    && chmod 644 opentelemetry-javaagent.jar

FROM eclipse-temurin:25.0.5.1_2-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS build
WORKDIR /src
# Gradle itself first, in a layer of its own: only a change to the wrapper downloads it again. The checksum of the
# distribution, the timeout and the retries are in gradle-wrapper.properties.
COPY gradlew ./
COPY gradle/wrapper/ gradle/wrapper/
RUN ./gradlew --no-daemon --version
# Then the build files, so that a change to the code does not download the plugins again.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties versions.env ./
COPY gradle/ gradle/
COPY services/payments/build.gradle.kts services/payments/
COPY libs/java/build.gradle.kts libs/java/
# Gradle needs the build file of every project it includes.
COPY services/ledger/build.gradle.kts services/ledger/
RUN ./gradlew --no-daemon --quiet help
COPY contracts/proto/ contracts/proto/
COPY libs/java/src/main/ libs/java/src/main/
COPY services/payments/src/main/ services/payments/src/main/
RUN ./gradlew --no-daemon :payments:bootJar \
    && java -Djarmode=tools -jar services/payments/build/libs/payments.jar extract --destination /app

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
WORKDIR /app
COPY --from=build /app/ ./
COPY --from=agent /otel/ ./otel/
COPY services/payments/entrypoint.sh ./
USER 10001:10001
# gRPC and operations.
EXPOSE 9090 8081
# The JVM options, and when the OpenTelemetry agent is attached: entrypoint.sh.
ENTRYPOINT ["/app/entrypoint.sh"]
