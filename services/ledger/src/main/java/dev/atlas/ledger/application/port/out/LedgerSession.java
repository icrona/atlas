package dev.atlas.ledger.application.port.out;

import java.time.Instant;

/** What one unit of work can reach. Everything done through it belongs to the same database transaction. */
public interface LedgerSession {

    /**
     * The database's clock at this moment, to the microsecond. It can step back, so the order of the ids of one
     * account's entries does not rest on it alone.
     */
    Instant now();

    AccountRepository accounts();

    /** Platform work only, like the three below: the tenant role has no right on what they write. */
    AnswerStore answers();

    JournalStore journal();

    BankMovementRepository bankMovements();

    EntryWriter entryWriter();

    /** Platform work only. */
    JournalPartitions partitions();

    /** For the relay. Platform work only. */
    OutboxStore outbox();
}
