package dev.atlas.libs.leader;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Leader locks: session-level advisory locks on one session of their own, outside the pools. A lock lasts as long as its
 * session, and no request waits for this connection. When the instance dies or vanishes, the server ends the session and
 * the locks are free (architecture, sections 7.2 and 7.5).
 *
 * <p>The key of a lock is a pair of integers: {@link #LOCK_CLASS} and the job's number. PostgreSQL keeps these apart from
 * single 64-bit keys, so no other advisory lock of a service can collide with them. A service numbers its own jobs and
 * never changes or reuses a number.
 */
public final class AdvisoryLocks implements AutoCloseable {

    /** "ATLS" as a number. */
    public static final int LOCK_CLASS = 0x41544C53;

    private static final int CHECK_SECONDS = 2;
    // A timeout can fire a few milliseconds early, so an answer this late counts as none.
    private static final long NO_ANSWER_NANOS = TimeUnit.MILLISECONDS.toNanos(CHECK_SECONDS * 1000L - 100);

    private final String url;
    private final Properties properties = new Properties();
    private final Set<Integer> held = new HashSet<>();
    private Connection session;

    /** {@code applicationName} is how the session shows in {@code pg_stat_activity}. */
    public AdvisoryLocks(String url, String user, String password, String applicationName) {
        this.url = url;
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", "2");
        properties.setProperty("socketTimeout", "10");
        properties.setProperty("tcpKeepAlive", "true");
        properties.setProperty("ApplicationName", applicationName);
    }

    /**
     * Takes the lock, or confirms that it is still held. Never waits for another holder. Throws when the database cannot
     * be asked, and then this instance holds no lock.
     */
    public synchronized boolean tryHold(int job) throws SQLException {
        try {
            // A session that the server has ended holds nothing, and only asking it shows that.
            if (session != null) {
                check();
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
                statement.setInt(2, job);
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
            throw e;
        }
    }

    // The driver says only that the check failed. The time it took tells a slow server from an ended session, and
    // whoever reads the log must not take the first for the second.
    private void check() throws SQLException {
        var asked = System.nanoTime();
        if (!session.isValid(CHECK_SECONDS)) {
            var problem = System.nanoTime() - asked >= NO_ANSWER_NANOS
                    ? "did not answer in " + CHECK_SECONDS + " s"
                    : "is gone";
            throw new SQLException("The session of the leader locks " + problem, "08006");
        }
    }

    /** Gives up every lock. */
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
                System.getLogger(AdvisoryLocks.class.getName())
                        .log(System.Logger.Level.DEBUG, "Closing the session of the leader locks failed", e);
            }
            session = null;
        }
    }
}
