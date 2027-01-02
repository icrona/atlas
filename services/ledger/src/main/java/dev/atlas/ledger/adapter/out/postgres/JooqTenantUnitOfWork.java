package dev.atlas.ledger.adapter.out.postgres;

import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.TenantUnitOfWork;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import org.jooq.DSLContext;

/** Runs on the tenant role's pool. Row-level security limits each transaction to the marketplace it names. */
public final class JooqTenantUnitOfWork implements TenantUnitOfWork {

    private final DSLContext pool;

    public JooqTenantUnitOfWork(DSLContext pool) {
        this.pool = pool;
    }

    @Override
    public <T> T execute(UUID marketplaceId, Function<LedgerSession, T> work) {
        Objects.requireNonNull(marketplaceId, "marketplaceId");
        // The third argument makes the setting local to this transaction, so the connection goes back to the pool
        // without it.
        return JooqTransactions.run(
                pool,
                sql -> sql.fetch("SELECT set_config('atlas.marketplace_id', ?, true)", marketplaceId.toString()),
                work);
    }
}
