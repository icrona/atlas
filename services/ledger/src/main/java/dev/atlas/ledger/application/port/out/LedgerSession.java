package dev.atlas.ledger.application.port.out;

/** What one unit of work can reach. Everything done through it belongs to the same database transaction. */
public interface LedgerSession {

    AccountRepository accounts();

    /** Platform work only, like the three below: the tenant role has no right on these tables. */
    AnswerStore answers();

    JournalStore journal();

    BankMovementRepository bankMovements();

    Outbox outbox();
}
