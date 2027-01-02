package dev.atlas.payments.application;

/** A request payments does not carry out. */
public final class RequestRefusedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Reason {
        NOT_FOUND,
        FORBIDDEN,
        INVALID_STATE
    }

    private final Reason reason;

    public RequestRefusedException(Reason reason, String detail) {
        super(detail);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
