package dev.atlas.ledger.application;

/**
 * A request the ledger does not carry out. Thrown inside a unit of work, so nothing the work wrote stays. Too little
 * money is not one of these: that refusal is stored, and is a normal answer.
 */
public final class RequestRefusedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Reason {
        VALIDATION_FAILED,
        IDEMPOTENCY_CONFLICT,
        UNKNOWN_ACCOUNT,
        UNKNOWN_ENTRY,
        FORBIDDEN,
        BANK_REFERENCE_ALREADY_RECORDED,
        NET_CHANGED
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
