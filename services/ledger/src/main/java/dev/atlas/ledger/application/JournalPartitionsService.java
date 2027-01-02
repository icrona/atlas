package dev.atlas.ledger.application;

import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;

public final class JournalPartitionsService implements EnsureJournalPartitions {

    // The database function accepts no month further ahead.
    private static final int FURTHEST = 12;

    private final PlatformUnitOfWork units;
    private final int monthsToKeepAhead;

    public JournalPartitionsService(PlatformUnitOfWork units, int monthsToKeepAhead) {
        if (monthsToKeepAhead < 0 || monthsToKeepAhead > FURTHEST) {
            throw new IllegalArgumentException("The months ahead must be between 0 and " + FURTHEST);
        }
        this.units = units;
        this.monthsToKeepAhead = monthsToKeepAhead;
    }

    @Override
    public void createMissing() {
        var current = units.execute(session -> session.partitions().currentMonth());
        RuntimeException failure = null;
        // One transaction for each month, so that a month that fails does not keep the others from being made.
        for (int ahead = 0; ahead <= monthsToKeepAhead; ahead++) {
            var month = current.plusMonths(ahead);
            try {
                units.execute(session -> {
                    // Making a partition locks the journal, so ask first.
                    if (!session.partitions().exists(month)) {
                        session.partitions().create(month);
                    }
                    return null;
                });
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public int monthsAhead() {
        return units.execute(session -> {
            var current = session.partitions().currentMonth();
            int ahead = -1;
            while (ahead < FURTHEST && session.partitions().exists(current.plusMonths(ahead + 1))) {
                ahead++;
            }
            return ahead;
        });
    }
}
