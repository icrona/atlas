package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.domain.AnswerRow;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.StoredAnswer;
import java.util.Optional;

/** Outbound port: the first answer for each entry key. */
public interface AnswerStore {

    /** Holds the key until the transaction ends. Another call for the key waits here. */
    void lockKey(IdempotencyKey key);

    Optional<StoredAnswer> find(IdempotencyKey key);

    void insert(AnswerRow row);

    /** Writes {@code confirmed_at}. */
    void confirm(IdempotencyKey key);
}
