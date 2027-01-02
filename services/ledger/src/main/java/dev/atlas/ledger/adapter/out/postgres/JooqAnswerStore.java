package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.ENTRY_ANSWERS;
import static org.jooq.impl.DSL.currentOffsetDateTime;

import dev.atlas.ledger.application.port.out.AnswerStore;
import dev.atlas.ledger.domain.AnswerRow;
import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.RefusalReason;
import dev.atlas.ledger.domain.RequestHash;
import dev.atlas.ledger.domain.StoredAnswer;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.ResultQuery;

final class JooqAnswerStore implements AnswerStore {

    private final DSLContext sql;

    JooqAnswerStore(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public void lockKey(IdempotencyKey key) {
        JooqKeyLocks.lock(sql, "ledger.entry:", key);
    }

    @Override
    public Optional<StoredAnswer> find(IdempotencyKey key) {
        return sql.select(ENTRY_ANSWERS.REQUEST_HASH, ENTRY_ANSWERS.ENTRY_ID, ENTRY_ANSWERS.REFUSAL)
                .from(ENTRY_ANSWERS)
                .where(ENTRY_ANSWERS.IDEMPOTENCY_KEY.eq(key.value()))
                .fetchOptional(row -> {
                    var hash = RequestHash.fromBytes(row.value1());
                    return row.value2() == null
                            ? new StoredAnswer.Refused(hash, RefusalReason.valueOf(row.value3()))
                            : new StoredAnswer.Accepted(hash, new EntryId(row.value2()));
                });
    }

    @Override
    public void insert(AnswerRow row) {
        insert(sql, row).fetch();
    }

    static ResultQuery<Record1<String>> insert(DSLContext sql, AnswerRow row) {
        var insert = sql.insertInto(ENTRY_ANSWERS)
                .set(ENTRY_ANSWERS.IDEMPOTENCY_KEY, row.key().value())
                .set(ENTRY_ANSWERS.REQUEST_HASH, row.answer().requestHash().bytes());
        var answered = switch (row.answer()) {
            case StoredAnswer.Accepted accepted ->
                insert.set(ENTRY_ANSWERS.ENTRY_ID, accepted.entryId().value());
            case StoredAnswer.Refused refused ->
                insert.set(ENTRY_ANSWERS.REFUSAL, refused.reason().name());
        };
        return answered.returningResult(ENTRY_ANSWERS.IDEMPOTENCY_KEY);
    }

    @Override
    public void confirm(IdempotencyKey key) {
        sql.update(ENTRY_ANSWERS)
                .set(ENTRY_ANSWERS.CONFIRMED_AT, currentOffsetDateTime())
                .where(ENTRY_ANSWERS.IDEMPOTENCY_KEY.eq(key.value()))
                .execute();
    }
}
