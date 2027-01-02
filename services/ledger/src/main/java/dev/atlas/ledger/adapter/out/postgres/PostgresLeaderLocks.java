package dev.atlas.ledger.adapter.out.postgres;

import dev.atlas.ledger.application.Job;
import dev.atlas.ledger.application.LedgerStoreUnavailableException;
import dev.atlas.ledger.application.port.out.LeaderLocks;
import dev.atlas.libs.leader.AdvisoryLocks;
import java.sql.SQLException;

/** The ledger's jobs on the shared leader locks: one session, and one number for each job. */
public final class PostgresLeaderLocks implements LeaderLocks, AutoCloseable {

    public static final int LOCK_CLASS = AdvisoryLocks.LOCK_CLASS;

    private final AdvisoryLocks locks;

    public PostgresLeaderLocks(String url, String user, String password) {
        this(url, user, password, "ledger-leader-locks");
    }

    public PostgresLeaderLocks(String url, String user, String password, String applicationName) {
        this.locks = new AdvisoryLocks(url, user, password, applicationName);
    }

    /** The second half of the job's key. Never reuse or change a number. */
    static int lockNumber(Job job) {
        return switch (job) {
            case TRIAL_BALANCE -> 1;
            case JOURNAL_PARTITIONS -> 2;
            case OUTBOX_RELAY -> 3;
        };
    }

    @Override
    public boolean tryHold(Job job) {
        try {
            return locks.tryHold(lockNumber(job));
        } catch (SQLException e) {
            throw new LedgerStoreUnavailableException(e);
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
