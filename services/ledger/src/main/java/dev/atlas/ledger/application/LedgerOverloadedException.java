package dev.atlas.ledger.application;

/**
 * Every database connection of this instance stayed in use for as long as a call may wait for one. Nothing was done.
 * Callers do not send the call again at once: that would add to the load (architecture, section 7.3).
 */
public final class LedgerOverloadedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public LedgerOverloadedException() {
        super("The ledger has too much work in hand");
    }
}
