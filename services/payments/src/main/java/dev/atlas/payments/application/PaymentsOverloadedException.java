package dev.atlas.payments.application;

/** No database connection was free in time. Nothing was started, and the caller does not retry. */
public final class PaymentsOverloadedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public PaymentsOverloadedException() {
        super("Payments is overloaded");
    }
}
