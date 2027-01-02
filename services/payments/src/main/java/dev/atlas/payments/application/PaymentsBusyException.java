package dev.atlas.payments.application;

/** The work gave up waiting for a lock, or its statement was cancelled. Nothing was written. */
public final class PaymentsBusyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public PaymentsBusyException(Throwable cause) {
        super("The database did not give a lock in time", cause);
    }
}
