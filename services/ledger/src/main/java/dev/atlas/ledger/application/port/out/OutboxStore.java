package dev.atlas.ledger.application.port.out;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Outbound port: the events that wait to be published. */
public interface OutboxStore {

    /**
     * Marks the oldest unpublished events as taken, at most {@code limit}, and gives them in the order in which they must
     * be published. An event that was taken and never published is given again.
     */
    List<UnpublishedEvent> take(int limit);

    /** Marks these events as published. */
    void markPublished(List<UUID> eventIds);

    /** {@code payload} is the event as it is published; {@code traceparent} the trace that wrote it. */
    record UnpublishedEvent(UUID eventId, long seq, byte[] payload, Optional<String> traceparent) {}
}
