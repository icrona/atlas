package dev.atlas.payments.application.port.out;

import dev.atlas.payments.application.Job;

/**
 * Outbound port: one lock for each job, which at most one instance holds. A lock is kept until it is released or the
 * instance loses its database session.
 */
public interface LeaderLocks {

    /**
     * Takes the lock, or confirms that it is still held. Never waits for another holder. Throws when the database cannot
     * be asked, and then this instance holds no lock.
     */
    boolean tryHold(Job job);

    /** Gives up every lock. */
    void releaseAll();
}
