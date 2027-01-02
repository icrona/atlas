package dev.atlas.payments.adapter.out.postgres;

import dev.atlas.payments.application.port.out.PaymentsSession;
import dev.atlas.payments.application.port.out.PlatformUnitOfWork;
import java.time.Duration;
import java.util.function.Function;
import org.jooq.DSLContext;

/** Runs on the platform role's pool, which sees every marketplace. */
public final class JooqPlatformUnitOfWork implements PlatformUnitOfWork {

    private final DSLContext pool;
    private final ConnectionGate gate;

    /** {@code connections} is the size of the pool; {@code wait} is how long a call may wait for one. */
    public JooqPlatformUnitOfWork(DSLContext pool, int connections, Duration wait) {
        this.pool = pool;
        this.gate = new ConnectionGate(connections, wait);
    }

    @Override
    public <T> T execute(Function<PaymentsSession, T> work) {
        return gate.through(() -> JooqTransactions.run(pool, sql -> {}, work));
    }
}
