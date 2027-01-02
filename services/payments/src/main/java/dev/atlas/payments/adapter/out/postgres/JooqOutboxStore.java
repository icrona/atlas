package dev.atlas.payments.adapter.out.postgres;

import static dev.atlas.payments.adapter.out.postgres.jooq.payments.Tables.OUTBOX;
import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.select;

import dev.atlas.payments.application.port.out.OutboxStore;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;

/** The relay's side of the outbox. */
final class JooqOutboxStore implements OutboxStore {

    private final DSLContext sql;

    JooqOutboxStore(DSLContext sql) {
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
                // Asked again of the row itself: after a wait for a mark that was being committed, only this condition
                // is checked anew.
                .and(OUTBOX.PUBLISHED_AT.isNull())
                .returningResult(
                        OUTBOX.EVENT_ID,
                        OUTBOX.SEQ,
                        OUTBOX.EVENT_TYPE,
                        OUTBOX.EVENT_KEY,
                        OUTBOX.PAYLOAD,
                        OUTBOX.TRACE_CONTEXT)
                .fetch()
                .stream()
                .map(row -> new UnpublishedEvent(
                        row.value1(),
                        row.value2(),
                        row.value3(),
                        row.value4(),
                        row.value5(),
                        Optional.ofNullable(row.value6())))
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
