package dev.atlas.payments.application;

/** The database cannot be reached, or the end of a transaction is not known. The caller repeats with the same key. */
public final class PaymentsStoreUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public PaymentsStoreUnavailableException(Throwable cause) {
        super("The payments database cannot be reached", cause);
    }
}
