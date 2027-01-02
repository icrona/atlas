package dev.atlas.ledger.adapter.out.postgres;

import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import java.util.function.Function;
import org.jooq.DSLContext;

/** Runs on the platform role's pool, which sees every marketplace. */
public final class JooqPlatformUnitOfWork implements PlatformUnitOfWork {

    private final DSLContext pool;

    public JooqPlatformUnitOfWork(DSLContext pool) {
        this.pool = pool;
    }

    @Override
    public <T> T execute(Function<LedgerSession, T> work) {
        return JooqTransactions.run(pool, sql -> {}, work);
    }
}
