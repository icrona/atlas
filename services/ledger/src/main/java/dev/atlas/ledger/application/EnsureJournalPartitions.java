package dev.atlas.ledger.application;

/** Inbound port: keeps the journal's partitions ahead of time. */
public interface EnsureJournalPartitions {

    /** Makes the partitions that are missing for the current month and the months that must be ahead of it. */
    void createMissing();

    /** How many months in a row after the current one have partitions. -1 when the current month has none. */
    int monthsAhead();
}
