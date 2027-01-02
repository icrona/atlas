package dev.atlas.ledger.application;

public final class LedgerStoreUnavailableException extends RuntimeException {

    public LedgerStoreUnavailableException(Throwable cause) {
        super("The ledger store cannot be reached", cause);
    }
}
