package dev.atlas.ledger.application;

/** The ledger's leader-only jobs (system design, "Work shared between instances"). */
public enum Job {
    TRIAL_BALANCE("trial-balance"),
    JOURNAL_PARTITIONS("journal-partitions"),
    OUTBOX_RELAY("outbox-relay");

    private final String label;

    Job(String label) {
        this.label = label;
    }

    /** The name in logs and metrics. */
    public String label() {
        return label;
    }
}
