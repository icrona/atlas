package dev.atlas.ledger.adapter.out.postgres;

import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.libs.outbox.OutboxRow;
import dev.atlas.libs.outbox.OutboxTable;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The ledger's outbox as the shared relay uses it. Each call is a transaction of its own, so the relay holds a pooled
 * connection only while it reads and marks, never while it sends.
 */
public final class LedgerOutboxTable implements OutboxTable {

    private final PlatformUnitOfWork units;

    public LedgerOutboxTable(PlatformUnitOfWork units) {
        this.units = units;
    }

    @Override
    public List<OutboxRow> take(int limit) {
        return units.execute(session -> session.outbox().take(limit)).stream()
                .map(event -> new OutboxRow(
                        event.eventId(),
                        event.seq(),
                        event.payload(),
                        event.traceparent().orElse(null),
                        // A UUID version 7 starts with its time in milliseconds, from the database's clock.
                        Instant.ofEpochMilli(event.eventId().getMostSignificantBits() >>> 16)))
                .toList();
    }

    @Override
    public void markPublished(List<UUID> eventIds) {
        units.execute(session -> {
            session.outbox().markPublished(eventIds);
            return null;
        });
    }
}
