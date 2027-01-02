package dev.atlas.ledger.adapter.out.telemetry;

import dev.atlas.ledger.application.port.out.TraceContext;
import io.opentelemetry.api.trace.Span;
import java.util.Optional;

/**
 * The span of the current thread, which the OpenTelemetry Java agent sets for each gRPC call. Without the agent there is
 * none.
 */
public final class OpenTelemetryTraceContext implements TraceContext {

    @Override
    public Optional<String> traceparent() {
        var span = Span.current().getSpanContext();
        if (!span.isValid()) {
            return Optional.empty();
        }
        return Optional.of("00-" + span.getTraceId() + "-" + span.getSpanId() + "-"
                + span.getTraceFlags().asHex());
    }
}
