package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.application.RecordedEntry;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Outbound port: events to publish, stored with the state change that causes them. */
public interface Outbox {

    /** Adds one {@code EntryPosted}. The database gives it its place in the order. */
    void add(
            UUID eventId, RecordedEntry entry, long aggregateVersion, Instant occurredAt, Optional<String> traceparent);
}
