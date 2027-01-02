package dev.atlas.libs.trace;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.util.Map;

/** Continuing a trace from a stored W3C {@code traceparent}. */
public final class TraceContexts {

    public static final String TRACEPARENT = "traceparent";

    private static final TextMapGetter<Map<String, String>> FROM_MAP = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier == null ? null : carrier.get(key);
        }
    };

    private TraceContexts() {}

    /**
     * The context of the stored trace, and of nothing else: what the current thread traces has no part in it. Without a
     * stored value, or with one that cannot be read, the context is empty.
     */
    public static Context continuing(String traceparent) {
        if (traceparent == null) {
            return Context.root();
        }
        return W3CTraceContextPropagator.getInstance()
                .extract(Context.root(), Map.of(TRACEPARENT, traceparent), FROM_MAP);
    }

    /** Whether the value names a trace. */
    public static boolean isValid(String traceparent) {
        return Span.fromContext(continuing(traceparent)).getSpanContext().isValid();
    }
}
