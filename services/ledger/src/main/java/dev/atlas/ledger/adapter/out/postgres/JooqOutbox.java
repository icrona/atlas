package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.OUTBOX;

import dev.atlas.contracts.ledger.events.v1.EntryPosted;
import dev.atlas.ledger.adapter.contract.EntryMessages;
import dev.atlas.ledger.application.RecordedEntry;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.ResultQuery;

final class JooqOutbox {

    private JooqOutbox() {}

    /** The insert of one {@code EntryPosted}. The database gives it its place in the order. */
    static ResultQuery<Record1<UUID>> insert(
            DSLContext sql,
            dev.atlas.ledger.domain.EntryPosted posted,
            RecordedEntry entry,
            Optional<String> traceparent) {
        var event = EntryPosted.newBuilder()
                .setEventId(posted.eventId().toString())
                .setEntry(EntryMessages.entry(entry))
                .setAggregateVersion(posted.aggregateVersion())
                .setOccurredAt(EntryMessages.time(posted.occurredAt()))
                .build();
        // seq comes from the column's sequence, taken here, after the accounts were locked.
        return sql.insertInto(OUTBOX)
                .set(OUTBOX.EVENT_ID, posted.eventId())
                .set(OUTBOX.AGGREGATE_VERSION, posted.aggregateVersion())
                .set(OUTBOX.PAYLOAD, event.toByteArray())
                .set(OUTBOX.TRACE_CONTEXT, traceparent.orElse(null))
                .returningResult(OUTBOX.EVENT_ID);
    }
}
