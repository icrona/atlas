#!/bin/sh
# The image's entry point. It starts payments, and attaches the OpenTelemetry Java agent to the serving JVM only.
# "migrate" and "healthcheck" stay small JVMs with no agent. JAVA_TOOL_OPTIONS would reach them too.
# With no OTEL_EXPORTER_OTLP_ENDPOINT there is no agent at all, so nothing is exported and nothing is retried.
set -eu

agent=
share=
case "${1:-}" in
    migrate | healthcheck) ;;
    *)
        if [ -n "${OTEL_EXPORTER_OTLP_ENDPOINT:-}" ]; then
            agent=-javaagent:/app/otel/opentelemetry-javaagent.jar
            # With an agent on the boot class path the JDK warns, in plain text on standard output, that it can
            # share only some classes. Turning sharing off keeps the output JSON, and costs a slower start.
            share=-Xshare:off
            # The agent's own messages go through the service's logger, so that they are JSON too.
            export OTEL_JAVAAGENT_LOGGING="${OTEL_JAVAAGENT_LOGGING:-application}"
        fi
        ;;
esac

# The heap is a share of the container's memory limit. The last two options silence JDK warnings that Netty and
# protobuf cause, which would not be JSON. exec, so that the stop signal reaches the JVM.
exec java ${agent:+"$agent"} ${share:+"$share"} \
    -XX:MaxRAMPercentage=60 \
    -XX:+ExitOnOutOfMemoryError \
    --enable-native-access=ALL-UNNAMED \
    --sun-misc-unsafe-memory-access=allow \
    -jar payments.jar "$@"
