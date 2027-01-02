package dev.atlas.ledger.adapter.out.postgres;

import dev.atlas.ledger.domain.IdempotencyKey;
import org.jooq.DSLContext;

/**
 * A transaction-scoped advisory lock on an idempotency key. It is taken before the key is looked up, and before any row
 * lock, so it cannot be part of a deadlock cycle. The database frees it at the end of the transaction. Two keys with
 * one hash only wait for each other.
 */
final class JooqKeyLocks {

    private JooqKeyLocks() {}

    static void lock(DSLContext sql, String space, IdempotencyKey key) {
        sql.fetch("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", space + key.value());
    }
}
