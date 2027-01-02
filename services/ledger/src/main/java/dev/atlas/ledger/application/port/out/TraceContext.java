package dev.atlas.ledger.application.port.out;

import java.util.Optional;

/** Outbound port: the trace that the current call belongs to. */
public interface TraceContext {

    /** The W3C {@code traceparent} of the current span; empty when nothing traces the call. */
    Optional<String> traceparent();
}
