package dev.atlas.ledger.domain;

/** A caller-chosen name for one instruction. The same key always produces the same single effect. */
public record IdempotencyKey(String value) {

    /** The key is a primary key. Callers build it from a kind and a reference. */
    static final int MAX_LENGTH = 200;

    public IdempotencyKey {
        if (value == null || value.isBlank() || !Text.isStorable(value)) {
            throw new InvalidEntryException("An idempotency key is text that is not blank");
        }
        if (value.length() > MAX_LENGTH) {
            throw new InvalidEntryException("An idempotency key is at most " + MAX_LENGTH + " characters");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
