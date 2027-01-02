package dev.atlas.payments.adapter.out.postgres;

import dev.atlas.libs.leader.AdvisoryLocks;
import dev.atlas.payments.application.Job;
import dev.atlas.payments.application.PaymentsStoreUnavailableException;
import dev.atlas.payments.application.port.out.LeaderLocks;
import java.sql.SQLException;

/** The jobs of payments on the shared leader locks: one session, and one number for each job. */
public final class PostgresLeaderLocks implements LeaderLocks, AutoCloseable {

    private final AdvisoryLocks locks;

    public PostgresLeaderLocks(String url, String user, String password, String applicationName) {
        this.locks = new AdvisoryLocks(url, user, password, applicationName);
    }

    /** The second half of the job's key. Never reuse or change a number. */
    static int lockNumber(Job job) {
        return switch (job) {
            case OUTBOX_RELAY -> 1;
        };
    }

    @Override
    public boolean tryHold(Job job) {
        try {
            return locks.tryHold(lockNumber(job));
        } catch (SQLException e) {
            throw new PaymentsStoreUnavailableException(e);
        }
    }

    @Override
    public void releaseAll() {
        locks.releaseAll();
    }

    @Override
    public void close() {
        releaseAll();
    }
}
