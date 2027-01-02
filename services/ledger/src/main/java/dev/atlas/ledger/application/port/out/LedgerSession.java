package dev.atlas.ledger.application.port.out;

import java.time.Instant;

/** What one unit of work can reach. Everything done through it belongs to the same database transaction. */
public interface LedgerSession {

    /**
     * The database's clock at this moment, to the microsecond. Read after the locks of a posting are held, it puts the
     * entries of one account in the order of their ids.
     */
    Instant now();

    AccountRepository accounts();

    /** Platform work only, like the three below: the tenant role has no right on these tables. */
    AnswerStore answers();

    JournalStore journal();

    BankMovementRepository bankMovements();

    Outbox outbox();

    /** Platform work only. */
    JournalPartitions partitions();
}
