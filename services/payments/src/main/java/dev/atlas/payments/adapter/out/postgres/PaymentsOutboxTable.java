package dev.atlas.payments.adapter.out.postgres;

import dev.atlas.libs.outbox.EventEnvelope;
import dev.atlas.libs.outbox.OutboxRow;
import dev.atlas.libs.outbox.OutboxTable;
import dev.atlas.payments.application.port.out.OutboxStore.UnpublishedEvent;
import dev.atlas.payments.application.port.out.PlatformUnitOfWork;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The outbox of payments as the shared relay uses it. Each call is a transaction of its own, so the relay holds a pooled
 * connection only while it reads and marks, never while it sends.
 */
public final class PaymentsOutboxTable implements OutboxTable {

    private final PlatformUnitOfWork units;
    // The relay's row has no key or event name, and this table stores both: they are kept for the rows last taken.
    private final Map<UUID, EventEnvelope> envelopes = new ConcurrentHashMap<>();

    public PaymentsOutboxTable(PlatformUnitOfWork units) {
        this.units = units;
    }

    @Override
    public List<OutboxRow> take(int limit) {
        var events = units.execute(session -> session.outbox().take(limit));
        envelopes.clear();
        events.forEach(event -> envelopes.put(event.eventId(), new EventEnvelope(event.key(), event.type())));
        return events.stream().map(PaymentsOutboxTable::row).toList();
    }

    /** The key and the name of a row from the last {@link #take}. */
    public EventEnvelope envelope(OutboxRow row) {
        var envelope = envelopes.get(row.eventId());
        if (envelope == null) {
            throw new IllegalStateException("The row was not taken last");
        }
        return envelope;
    }

    @Override
    public void markPublished(List<UUID> eventIds) {
        units.execute(session -> {
            session.outbox().markPublished(eventIds);
            return null;
        });
    }

    private static OutboxRow row(UnpublishedEvent event) {
        return new OutboxRow(
                event.eventId(),
                event.seq(),
                event.payload(),
                event.traceparent().orElse(null),
                // A UUID version 7 starts with its time in milliseconds, from the database's clock.
                Instant.ofEpochMilli(event.eventId().getMostSignificantBits() >>> 16));
    }
}
