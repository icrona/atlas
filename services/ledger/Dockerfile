# Build from the repository root: docker build -f services/ledger/Dockerfile -t atlas/ledger .
FROM eclipse-temurin:25.0.5.1_2-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS build
WORKDIR /src
# The build files first, so that a change to the code does not download Gradle and the plugins again.
COPY gradlew settings.gradle.kts gradle.properties versions.env ./
COPY gradle/ gradle/
COPY services/ledger/build.gradle.kts services/ledger/
RUN ./gradlew --no-daemon --quiet help
COPY contracts/proto/ contracts/proto/
COPY services/ledger/src/main/ services/ledger/src/main/
RUN ./gradlew --no-daemon :ledger:bootJar \
    && java -Djarmode=tools -jar services/ledger/build/libs/ledger.jar extract --destination /app

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
WORKDIR /app
COPY --from=build /app/ ./
USER 10001:10001
# gRPC and operations.
EXPOSE 9090 8081
# The heap is a share of the container's memory limit. The last two options silence JDK warnings that Netty and
# protobuf cause, which would not be JSON.
ENTRYPOINT ["java", \
    "-XX:MaxRAMPercentage=60", \
    "-XX:+ExitOnOutOfMemoryError", \
    "--enable-native-access=ALL-UNNAMED", \
    "--sun-misc-unsafe-memory-access=allow", \
    "-jar", "ledger.jar"]
