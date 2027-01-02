package dev.atlas.ledger.application;

/** Another transaction stored its answer for this key first. Reading again finds that answer. */
public final class KeyTakenException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public KeyTakenException(Throwable cause) {
        super("The idempotency key was taken by another call", cause);
    }
}
