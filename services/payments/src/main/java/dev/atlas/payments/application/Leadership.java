package dev.atlas.payments.application;

import dev.atlas.payments.application.port.out.LeaderLocks;

/** Says whether this instance is the one that runs a job. */
public final class Leadership {

    private final LeaderLocks locks;

    public Leadership(LeaderLocks locks) {
        this.locks = locks;
    }

    /** Whether this instance leads the job now. Takes the lead when nobody has it. Throws without a database. */
    public boolean leads(Job job) {
        return locks.tryHold(job);
    }

    /** For a stop: another instance then takes over at its next try. */
    public void giveUp() {
        locks.releaseAll();
    }
}
