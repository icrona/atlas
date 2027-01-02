package dev.atlas.payments.application;

/** The leader-only jobs of payments (system design, "Work shared between instances"). */
public enum Job {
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
