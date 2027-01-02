package dev.atlas.ledger.application;

/** A lock wait, a deadlock or a statement timeout: nothing was written, and the same call may be sent again. */
public final class LedgerBusyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public LedgerBusyException(Throwable cause) {
        super("The ledger is busy, send the call again", cause);
    }
}
