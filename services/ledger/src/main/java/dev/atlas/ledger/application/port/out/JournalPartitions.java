package dev.atlas.ledger.application.port.out;

import java.time.YearMonth;

/** Outbound port: the monthly partitions of the journal tables. */
public interface JournalPartitions {

    /** The month, in UTC, by the database's clock. */
    YearMonth currentMonth();

    /** Whether both journal tables have the partition of the month. */
    boolean exists(YearMonth month);

    /** Makes the partitions of the month. Does nothing for those that are there. */
    void create(YearMonth month);
}
