package dev.atlas.ledger.application.port.out;

/** What one unit of work can reach. Everything done through it belongs to the same database transaction. */
public interface LedgerSession {

    AccountRepository accounts();
}
