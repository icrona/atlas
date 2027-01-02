package dev.atlas.ledger.adapter.in.scheduler;

import dev.atlas.ledger.application.EnsureJournalPartitions;

/** Keeps the journal's partitions ahead of time, and says how far ahead they are, also when making one failed. */
public final class PartitionUpkeep implements LeaderJob.Work {

    private final EnsureJournalPartitions partitions;
    private final JobMetrics metrics;

    public PartitionUpkeep(EnsureJournalPartitions partitions, JobMetrics metrics) {
        this.partitions = partitions;
        this.metrics = metrics;
    }

    @Override
    public void run() {
        RuntimeException failure = null;
        try {
            partitions.createMissing();
        } catch (RuntimeException e) {
            failure = e;
        }
        try {
            metrics.partitionMonthsAhead(partitions.monthsAhead());
        } catch (RuntimeException e) {
            if (failure == null) {
                failure = e;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public void leadLost() {
        metrics.partitionsNotMine();
    }
}
