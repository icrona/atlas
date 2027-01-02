package dev.atlas.payments.application;

/** A call to the ledger that gave no account. Payments makes one attempt: only the first caller retries. */
public final class LedgerException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Outcome {
        /** No answer: the ledger may or may not have acted. */
        NO_ANSWER,
        /** The caller's deadline, or the call's own, passed. The ledger may or may not have acted. */
        DEADLINE_PASSED,
        /** The ledger shed the call before doing anything for it. */
        OVERLOADED,
        /** The ledger has this key with another body. */
        KEY_USED_DIFFERENTLY,
        /** Any other answer: a defect in payments or in the ledger. */
        DEFECT
    }

    private final Outcome outcome;

    public LedgerException(Outcome outcome, String detail, Throwable cause) {
        super(detail, cause);
        this.outcome = outcome;
    }

    public Outcome outcome() {
        return outcome;
    }
}
