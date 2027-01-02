package dev.atlas.ledger.adapter.out.postgres;

import dev.atlas.ledger.application.Job;
import dev.atlas.ledger.application.LedgerStoreUnavailableException;
import dev.atlas.ledger.application.port.out.LeaderLocks;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.Properties;
import java.util.Set;

/**
 * Session-level advisory locks on one session of their own, outside the pools: a lock lasts as long as its session, and
 * no posting waits for this connection. When the instance dies or vanishes, the server ends the session and the locks
 * are free (architecture, sections 7.2 and 7.5).
 *
 * <p>The key of a lock is a pair of integers: {@link #LOCK_CLASS} and the job's number. PostgreSQL keeps these apart
 * from the single 64-bit keys that posting and partition creation take, so no idempotency key can collide with them.
 */
public final class PostgresLeaderLocks implements LeaderLocks, AutoCloseable {

    /** "ATLS" as a number. */
    public static final int LOCK_CLASS = 0x41544C53;

    private final String url;
    private final Properties properties = new Properties();
    private final Set<Job> held = EnumSet.noneOf(Job.class);
    private Connection session;

    public PostgresLeaderLocks(String url, String user, String password) {
        this.url = url;
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", "2");
        properties.setProperty("socketTimeout", "10");
        properties.setProperty("tcpKeepAlive", "true");
        properties.setProperty("ApplicationName", "ledger-leader-locks");
    }

    /** The second half of the job's key. Never reuse or change a number. */
    static int lockNumber(Job job) {
        return switch (job) {
            case TRIAL_BALANCE -> 1;
            case JOURNAL_PARTITIONS -> 2;
        };
    }

    @Override
    public synchronized boolean tryHold(Job job) {
        try {
            // A session that the server has ended holds nothing, and only asking it shows that.
            if (session != null && !session.isValid(2)) {
                drop();
                throw new SQLException("The session of the leader locks is gone", "08006");
            }
            if (session == null) {
                session = DriverManager.getConnection(url, properties);
            }
            // Taken once only: PostgreSQL counts repeated takes, and each would need its own release.
            if (held.contains(job)) {
                return true;
            }
            try (var statement = session.prepareStatement("SELECT pg_try_advisory_lock(?, ?)")) {
                statement.setInt(1, LOCK_CLASS);
                statement.setInt(2, lockNumber(job));
                try (var result = statement.executeQuery()) {
                    result.next();
                    if (result.getBoolean(1)) {
                        held.add(job);
                        return true;
                    }
                    return false;
                }
            }
        } catch (SQLException e) {
            drop();
            throw new LedgerStoreUnavailableException(e);
        }
    }

    @Override
    public synchronized void releaseAll() {
        // The server frees a session's locks when it ends.
        drop();
    }

    @Override
    public void close() {
        releaseAll();
    }

    private void drop() {
        held.clear();
        if (session != null) {
            try {
                session.close();
            } catch (SQLException e) {
                // The connection is thrown away either way.
                System.getLogger(PostgresLeaderLocks.class.getName())
                        .log(System.Logger.Level.DEBUG, "Closing the session of the leader locks failed", e);
            }
            session = null;
        }
    }
}
