package dev.atlas.ledger.domain;

/** The request is not a journal entry: {@code VALIDATION_FAILED}. */
public final class InvalidEntryException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public InvalidEntryException(String message) {
        super(message);
    }
}
