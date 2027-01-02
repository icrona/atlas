package dev.atlas.payments.application;

import java.util.Optional;

/**
 * A call to the ledger that gave no account. Payments makes one attempt: only the first caller retries.
 *
 * <p>A step that has claimed treats {@code BUSY}, {@code OVERLOADED} and {@code UNKNOWN} alike: the claim stays
 * (milestone 3a-1 brief). They differ in when the same key may be sent again.
 */
public final class LedgerException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Outcome {
        /** Another command held what the ledger needed. Send the same key again after a short wait. */
        BUSY,
        /** The ledger shed the call. Do not send it again at once. */
        OVERLOADED,
        /**
         * No answer that says what happened: the ledger may or may not have acted. Ask again with the same key, and
         * never assume that it failed.
         */
        UNKNOWN,
        /** The ledger has this key with another body. */
        KEY_USED_DIFFERENTLY,
        /** An answer that the contract does not allow: a defect in payments or in the ledger. */
        DEFECT
    }

    private final Outcome outcome;
    private final String code;
    private final boolean deadlinePassed;

    /** {@code code} is the ledger's detail code, or null when it sent none. */
    public LedgerException(Outcome outcome, String code, boolean deadlinePassed, String detail, Throwable cause) {
        super(detail, cause);
        this.outcome = outcome;
        this.code = code;
        this.deadlinePassed = deadlinePassed;
    }

    public Outcome outcome() {
        return outcome;
    }

    public Optional<String> code() {
        return Optional.ofNullable(code);
    }

    /** Whether the time ran out, which the caller is told as such. The outcome is then {@code UNKNOWN}. */
    public boolean deadlinePassed() {
        return deadlinePassed;
    }
}
