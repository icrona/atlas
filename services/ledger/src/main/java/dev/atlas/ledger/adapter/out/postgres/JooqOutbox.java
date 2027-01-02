package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.OUTBOX;
import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.select;

import dev.atlas.contracts.ledger.events.v1.EntryPosted;
import dev.atlas.ledger.adapter.contract.EntryMessages;
import dev.atlas.ledger.application.RecordedEntry;
import dev.atlas.ledger.application.port.out.OutboxStore;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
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

    /** The relay's side of the table. */
    static final class Store implements OutboxStore {

        private final DSLContext sql;

        Store(DSLContext sql) {
            this.sql = sql;
        }

        // One statement. It finds its rows by published_at alone, never by taken_at: a row that a relay which died had
        // taken must be taken again.
        @Override
        public List<UnpublishedEvent> take(int limit) {
            var unpublished = select(OUTBOX.EVENT_ID)
                    .from(OUTBOX)
                    .where(OUTBOX.PUBLISHED_AT.isNull())
                    .orderBy(OUTBOX.SEQ)
                    .limit(limit);
            return sql
                    .update(OUTBOX)
                    .set(OUTBOX.TAKEN_AT, field("clock_timestamp()", OffsetDateTime.class))
                    .where(OUTBOX.EVENT_ID.in(unpublished))
                    // Asked again of the row itself: after a wait for a mark that was being committed, only this
                    // condition is checked anew.
                    .and(OUTBOX.PUBLISHED_AT.isNull())
                    .returningResult(OUTBOX.EVENT_ID, OUTBOX.SEQ, OUTBOX.PAYLOAD, OUTBOX.TRACE_CONTEXT)
                    .fetch()
                    .stream()
                    .map(row -> new UnpublishedEvent(
                            row.value1(), row.value2(), row.value3(), Optional.ofNullable(row.value4())))
                    // RETURNING has no order of its own.
                    .sorted(Comparator.comparingLong(UnpublishedEvent::seq))
                    .toList();
        }

        @Override
        public void markPublished(List<UUID> eventIds) {
            sql.update(OUTBOX)
                    .set(OUTBOX.PUBLISHED_AT, field("clock_timestamp()", OffsetDateTime.class))
                    .where(OUTBOX.EVENT_ID.in(eventIds))
                    .and(OUTBOX.PUBLISHED_AT.isNull())
                    .execute();
        }
    }
}
