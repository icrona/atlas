package dev.atlas.ledger.adapter.out.postgres;

import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.TenantUnitOfWork;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import org.jooq.DSLContext;

/** Runs on the tenant role's pool. Row-level security limits each transaction to the marketplace it names. */
public final class JooqTenantUnitOfWork implements TenantUnitOfWork {

    private final DSLContext pool;
    private final ConnectionGate gate;

    /** {@code connections} is the size of the pool; {@code wait} is how long a call may wait for one. */
    public JooqTenantUnitOfWork(DSLContext pool, int connections, Duration wait) {
        this.pool = pool;
        this.gate = new ConnectionGate(connections, wait);
    }

    @Override
    public <T> T execute(UUID marketplaceId, Function<LedgerSession, T> work) {
        Objects.requireNonNull(marketplaceId, "marketplaceId");
        // The third argument makes the setting local to this transaction, so the connection goes back to the pool
        // without it.
        return gate.through(() -> JooqTransactions.run(
                pool,
                sql -> sql.fetch("SELECT set_config('atlas.marketplace_id', ?, true)", marketplaceId.toString()),
                work));
    }
}
