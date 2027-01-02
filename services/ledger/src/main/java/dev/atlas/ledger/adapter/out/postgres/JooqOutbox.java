package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.OUTBOX;

import dev.atlas.contracts.ledger.events.v1.EntryPosted;
import dev.atlas.ledger.adapter.contract.EntryMessages;
import dev.atlas.ledger.application.RecordedEntry;
import dev.atlas.ledger.application.port.out.Outbox;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;

final class JooqOutbox implements Outbox {

    private final DSLContext sql;

    JooqOutbox(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public void add(
            UUID eventId,
            RecordedEntry entry,
            long aggregateVersion,
            Instant occurredAt,
            Optional<String> traceparent) {
        var event = EntryPosted.newBuilder()
                .setEventId(eventId.toString())
                .setEntry(EntryMessages.entry(entry))
                .setAggregateVersion(aggregateVersion)
                .setOccurredAt(EntryMessages.time(occurredAt))
                .build();
        // seq comes from the column's sequence, taken here, after the accounts were locked.
        sql.insertInto(OUTBOX)
                .set(OUTBOX.EVENT_ID, eventId)
                .set(OUTBOX.AGGREGATE_VERSION, aggregateVersion)
                .set(OUTBOX.PAYLOAD, event.toByteArray())
                .set(OUTBOX.TRACE_CONTEXT, traceparent.orElse(null))
                .execute();
    }
}
